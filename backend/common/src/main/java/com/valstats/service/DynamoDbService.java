package com.valstats.service;

import io.micronaut.context.event.StartupEvent;
import io.micronaut.context.annotation.Value;
import io.micronaut.runtime.event.annotation.EventListener;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;

import java.time.Instant;
import java.util.*;

@Singleton
public class DynamoDbService {

    private static final Logger LOG = LoggerFactory.getLogger(DynamoDbService.class);

    private final DynamoDbClient dbClient;
    @Value("${dynamodb.table-name:valstats}")
    private String tableName = "valstats";

    public DynamoDbService(DynamoDbClient dbClient) {
        this.dbClient = dbClient;
    }

    /**
     * Runs once when the application starts.
     * Verifies DynamoDB connectivity, region, IAM permissions, and table existence.
     */
    @EventListener
    void onStartup(StartupEvent event) {
        try {
            dbClient.describeTable(
                    DescribeTableRequest.builder()
                            .tableName(tableName)
                            .build()
            );

            LOG.info("Successfully connected to DynamoDB table: {}", tableName);

        } catch (ResourceNotFoundException e) {
            LOG.error("DynamoDB table '{}' does not exist", tableName, e);
        } catch (DynamoDbException e) {
            LOG.error("Failed to connect to DynamoDB", e);
        }
    }

    public void putItem(Map<String, AttributeValue> item) {
        PutItemRequest request = PutItemRequest.builder()
                .tableName(tableName)
                .item(item)
                .build();

        dbClient.putItem(request);
    }

    public void storeSeason(String seasonId, String shortCode) {
        String normalizedShort = SeasonNames.normalizeShortCode(shortCode);
        String displayName = SeasonNames.format(normalizedShort);
        if (seasonId == null || seasonId.isBlank() || displayName.isBlank()) return;

        Map<String, AttributeValue> item = new HashMap<>();
        item.put("PK", AttributeValue.fromS("METADATA#SEASONS"));
        item.put("SK", AttributeValue.fromS("SEASON#" + seasonId));
        item.put("seasonId", AttributeValue.fromS(seasonId));
        item.put("seasonShort", AttributeValue.fromS(normalizedShort));
        item.put("seasonName", AttributeValue.fromS(displayName));
        item.put("updatedAt", AttributeValue.fromS(Instant.now().toString()));
        putItem(item);
    }

    /** Current name and tag for each PUUID that has a stored profile (batch read). */
    public Map<String, Map<String, String>> getProfileNames(Collection<String> puuids) {
        Map<String, Map<String, String>> result = new HashMap<>();
        List<Map<String, AttributeValue>> keys = puuids.stream().distinct().map(puuid -> Map.of(
                "PK", AttributeValue.fromS("PLAYER#" + puuid), "SK", AttributeValue.fromS("PROFILE"))).toList();
        for (int start = 0; start < keys.size(); start += 100) {
            Map<String, KeysAndAttributes> pending = Map.of(tableName, KeysAndAttributes.builder()
                    .keys(keys.subList(start, Math.min(start + 100, keys.size())))
                    .projectionExpression("puuid, #n, #t")
                    .expressionAttributeNames(Map.of("#n", "name", "#t", "tag")).build());
            for (int attempt = 0; !pending.isEmpty() && attempt < 3; attempt++) {
                try {
                    BatchGetItemResponse response = dbClient.batchGetItem(
                            BatchGetItemRequest.builder().requestItems(pending).build());
                    for (var item : response.responses().getOrDefault(tableName, List.of())) {
                        String puuid = item.containsKey("puuid") ? item.get("puuid").s() : null;
                        String name = item.containsKey("name") ? item.get("name").s() : null;
                        String tag = item.containsKey("tag") ? item.get("tag").s() : null;
                        if (puuid != null && name != null && !name.isBlank() && tag != null && !tag.isBlank()) {
                            result.put(puuid, Map.of("name", name, "tag", tag));
                        }
                    }
                    pending = response.unprocessedKeys();
                } catch (DynamoDbException e) {
                    LOG.warn("Could not read profile names: {}", e.getMessage());
                    return result;
                }
            }
        }
        return result;
    }

    public Optional<Map<String, String>> getSeason(String seasonId) {
        if (seasonId == null || seasonId.isBlank()) return Optional.empty();
        GetItemResponse response = dbClient.getItem(GetItemRequest.builder()
                .tableName(tableName)
                .key(Map.of(
                        "PK", AttributeValue.fromS("METADATA#SEASONS"),
                        "SK", AttributeValue.fromS("SEASON#" + seasonId)
                ))
                .consistentRead(false)
                .build());
        if (!response.hasItem() || response.item().isEmpty()) return Optional.empty();
        Map<String, AttributeValue> item = response.item();
        return Optional.of(Map.of(
                "id", seasonId,
                "short", item.getOrDefault("seasonShort", AttributeValue.fromS("")).s(),
                "name", item.getOrDefault("seasonName", AttributeValue.fromS("")).s()
        ));
    }

    public QueryResponse queryByPk(String pk) {
        return dbClient.query(QueryRequest.builder()
                .tableName(tableName)
                .keyConditionExpression("PK = :pk")
                .expressionAttributeValues(Map.of(
                        ":pk", AttributeValue.fromS(pk)
                ))
                .build());
    }

    public List<Map<String, AttributeValue>> queryByPkPrefix(String pk, String skPrefix) {
        List<Map<String, AttributeValue>> items = new ArrayList<>();
        Map<String, AttributeValue> cursor = null;
        do {
            QueryRequest.Builder request = QueryRequest.builder()
                    .tableName(tableName)
                    .keyConditionExpression("PK = :pk AND begins_with(SK, :prefix)")
                    .expressionAttributeValues(Map.of(
                            ":pk", AttributeValue.fromS(pk),
                            ":prefix", AttributeValue.fromS(skPrefix)));
            if (cursor != null && !cursor.isEmpty()) request.exclusiveStartKey(cursor);
            QueryResponse response = dbClient.query(request.build());
            items.addAll(response.items());
            cursor = response.lastEvaluatedKey();
        } while (cursor != null && !cursor.isEmpty());
        return items;
    }

    public boolean tryQueueBackfill(String puuid, String scope) {
        long now = Instant.now().getEpochSecond();
        long leaseSeconds = 600; // Include SQS wait time and the worker's upstream retry budget.
        try {
            dbClient.updateItem(UpdateItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid),
                            "SK", AttributeValue.fromS("SYNC#" + scope)))
                    .updateExpression("SET #status = :queued, leaseUntil = :lease, updatedAt = :updated")
                    .conditionExpression("attribute_not_exists(#status) OR #status IN (:complete, :failed) OR leaseUntil < :now")
                    .expressionAttributeNames(Map.of("#status", "status"))
                    .expressionAttributeValues(Map.of(
                            ":queued", AttributeValue.fromS("QUEUED"),
                            ":complete", AttributeValue.fromS("COMPLETE"),
                            ":failed", AttributeValue.fromS("FAILED"),
                            ":now", AttributeValue.fromN(String.valueOf(now)),
                            ":lease", AttributeValue.fromN(String.valueOf(now + leaseSeconds)),
                            ":updated", AttributeValue.fromS(Instant.now().toString())))
                    .build());
            return true;
        } catch (ConditionalCheckFailedException ignored) {
            return false;
        }
    }

    public void updateBackfillState(String puuid, String scope, String status, int nextPage) {
        long now = Instant.now().getEpochSecond();
        long leaseSeconds = 600;
        try {
            dbClient.updateItem(UpdateItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid),
                            "SK", AttributeValue.fromS("SYNC#" + scope)))
                    .updateExpression("SET #status = :status, nextPage = :page, leaseUntil = :lease, updatedAt = :updated")
                    // SQS is at-least-once and multiple workers may overlap. An
                    // older delivery must never move a checkpoint backwards.
                    .conditionExpression("attribute_not_exists(nextPage) OR nextPage < :page "
                            + "OR (nextPage = :page AND (#status <> :complete OR :status = :complete))")
                    .expressionAttributeNames(Map.of("#status", "status"))
                    .expressionAttributeValues(Map.of(
                            ":status", AttributeValue.fromS(status),
                            ":complete", AttributeValue.fromS("COMPLETE"),
                            ":page", AttributeValue.fromN(String.valueOf(nextPage)),
                            ":lease", AttributeValue.fromN(String.valueOf("COMPLETE".equals(status) ? now : now + leaseSeconds)),
                            ":updated", AttributeValue.fromS(Instant.now().toString())))
                    .build());
        } catch (ConditionalCheckFailedException staleUpdate) {
            LOG.debug("Ignored stale {} backfill update for {} at page {}", scope, puuid, nextPage);
        }
    }

    public Optional<Map<String, Object>> getBackfillState(String puuid, String scope) {
        GetItemResponse response = dbClient.getItem(GetItemRequest.builder().tableName(tableName)
                .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid),
                        "SK", AttributeValue.fromS("SYNC#" + scope))).build());
        if (!response.hasItem()) return Optional.empty();
        Map<String, AttributeValue> item = response.item();
        String status = item.getOrDefault("status", AttributeValue.fromS("UNKNOWN")).s();
        long leaseUntil = Long.parseLong(item.getOrDefault("leaseUntil", AttributeValue.fromN("0")).n());
        long now = Instant.now().getEpochSecond();
        boolean stalled = ("RUNNING".equals(status) || "QUEUED".equals(status))
                && leaseUntil > 0 && leaseUntil < now;
        Map<String, Object> state = new HashMap<>();
        state.put("status", stalled ? "STALLED" : status);
        state.put("nextPage", Long.parseLong(item.getOrDefault("nextPage", AttributeValue.fromN("1")).n()));
        state.put("updatedAt", item.getOrDefault("updatedAt", AttributeValue.fromS("")).s());
        state.put("leaseUntil", leaseUntil);
        state.put("refreshing", !stalled && ("RUNNING".equals(status) || "QUEUED".equals(status)));
        return Optional.of(state);
    }

    /**
     * Get stored matches for a player with pagination.
     * Returns matches ordered by game start time (newest first).
     */
    public List<Map<String, AttributeValue>> getStoredMatchesForPlayer(String puuid, int size, int page) {
        try {
            List<Map<String, AttributeValue>> allItems = new ArrayList<>();
            Map<String, AttributeValue> lastEvaluatedKey = null;

            do {
                QueryRequest.Builder builder = QueryRequest.builder()
                        .tableName(tableName)
                        .keyConditionExpression("PK = :pk AND begins_with(SK, :seasonPrefix)")
                        .expressionAttributeValues(Map.of(
                                ":pk", AttributeValue.fromS("PLAYER#" + puuid),
                                ":seasonPrefix", AttributeValue.fromS("SEASON#")
                        ))
                        .scanIndexForward(false); // newest first

                if (lastEvaluatedKey != null && !lastEvaluatedKey.isEmpty()) {
                    builder.exclusiveStartKey(lastEvaluatedKey);
                }

                QueryResponse response = dbClient.query(builder.build());
                allItems.addAll(response.items());
                lastEvaluatedKey = response.lastEvaluatedKey();

            } while (lastEvaluatedKey != null && !lastEvaluatedKey.isEmpty());

            // ONLY KEEP MATCH ROWS
            allItems = allItems.stream()
                    .filter(item -> item.get("SK").s().contains("#MATCH#"))
                    .toList();


            // PAGINATION AFTER FILTERING
            // A player with no match rows simply has no history yet. A legacy
            // full-table Scan fallback used to run here; no legacy rows remain,
            // and the scan added 5-9 seconds to every new-account page load.
            int startIndex = Math.max(0, (page - 1) * size);
            int endIndex = Math.min(startIndex + size, allItems.size());
            return startIndex >= allItems.size()
                    ? Collections.emptyList()
                    : allItems.subList(startIndex, endIndex);

        } catch (DynamoDbException e) {
            LOG.error("Error getting stored matches for player: {}", puuid, e);
            return Collections.emptyList();
        }
    }

    /**
     * Lightweight per-match season facts (SK, seasonName, seasonShort) across a
     * player's stored matches, for act discovery without reading full rows.
     */
    public List<Map<String, AttributeValue>> getStoredMatchSeasonKeys(String puuid) {
        List<Map<String, AttributeValue>> rows = new ArrayList<>();
        Map<String, AttributeValue> lastEvaluatedKey = null;
        do {
            QueryRequest.Builder builder = QueryRequest.builder()
                    .tableName(tableName)
                    .keyConditionExpression("PK = :pk AND begins_with(SK, :seasonPrefix)")
                    .expressionAttributeValues(Map.of(
                            ":pk", AttributeValue.fromS("PLAYER#" + puuid),
                            ":seasonPrefix", AttributeValue.fromS("SEASON#")
                    ))
                    .projectionExpression("SK, seasonName, seasonShort");
            if (lastEvaluatedKey != null && !lastEvaluatedKey.isEmpty()) {
                builder.exclusiveStartKey(lastEvaluatedKey);
            }
            QueryResponse response = dbClient.query(builder.build());
            for (Map<String, AttributeValue> item : response.items()) {
                AttributeValue sk = item.get("SK");
                if (sk != null && sk.s() != null && sk.s().contains("#MATCH#")) rows.add(item);
            }
            lastEvaluatedKey = response.lastEvaluatedKey();
        } while (lastEvaluatedKey != null && !lastEvaluatedKey.isEmpty());
        return rows;
    }

    /**
     * Distinct game modes (value -> display name) across a player's stored matches.
     * Projects only the mode attributes, so it stays fast for large histories.
     */
    public Map<String, String> getStoredMatchModes(String puuid) {
        Map<String, String> modes = new java.util.TreeMap<>();
        Map<String, AttributeValue> lastEvaluatedKey = null;
        do {
            QueryRequest.Builder builder = QueryRequest.builder()
                    .tableName(tableName)
                    .keyConditionExpression("PK = :pk AND begins_with(SK, :seasonPrefix)")
                    .expressionAttributeValues(Map.of(
                            ":pk", AttributeValue.fromS("PLAYER#" + puuid),
                            ":seasonPrefix", AttributeValue.fromS("SEASON#")
                    ))
                    .projectionExpression("SK, #mode, modeName")
                    .expressionAttributeNames(Map.of("#mode", "mode"));
            if (lastEvaluatedKey != null && !lastEvaluatedKey.isEmpty()) {
                builder.exclusiveStartKey(lastEvaluatedKey);
            }
            QueryResponse response = dbClient.query(builder.build());
            for (Map<String, AttributeValue> item : response.items()) {
                AttributeValue sk = item.get("SK");
                AttributeValue mode = item.get("mode");
                if (sk == null || !sk.s().contains("#MATCH#") || mode == null
                        || mode.s() == null || mode.s().isBlank()) continue;
                AttributeValue name = item.get("modeName");
                modes.putIfAbsent(mode.s(), name != null && name.s() != null && !name.s().isBlank()
                        ? name.s() : mode.s());
            }
            lastEvaluatedKey = response.lastEvaluatedKey();
        } while (lastEvaluatedKey != null && !lastEvaluatedKey.isEmpty());
        return modes;
    }

    public QueryResponse getMatchesFromGSI(
            String puuid,
            int size,
            Map<String, AttributeValue> lastKey
    ) {
        QueryRequest.Builder builder = QueryRequest.builder()
                .tableName(tableName)
                .indexName("GSI1") // 🔥 THIS FIXES EVERYTHING
                .keyConditionExpression("GSI1PK = :pk")
                .expressionAttributeValues(Map.of(
                        ":pk", AttributeValue.fromS("PLAYER#" + puuid)
                ))
                .scanIndexForward(false) // newest first
                .limit(size);

        if (lastKey != null && !lastKey.isEmpty()) {
            builder.exclusiveStartKey(lastKey);
        }

        return dbClient.query(builder.build());
    }

    public QueryResponse getMatchesBySeasonPaginated(
            String puuid,
            String act,
            int limit,
            Map<String, AttributeValue> exclusiveStartKey
    ) {
        QueryRequest.Builder builder = QueryRequest.builder()
                .tableName(tableName)
                .keyConditionExpression("PK = :pk AND begins_with(SK, :seasonPrefix)")
                .expressionAttributeValues(Map.of(
                        ":pk", AttributeValue.fromS("PLAYER#" + puuid),
                        ":seasonPrefix", AttributeValue.fromS("SEASON#" + act)
                ))
                .limit(limit)
                .scanIndexForward(false); // newest first

        if (exclusiveStartKey != null) {
            builder.exclusiveStartKey(exclusiveStartKey);
        }

        return dbClient.query(builder.build());
    }

    /**
     * Get full match data by match ID.
     */
    public Optional<Map<String, AttributeValue>> getMatchById(String matchId) {
        try {
            GetItemResponse response = dbClient.getItem(GetItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(
                            "PK", AttributeValue.fromS("MATCH#" + matchId),
                            "SK", AttributeValue.fromS("METADATA")
                    ))
                    .build());

            if (response.hasItem() && !response.item().isEmpty()) {
                return Optional.of(response.item());
            }
        } catch (DynamoDbException e) {
            LOG.error("Error getting match: {}", matchId, e);
        }
        return Optional.empty();
    }

    /**
     * Get all players in a match.
     */
    public List<Map<String, AttributeValue>> getMatchPlayers(String matchId) {
        List<Map<String, AttributeValue>> items = new ArrayList<>();
        Map<String, AttributeValue> lastEvaluatedKey = null;

        do {
            QueryRequest.Builder builder = QueryRequest.builder()
                    .tableName(tableName)
                    .keyConditionExpression("PK = :pk AND begins_with(SK, :playerPrefix)")
                    .expressionAttributeValues(Map.of(
                            ":pk", AttributeValue.fromS("MATCH#" + matchId),
                            ":playerPrefix", AttributeValue.fromS("PLAYER#")
                    ));

            if (lastEvaluatedKey != null && !lastEvaluatedKey.isEmpty()) {
                builder.exclusiveStartKey(lastEvaluatedKey);
            }

            QueryResponse response = dbClient.query(builder.build());
            items.addAll(response.items());
            lastEvaluatedKey = response.lastEvaluatedKey();

        } while (lastEvaluatedKey != null && !lastEvaluatedKey.isEmpty());

        return items;
    }

    /**
     * Store MMR history entry for a player.
     */
    public void storeMMREntry(
            String puuid,
            String matchId,
            int rr,
            int mmr,
            int rankingInTier,
            int currentTier,
            String rank,
            long timestamp
    ){
        storeMMREntry(new MmrEntry(matchId, rr, mmr, rankingInTier, currentTier, rank, timestamp, null, null, null), puuid);
    }

    /** One competitive game's rank movement, as Henrik reports it. */
    public record MmrEntry(String matchId, int rrChange, int elo, int rankingInTier, int tier, String rank,
                           long timestamp, String seasonId, String seasonShort, String mapName) { }

    private Map<String, AttributeValue> mmrItem(String puuid, MmrEntry entry) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("PK", AttributeValue.fromS("PLAYER#" + puuid));
        item.put("SK", AttributeValue.fromS("MMR#" + entry.timestamp() + "#" + entry.matchId()));
        item.put("matchId", AttributeValue.fromS(entry.matchId()));
        item.put("rr", AttributeValue.fromN(String.valueOf(entry.rrChange())));
        item.put("mmr", AttributeValue.fromN(String.valueOf(entry.elo())));
        item.put("ranking_in_tier", AttributeValue.fromN(String.valueOf(entry.rankingInTier())));
        item.put("currenttier", AttributeValue.fromN(String.valueOf(entry.tier())));
        item.put("rank", AttributeValue.fromS(entry.rank() == null || entry.rank().isBlank() ? "Unknown" : entry.rank()));
        item.put("timestamp", AttributeValue.fromN(String.valueOf(entry.timestamp())));
        item.put("storedAt", AttributeValue.fromS(Instant.now().toString()));
        if (entry.seasonId() != null && !entry.seasonId().isBlank()) item.put("seasonId", AttributeValue.fromS(entry.seasonId()));
        if (entry.seasonShort() != null && !entry.seasonShort().isBlank()) item.put("seasonShort", AttributeValue.fromS(entry.seasonShort()));
        if (entry.mapName() != null && !entry.mapName().isBlank()) item.put("map", AttributeValue.fromS(entry.mapName()));
        return item;
    }

    /**
     * Writes many MMR rows at once, skipping matches the player already has a row for.
     * Returns the number of rows written.
     */
    public int storeMMREntries(String puuid, Collection<MmrEntry> entries) {
        Set<String> known = new HashSet<>();
        for (var row : getMMRHistory(puuid)) {
            if (row.containsKey("matchId")) known.add(row.get("matchId").s());
        }
        List<WriteRequest> writes = new ArrayList<>();
        for (MmrEntry entry : entries) {
            if (entry.matchId() == null || entry.matchId().isBlank() || !known.add(entry.matchId())) continue;
            writes.add(WriteRequest.builder().putRequest(PutRequest.builder().item(mmrItem(puuid, entry)).build()).build());
        }
        int written = 0;
        for (int start = 0; start < writes.size(); start += 25) {
            List<WriteRequest> chunk = writes.subList(start, Math.min(writes.size(), start + 25));
            Map<String, List<WriteRequest>> pending = Map.of(tableName, chunk);
            for (int attempt = 0; attempt < 5 && !pending.isEmpty(); attempt++) {
                if (attempt > 0) {
                    try { Thread.sleep(50L << attempt); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
                try {
                    pending = dbClient.batchWriteItem(BatchWriteItemRequest.builder().requestItems(pending).build())
                            .unprocessedItems();
                } catch (DynamoDbException e) {
                    LOG.error("Failed to store MMR history batch for {}", puuid, e);
                    break;
                }
            }
            int left = pending == null ? 0 : pending.values().stream().mapToInt(List::size).sum();
            written += chunk.size() - left;
        }
        return written;
    }

    /** Epoch seconds of the last full stored-MMR-history import, or 0 if never. */
    public long getMmrHistoryImportedAt(String puuid) {
        try {
            var item = dbClient.getItem(GetItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid), "SK", AttributeValue.fromS("PROFILE")))
                    .projectionExpression("mmrHistoryImportedAt")
                    .build()).item();
            var value = item == null ? null : item.get("mmrHistoryImportedAt");
            return value == null || value.n() == null ? 0L : Long.parseLong(value.n());
        } catch (DynamoDbException | NumberFormatException e) {
            LOG.warn("Could not read MMR import marker for {}: {}", puuid, e.getMessage());
            return 0L;
        }
    }

    /** Records a finished import on the player's existing PROFILE row (never creates one). */
    public void markMmrHistoryImported(String puuid, long epochSeconds) {
        try {
            dbClient.updateItem(UpdateItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid), "SK", AttributeValue.fromS("PROFILE")))
                    .updateExpression("SET mmrHistoryImportedAt = :t")
                    .conditionExpression("attribute_exists(PK)")
                    .expressionAttributeValues(Map.of(":t", AttributeValue.fromN(String.valueOf(epochSeconds))))
                    .build());
        } catch (ConditionalCheckFailedException e) {
            LOG.debug("No PROFILE row to mark MMR import for {}", puuid);
        } catch (DynamoDbException e) {
            LOG.warn("Could not mark MMR import for {}: {}", puuid, e.getMessage());
        }
    }

    public void storeMMREntry(MmrEntry entry, String puuid) {
        Map<String, AttributeValue> item = mmrItem(puuid, entry);
        String matchId = entry.matchId();

        try {
            dbClient.putItem(PutItemRequest.builder()
                    .tableName(tableName)
                    .item(item)
                    .conditionExpression("attribute_not_exists(PK) AND attribute_not_exists(SK)")
                    .build());

        } catch (ConditionalCheckFailedException e) {
            // Already exists
            LOG.debug("MMR entry already exists for match {} player {}", matchId, puuid);
        } catch (DynamoDbException e) {
            LOG.error("Failed to store MMR entry", e);
        }
    }

    /**
     * Get MMR history for a player.
     */
    public List<Map<String, AttributeValue>> getMMRHistory(String puuid) {
        List<Map<String, AttributeValue>> items = new ArrayList<>();
        Map<String, AttributeValue> lastEvaluatedKey = null;

        do {
            QueryRequest.Builder builder = QueryRequest.builder()
                    .tableName(tableName)
                    .keyConditionExpression("PK = :pk AND begins_with(SK, :mmrPrefix)")
                    .expressionAttributeValues(Map.of(
                            ":pk", AttributeValue.fromS("PLAYER#" + puuid),
                            ":mmrPrefix", AttributeValue.fromS("MMR#")
                    ))
                    .scanIndexForward(false);

            if (lastEvaluatedKey != null && !lastEvaluatedKey.isEmpty()) {
                builder.exclusiveStartKey(lastEvaluatedKey);
            }

            QueryResponse response = dbClient.query(builder.build());
            items.addAll(response.items());
            lastEvaluatedKey = response.lastEvaluatedKey();

        } while (lastEvaluatedKey != null && !lastEvaluatedKey.isEmpty());

        return items;
    }

    /**
     * Get player season aggregates.
     */
    public List<Map<String, AttributeValue>> getPlayerSeasonStats(String puuid) {
        QueryResponse response = dbClient.query(QueryRequest.builder()
                .tableName(tableName)
                .keyConditionExpression("PK = :pk AND begins_with(SK, :seasonPrefix)")
                .expressionAttributeValues(Map.of(
                        ":pk", AttributeValue.fromS("PLAYER#" + puuid),
                        ":seasonPrefix", AttributeValue.fromS("SEASON#")
                ))
                .build());

        return response.items();
    }

    public List<Map<String, AttributeValue>> getMatchesBySeason(
            String puuid,
            String seasonId,
            int size,
            int page
    ) {
        List<Map<String, AttributeValue>> items = new ArrayList<>();
        Map<String, AttributeValue> lastKey = null;

        do {
            QueryRequest.Builder builder = QueryRequest.builder()
                    .tableName(tableName)
                    .keyConditionExpression("PK = :pk AND begins_with(SK, :seasonPrefix)")
                    .expressionAttributeValues(Map.of(
                            ":pk", AttributeValue.fromS("PLAYER#" + puuid),
                            ":seasonPrefix", AttributeValue.fromS("SEASON#" + seasonId)
                    ))
                    .scanIndexForward(false);

            if (lastKey != null && !lastKey.isEmpty()) {
                builder.exclusiveStartKey(lastKey);
            }

            QueryResponse response = dbClient.query(builder.build());
            items.addAll(response.items());
            lastKey = response.lastEvaluatedKey();

        } while (lastKey != null && !lastKey.isEmpty());

        items = items.stream()
                .filter(item -> item.get("SK").s().contains("#MATCH#"))
                .toList();

        // pagination
        int startIndex = Math.max(0, (page - 1) * size);
        int endIndex = Math.min(startIndex + size, items.size());

        return startIndex >= items.size()
                ? Collections.emptyList()
                : items.subList(startIndex, endIndex);
    }

    /**
     * Get player stats for a specific season.
     */
    public Optional<Map<String, AttributeValue>> getPlayerSeasonStats(String puuid, String seasonId) {
        try {
            GetItemResponse response = dbClient.getItem(GetItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(
                            "PK", AttributeValue.fromS("PLAYER#" + puuid),
                            "SK", AttributeValue.fromS("SEASON#" + seasonId)
                    ))
                    .build());

            if (response.hasItem() && !response.item().isEmpty()) {
                return Optional.of(response.item());
            }
        } catch (DynamoDbException e) {
            LOG.error("Error getting season stats for player {} season {}", puuid, seasonId, e);
        }
        return Optional.empty();
    }

    /**
     * Get aggregated stats across all seasons for a player.
     */
    public Map<String, Long> getPlayerTotalStats(String puuid) {
        try {
            GetItemResponse response = dbClient.getItem(GetItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(
                            "PK", AttributeValue.fromS("PLAYER#" + puuid),
                            "SK", AttributeValue.fromS("TOTAL")
                    ))
                    .build());

            if (!response.hasItem() || response.item().isEmpty()) {
                return new HashMap<>();
            }

            Map<String, AttributeValue> item = response.item();
            Map<String, Long> stats = new HashMap<>();

            stats.put("matches_played", getLong(item, "matches_played"));
            stats.put("total_kills", getLong(item, "total_kills"));
            stats.put("total_deaths", getLong(item, "total_deaths"));
            stats.put("total_assists", getLong(item, "total_assists"));
            stats.put("total_score", getLong(item, "total_score"));
            stats.put("total_headshots", getLong(item, "total_headshots"));
            stats.put("total_bodyshots", getLong(item, "total_bodyshots"));
            stats.put("total_legshots", getLong(item, "total_legshots"));
            stats.put("total_damage", getLong(item, "total_damage"));
            stats.put("total_rounds", getLong(item, "total_rounds"));

            return stats;

        } catch (Exception e) {
            LOG.error("Failed to get totals", e);
            return new HashMap<>();
        }
    }

    // ADD THIS METHOD
    public void updatePlayerTotals(
            String puuid,
            int kills,
            int deaths,
            int assists,
            int score,
            int headshots,
            int bodyshots,
            int legshots
    ) {
        Map<String, AttributeValue> key = Map.of(
                "PK", AttributeValue.fromS("PLAYER#" + puuid),
                "SK", AttributeValue.fromS("TOTAL")
        );

        Map<String, String> names = Map.of(
                "#mp", "matches_played"
        );

        Map<String, AttributeValue> values = Map.of(
                ":one", AttributeValue.fromN("1"),
                ":kills", AttributeValue.fromN(String.valueOf(kills)),
                ":deaths", AttributeValue.fromN(String.valueOf(deaths)),
                ":assists", AttributeValue.fromN(String.valueOf(assists)),
                ":score", AttributeValue.fromN(String.valueOf(score)),
                ":hs", AttributeValue.fromN(String.valueOf(headshots)),
                ":bs", AttributeValue.fromN(String.valueOf(bodyshots)),
                ":ls", AttributeValue.fromN(String.valueOf(legshots))
        );

        UpdateItemRequest request = UpdateItemRequest.builder()
                .tableName(tableName)
                .key(key)
                .updateExpression("""
                ADD #mp :one,
                    total_kills :kills,
                    total_deaths :deaths,
                    total_assists :assists,
                    total_score :score,
                    total_headshots :hs,
                    total_bodyshots :bs,
                    total_legshots :ls
            """)
                .expressionAttributeNames(names)
                .expressionAttributeValues(values)
                .build();

        dbClient.updateItem(request);
    }

    /**
     * Get the last time a player's recently played matches were updated.
     * Used to enforce the 5-minute cooldown for the matches endpoint.
     */
    public Optional<Long> getPlayerLastRecentMatchUpdate(String region, String name, String tag) {
        return getPlayerLastRecentMatchUpdate(region, name, tag, "all");
    }

    public Optional<Long> getPlayerLastRecentMatchUpdate(String region, String name, String tag, String mode) {
        try {
            String pk = String.format("PLAYER_UPDATE#%s#%s#%s", region, name, tag);
            GetItemResponse response = dbClient.getItem(GetItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(
                            "PK", AttributeValue.fromS(pk),
                            "SK", AttributeValue.fromS("all".equals(mode) ? "RECENT_MATCHES" : "RECENT_MATCHES#" + mode)
                    ))
                    .projectionExpression("updatedAt, recentFetchVersion")
                    .build());

            // Older cooldowns cover only the old ten-match fetch. Upgrade them on the next visit.
            if (response.hasItem() && response.item().containsKey("updatedAt")
                    && "2".equals(response.item().getOrDefault("recentFetchVersion", AttributeValue.fromN("0")).n())) {
                return Optional.of(Long.parseLong(response.item().get("updatedAt").n()));
            }
        } catch (Exception e) {
            LOG.debug("Error getting last recent match update time", e);
        }
        return Optional.empty();
    }

    /**
     * Update the timestamp for when a player's recently played matches were last updated.
     */
    public void updatePlayerLastRecentMatchUpdate(String region, String name, String tag) {
        updatePlayerLastRecentMatchUpdate(region, name, tag, "all");
    }

    public void updatePlayerLastRecentMatchUpdate(String region, String name, String tag, String mode) {
        try {
            String pk = String.format("PLAYER_UPDATE#%s#%s#%s", region, name, tag);
            long now = System.currentTimeMillis() / 1000;

            dbClient.updateItem(UpdateItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(
                            "PK", AttributeValue.fromS(pk),
                            "SK", AttributeValue.fromS("all".equals(mode) ? "RECENT_MATCHES" : "RECENT_MATCHES#" + mode)
                    ))
                    .updateExpression("SET updatedAt = :now, recentFetchVersion = :version")
                    .expressionAttributeValues(Map.of(
                            ":now", AttributeValue.fromN(String.valueOf(now)),
                            ":version", AttributeValue.fromN("2")
                    ))
                    .build());

            LOG.debug("Updated recent match timestamp for {}#{} in {}", name, tag, region);
        } catch (DynamoDbException e) {
            LOG.error("Failed to update recent match timestamp", e);
        }
    }

    /** A strongly consistent recent slice also covers matches without season metadata. */
    public void putRecentMatchSnapshot(String puuid, String mode, List<Map<String, AttributeValue>> rows) {
        putItem(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid),
                "SK", AttributeValue.fromS("RECENT_SNAPSHOT#" + mode),
                "matches", AttributeValue.fromL(rows.stream().map(AttributeValue::fromM).toList())));
    }

    public Optional<List<Map<String, AttributeValue>>> getRecentMatchSnapshot(String puuid, String mode) {
        var response = dbClient.getItem(GetItemRequest.builder().tableName(tableName).consistentRead(true)
                .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid),
                        "SK", AttributeValue.fromS("RECENT_SNAPSHOT#" + mode))).build());
        if (!response.hasItem() || !response.item().containsKey("matches")) return Optional.empty();
        return Optional.of(response.item().get("matches").l().stream().map(AttributeValue::m).toList());
    }

    private long getLong(Map<String, AttributeValue> map, String key) {
        return map.containsKey(key) ? Long.parseLong(map.get(key).n()) : 0L;
    }

}

