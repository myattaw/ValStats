package com.valstats.service.match;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.valstats.model.response.MatchResponses.MatchPlacement;
import io.micronaut.context.annotation.Value;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;

import java.io.*;
import java.time.Instant;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Full Henrik payloads are separate from summaries, which history backfills overwrite. */
@Singleton
public class FullMatchCache {
    private static final Logger LOG = LoggerFactory.getLogger(FullMatchCache.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int CHUNK_BYTES = 300_000;
    private static final int MAX_JSON_BYTES = 16_000_000;
    private final DynamoDbClient db;
    @Value("${dynamodb.table-name:valstats}")
    private String tableName = "valstats";

    public FullMatchCache(DynamoDbClient db) { this.db = db; }

    public Optional<Map<String, Object>> get(String matchId) {
        try {
            Map<String, AttributeValue> item = read(matchId, "FULL");
            if (item.isEmpty() || Long.parseLong(item.get("expiresAt").n()) <= Instant.now().getEpochSecond()) {
                return Optional.empty();
            }
            ByteArrayOutputStream compressed = new ByteArrayOutputStream();
            if (item.containsKey("payload")) {
                compressed.write(item.get("payload").b().asByteArray());
            } else {
                int chunks = Integer.parseInt(item.get("chunks").n());
                if (chunks < 1 || chunks > 64) return Optional.empty();
                for (int i = 0; i < chunks; i++) {
                    var chunk = read(matchId, "FULL#" + item.get("version").s() + "#" + i);
                    if (!chunk.containsKey("payload")) return Optional.empty();
                    compressed.write(chunk.get("payload").b().asByteArray());
                }
            }
            try (var gzip = new GZIPInputStream(new ByteArrayInputStream(compressed.toByteArray()))) {
                byte[] json = gzip.readNBytes(MAX_JSON_BYTES + 1);
                if (json.length > MAX_JSON_BYTES) return Optional.empty();
                Map<String, Object> data = JSON.readValue(json, new TypeReference<>() {});
                return isComplete(matchId, data) ? Optional.of(data) : Optional.empty();
            }
        } catch (Exception e) {
            LOG.warn("Cannot read full match cache for {}: {}", matchId, e.getMessage());
            return Optional.empty();
        }
    }

    public void putIfChanged(String matchId, Map<String, Object> data) {
        if (!isComplete(matchId, data)) return;
        // Compare payloads structurally; map iteration order is not significant.
        if (get(matchId).filter(existing -> JSON.valueToTree(existing).equals(JSON.valueToTree(data))).isPresent()) return;
        put(matchId, data);
    }

    public void put(String matchId, Map<String, Object> data) {
        if (!isComplete(matchId, data)) return;
        persistPlacements(matchId, data);
        try {
            byte[] json = JSON.writeValueAsBytes(data);
            if (json.length > MAX_JSON_BYTES) return;
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (var gzip = new GZIPOutputStream(output)) { gzip.write(json); }
            byte[] payload = output.toByteArray();
            long expiry = Instant.now().plusSeconds(30L * 24 * 3600).getEpochSecond();
            Map<String, AttributeValue> manifest = row(matchId, "FULL", expiry);
            if (payload.length <= CHUNK_BYTES) {
                manifest.put("payload", binary(payload));
            } else {
                String version = UUID.randomUUID().toString();
                int count = (payload.length + CHUNK_BYTES - 1) / CHUNK_BYTES;
                for (int i = 0; i < count; i++) {
                    var chunk = row(matchId, "FULL#" + version + "#" + i, expiry);
                    chunk.put("payload", binary(Arrays.copyOfRange(payload, i * CHUNK_BYTES,
                            Math.min(payload.length, (i + 1) * CHUNK_BYTES))));
                    write(chunk);
                }
                manifest.put("version", AttributeValue.fromS(version));
                manifest.put("chunks", AttributeValue.fromN(Integer.toString(count)));
            }
            // Publish only after all immutable chunks exist. Old chunks expire through TTL.
            write(manifest);
        } catch (Exception e) {
            LOG.warn("Cannot cache full match {}: {}", matchId, e.getMessage());
        }
    }

    /** A match participant as recorded at the time of the match. */
    public record RosterPlayer(String name, String tag, String team) {}

    /**
     * Stores a compact, permanent roster (puuid -> name, tag, team). Henrik's bulk
     * history has no rosters and full payloads expire, so this is what teammate and
     * duo statistics are built from. Matches are immutable: write once.
     */
    public void persistRoster(String matchId, Map<String, Object> data) {
        if (!isComplete(matchId, data)) return;
        Map<String, AttributeValue> players = new HashMap<>();
        for (JsonNode player : JSON.valueToTree(data.get("players")).path("all_players")) {
            String puuid = player.path("puuid").asText("");
            String team = player.path("team").asText("");
            if (puuid.isBlank() || team.isBlank()) continue;
            players.put(puuid, AttributeValue.fromM(Map.of(
                    "name", AttributeValue.fromS(player.path("name").asText("")),
                    "tag", AttributeValue.fromS(player.path("tag").asText("")),
                    "team", AttributeValue.fromS(team))));
        }
        if (players.size() < 2) return;
        try {
            db.putItem(PutItemRequest.builder().tableName(tableName)
                    .item(Map.of("PK", AttributeValue.fromS("MATCH#" + matchId),
                            "SK", AttributeValue.fromS("ROSTER"),
                            "schemaVersion", AttributeValue.fromN("1"),
                            "players", AttributeValue.fromM(players)))
                    .conditionExpression("attribute_not_exists(PK)").build());
        } catch (ConditionalCheckFailedException alreadyStored) {
            // Rosters never change once a match has been played.
        } catch (DynamoDbException e) {
            LOG.warn("Cannot store roster for {}: {}", matchId, e.getMessage());
        }
    }

    /** Batch-reads stored rosters; matches without one are simply absent. */
    public Map<String, Map<String, RosterPlayer>> getRosters(List<String> matchIds) {
        Map<String, Map<String, RosterPlayer>> result = new HashMap<>();
        List<Map<String, AttributeValue>> keys = matchIds.stream().distinct().map(id -> Map.of(
                "PK", AttributeValue.fromS("MATCH#" + id), "SK", AttributeValue.fromS("ROSTER"))).toList();
        for (int start = 0; start < keys.size(); start += 100) {
            Map<String, KeysAndAttributes> pending = Map.of(tableName, KeysAndAttributes.builder()
                    .keys(keys.subList(start, Math.min(start + 100, keys.size()))).build());
            for (int attempt = 0; !pending.isEmpty() && attempt < 3; attempt++) {
                BatchGetItemResponse response = db.batchGetItem(BatchGetItemRequest.builder().requestItems(pending).build());
                for (var item : response.responses().getOrDefault(tableName, List.of())) {
                    Map<String, RosterPlayer> roster = new HashMap<>();
                    item.getOrDefault("players", AttributeValue.fromM(Map.of())).m().forEach((puuid, value) -> {
                        var fields = value.m();
                        roster.put(puuid, new RosterPlayer(
                                fields.getOrDefault("name", AttributeValue.fromS("")).s(),
                                fields.getOrDefault("tag", AttributeValue.fromS("")).s(),
                                fields.getOrDefault("team", AttributeValue.fromS("")).s()));
                    });
                    result.put(item.get("PK").s().substring("MATCH#".length()), roster);
                }
                pending = response.unprocessedKeys();
                if (!pending.isEmpty() && attempt < 2) {
                    try { Thread.sleep(25L << attempt); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                }
            }
        }
        return result;
    }

    /** Optional enrichment is permanent and never overwritten by compact-history backfills. */
    public void persistPlacements(String matchId, Map<String, Object> data) {
        if (!isComplete(matchId, data)) return;
        persistRoster(matchId, data);
        Map<String, AttributeValue> placements = new HashMap<>();
        placements(data).forEach((puuid, placement) -> placements.put(puuid, AttributeValue.fromM(Map.of(
                "position", AttributeValue.fromN(Integer.toString(placement.position())),
                "matchMvp", AttributeValue.fromBool(placement.matchMvp()),
                "teamMvp", AttributeValue.fromBool(placement.teamMvp())))));
        if (placements.isEmpty()) return;
        try {
            db.putItem(PutItemRequest.builder().tableName(tableName)
                    .item(Map.of("PK", AttributeValue.fromS("MATCH#" + matchId),
                            "SK", AttributeValue.fromS("PLACEMENTS"),
                            "schemaVersion", AttributeValue.fromN("1"),
                            "players", AttributeValue.fromM(placements)))
                    .conditionExpression("attribute_not_exists(PK)").build());
        } catch (ConditionalCheckFailedException alreadyStored) {
            // Match results are immutable. This also lazily upgrades old full-detail caches.
        }
    }

    /** Compute badges from the response without waiting for a cache read or detail projection. */
    static Map<String, MatchPlacement> placements(Map<String, Object> data) {
        Map<String, MatchPlacement> placements = new HashMap<>();
        JsonNode players = JSON.valueToTree(data.get("players")).path("all_players");
        // Partial scoreboards cannot establish a reliable position.
        for (JsonNode player : players) {
            if (player.path("puuid").asText("").isBlank() || !player.path("stats").path("score").isNumber()) return Map.of();
        }
        // Team MVP only means something with two real teams; free-for-all modes
        // like Deathmatch give every player their own "team".
        Map<String, Integer> teamSizes = new HashMap<>();
        for (JsonNode player : players) {
            String team = player.path("team").asText("").toLowerCase(java.util.Locale.ROOT);
            if (!team.isBlank()) teamSizes.merge(team, 1, Integer::sum);
        }
        JsonNode metadata = JSON.valueToTree(data.get("metadata"));
        String mode = (metadata.path("mode_id").asText("") + metadata.path("mode").asText("")
                + metadata.path("queue").path("id").asText("") + metadata.path("queue").path("name").asText(""))
                .replaceAll("[^A-Za-z0-9]", "").toLowerCase(java.util.Locale.ROOT);
        boolean deathmatch = mode.contains("deathmatch") && !mode.contains("teamdeathmatch");
        boolean teamBased = !deathmatch && teamSizes.size() <= 2;
        for (JsonNode player : players) {
            int score = player.path("stats").path("score").asInt();
            String team = player.path("team").asText("");
            int position = 1;
            boolean teamMvp = teamBased && !team.isBlank();
            for (JsonNode other : players) {
                if (other.path("stats").path("score").asInt() > score) {
                    position++;
                    if (team.equalsIgnoreCase(other.path("team").asText(""))) teamMvp = false;
                }
            }
            placements.put(player.path("puuid").asText(), new MatchPlacement(position, position == 1, teamMvp));
        }
        return placements;
    }

    public Map<String, MatchPlacement> getPlacements(List<String> matchIds, String puuid) {
        Map<String, MatchPlacement> result = new HashMap<>();
        List<Map<String, AttributeValue>> keys = matchIds.stream().distinct().map(id -> Map.of(
                "PK", AttributeValue.fromS("MATCH#" + id), "SK", AttributeValue.fromS("PLACEMENTS"))).toList();
        for (int start = 0; start < keys.size(); start += 100) {
            Map<String, KeysAndAttributes> pending = Map.of(tableName, KeysAndAttributes.builder()
                    .keys(keys.subList(start, Math.min(start + 100, keys.size()))).consistentRead(true).build());
            for (int attempt = 0; !pending.isEmpty() && attempt < 3; attempt++) {
                BatchGetItemResponse response = db.batchGetItem(BatchGetItemRequest.builder().requestItems(pending).build());
                for (var item : response.responses().getOrDefault(tableName, List.of())) {
                    var placement = item.getOrDefault("players", AttributeValue.fromM(Map.of())).m().get(puuid);
                    if (placement == null) continue;
                    var fields = placement.m();
                    result.put(item.get("PK").s().substring("MATCH#".length()), new MatchPlacement(
                            Integer.parseInt(fields.get("position").n()), fields.get("matchMvp").bool(), fields.get("teamMvp").bool()));
                }
                pending = response.unprocessedKeys();
                if (!pending.isEmpty() && attempt < 2) {
                    try { Thread.sleep(25L << attempt); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                }
            }
            if (!pending.isEmpty()) LOG.warn("Some permanent match placements could not be read after retries");
        }
        return result;
    }

    public static boolean isComplete(String matchId, Map<String, Object> data) {
        return data != null && !Boolean.FALSE.equals(data.get("is_available"))
                && data.get("metadata") instanceof Map<?, ?> metadata
                && matchId.equals(metadata.get("matchid"))
                && data.get("players") instanceof Map<?, ?> players
                && players.get("all_players") instanceof List<?> all && !all.isEmpty();
    }

    private Map<String, AttributeValue> read(String id, String sk) {
        return db.getItem(GetItemRequest.builder().tableName(tableName).consistentRead(true)
                .key(Map.of("PK", AttributeValue.fromS("MATCH#" + id), "SK", AttributeValue.fromS(sk)))
                .build()).item();
    }

    private Map<String, AttributeValue> row(String id, String sk, long expiry) {
        return new HashMap<>(Map.of("PK", AttributeValue.fromS("MATCH#" + id),
                "SK", AttributeValue.fromS(sk), "expiresAt", AttributeValue.fromN(Long.toString(expiry))));
    }

    private AttributeValue binary(byte[] bytes) {
        return AttributeValue.builder().b(SdkBytes.fromByteArray(bytes)).build();
    }

    private void write(Map<String, AttributeValue> item) {
        db.putItem(PutItemRequest.builder().tableName(tableName).item(item).build());
    }
}
