package com.valstats.service.player;

import io.micronaut.context.annotation.Value;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Comparator;

@Singleton
public class PlayerCacheService {

    private static final Logger LOG = LoggerFactory.getLogger(PlayerCacheService.class);
    private static final long FETCH_COOLDOWN_SECONDS = 180; // 3 minutes
    private static final long NAME_HISTORY_WORKER_LEASE_SECONDS = 360; // SQS visibility is five minutes
    private static final String NAME_HISTORY_META_SK = "NAME_HISTORY_META_V3";
    private static final String NAME_HISTORY_CHECKPOINT_PREFIX = "NAME_HISTORY_CHECKPOINT_V3#";

    /** How long a cached Riot ID is trusted before a background by-PUUID re-check. */
    public static final long IDENTITY_REVALIDATE_SECONDS = 60L * 60;

    private final DynamoDbClient ddb;
    private final AccountProfileWriter identityWriter;
    @Value("${dynamodb.table-name:valstats}")
    private String tableName = "valstats";

    @jakarta.inject.Inject
    public PlayerCacheService(DynamoDbClient ddb, AccountProfileWriter identityWriter) {
        this.ddb = ddb;
        this.identityWriter = identityWriter;
    }

    public PlayerCacheService(DynamoDbClient ddb) {
        this(ddb, new AccountProfileWriter(ddb));
    }

    /**
     * Get the last time we fetched data for this player from the external API.
     */
    public Optional<Instant> getLastFetchTime(String puuid) {
        try {
            GetItemResponse response = ddb.getItem(GetItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(
                            "PK", AttributeValue.fromS("PLAYER#" + puuid),
                            "SK", AttributeValue.fromS("PROFILE")
                    ))
                    .projectionExpression("lastFetchTime")
                    .build());

            if (response.hasItem() && response.item().containsKey("lastFetchTime")) {
                return Optional.of(Instant.parse(response.item().get("lastFetchTime").s()));
            }
        } catch (Exception e) {
            LOG.error("Error getting last fetch time for player: {}", puuid, e);
        }
        return Optional.empty();
    }

    /**
     * Check if we can fetch from the external API (cooldown has passed).
     */
    public boolean canFetchFromApi(String puuid) {
        Optional<Instant> lastFetch = getLastFetchTime(puuid);
        if (lastFetch.isEmpty()) {
            return true; // Never fetched before
        }

        long secondsSinceLastFetch = Instant.now().getEpochSecond() - lastFetch.get().getEpochSecond();
        return secondsSinceLastFetch >= FETCH_COOLDOWN_SECONDS;
    }

    /**
     * Get seconds remaining until next fetch is allowed.
     */
    public long getSecondsUntilNextFetch(String puuid) {
        Optional<Instant> lastFetch = getLastFetchTime(puuid);
        if (lastFetch.isEmpty()) {
            return 0;
        }

        long secondsSinceLastFetch = Instant.now().getEpochSecond() - lastFetch.get().getEpochSecond();
        return Math.max(0, FETCH_COOLDOWN_SECONDS - secondsSinceLastFetch);
    }

    /**
     * Update the last fetch time for a player.
     */
    public void updateLastFetchTime(String puuid, String name, String tag, String region) {
        String now = Instant.now().toString();

        Map<String, AttributeValue> item = new HashMap<>();
        item.put("PK", AttributeValue.fromS("PLAYER#" + puuid));
        item.put("SK", AttributeValue.fromS("PROFILE"));
        item.put("puuid", AttributeValue.fromS(puuid));
        item.put("name", AttributeValue.fromS(name));
        item.put("tag", AttributeValue.fromS(tag));
        item.put("region", AttributeValue.fromS(region));
        item.put("lastFetchTime", AttributeValue.fromS(now));
        item.put("updatedAt", AttributeValue.fromS(now));

        try {
            ddb.putItem(PutItemRequest.builder()
                    .tableName(tableName)
                    .item(item)
                    .build());
            LOG.debug("Updated last fetch time for player: {}", puuid);
        } catch (DynamoDbException e) {
            LOG.error("Failed to update last fetch time for player: {}", puuid, e);
        }
    }

    /**
     * Store or update player profile with puuid lookup by name#tag.
     */
    /**
     * Store a name#tag -> puuid pair that Henrik's account endpoint just confirmed.
     * Only call this with data fetched now; anything older must use
     * {@link #storeObservedPlayerIdentity} so it cannot overwrite a newer name.
     */
    public void storePlayerProfile(String puuid, String name, String tag, String region) {
        identityWriter.moveIdentity(puuid, name, tag, region, Instant.now().getEpochSecond(), true);
        recordPlayerName(puuid, name, tag, Instant.now().getEpochSecond());
    }

    /**
     * Seed an identity from an unverified source (a client-supplied PUUID, or a
     * name taken from history). It only fills in a player we know nothing about and
     * is replaced by the next real observation or account fetch.
     */
    public void storeUnverifiedIdentity(String puuid, String name, String tag, String region) {
        identityWriter.moveIdentity(puuid, name, tag, region, 0L, false);
    }

    /**
     * Cache a player observed in a match. The match may be old, so this only
     * records name history and fills in or advances the current identity; it
     * never rolls a player back to a name they have since changed.
     */
    public void storeObservedPlayerIdentity(
            String puuid, String name, String tag, String region, long observedAt) {
        if (puuid == null || puuid.isBlank() || name == null || name.isBlank()
                || tag == null || tag.isBlank()) return;
        identityWriter.moveIdentity(puuid, name, tag, region, observedAt, false);
        recordPlayerName(puuid, name, tag, observedAt);
    }

    public void recordPlayerName(String puuid, String name, String tag, long observedAt) {
        if (puuid == null || puuid.isBlank()
                || name == null || name.isBlank() || "null".equalsIgnoreCase(name)
                || tag == null || tag.isBlank() || "null".equalsIgnoreCase(tag)) return;

        String normalized = (name + "#" + tag).toLowerCase(java.util.Locale.ROOT);
        Map<String, AttributeValue> key = Map.of(
                "PK", AttributeValue.fromS("PLAYER#" + puuid),
                "SK", AttributeValue.fromS("NAME#" + normalized)
        );
        Map<String, AttributeValue> values = Map.of(
                ":name", AttributeValue.fromS(name),
                ":tag", AttributeValue.fromS(tag),
                ":seen", AttributeValue.fromN(String.valueOf(observedAt)),
                ":now", AttributeValue.fromS(Instant.now().toString()),
                ":one", AttributeValue.fromN("1")
        );

        try {
            ddb.updateItem(UpdateItemRequest.builder()
                    .tableName(tableName).key(key)
                    .updateExpression("SET #n = :name, #t = :tag, firstSeen = if_not_exists(firstSeen, :seen), lastSeen = if_not_exists(lastSeen, :seen), updatedAt = :now ADD observations :one")
                    .expressionAttributeNames(Map.of("#n", "name", "#t", "tag"))
                    .expressionAttributeValues(values).build());
            updateObservedBoundary(key, "firstSeen", observedAt, "firstSeen > :seen");
            updateObservedBoundary(key, "lastSeen", observedAt, "lastSeen < :seen");
        } catch (DynamoDbException e) {
            LOG.error("Failed to record name history for player {}", puuid, e);
        }
    }

    private void updateObservedBoundary(Map<String, AttributeValue> key, String attribute, long observedAt, String condition) {
        try {
            ddb.updateItem(UpdateItemRequest.builder().tableName(tableName).key(key)
                    .updateExpression("SET " + attribute + " = :seen").conditionExpression(condition)
                    .expressionAttributeValues(Map.of(":seen", AttributeValue.fromN(String.valueOf(observedAt)))).build());
        } catch (ConditionalCheckFailedException ignored) {
            // The existing boundary is already correct.
        }
    }

    public List<Map<String, Object>> getPlayerNameHistory(String puuid) {
        QueryResponse response = ddb.query(QueryRequest.builder().tableName(tableName)
                .keyConditionExpression("PK = :pk AND begins_with(SK, :prefix)")
                .expressionAttributeValues(Map.of(
                        ":pk", AttributeValue.fromS("PLAYER#" + puuid),
                        ":prefix", AttributeValue.fromS("NAME#"))).build());

        String currentNameTag = getCurrentNameTag(puuid).orElse("");
        return response.items().stream().map(item -> {
                    String name = item.getOrDefault("name", AttributeValue.fromS("")).s();
                    String tag = item.getOrDefault("tag", AttributeValue.fromS("")).s();
                    Map<String, Object> result = new HashMap<>();
                    result.put("name", name);
                    result.put("tag", tag);
                    result.put("firstSeen", Long.parseLong(item.getOrDefault("firstSeen", AttributeValue.fromN("0")).n()));
                    result.put("lastSeen", Long.parseLong(item.getOrDefault("lastSeen", AttributeValue.fromN("0")).n()));
                    result.put("observations", Long.parseLong(item.getOrDefault("observations", AttributeValue.fromN("0")).n()));
                    result.put("current", (name + "#" + tag).equalsIgnoreCase(currentNameTag));
                    return result;
                }).filter(item -> !"null".equalsIgnoreCase((String) item.get("name"))
                        && !"null".equalsIgnoreCase((String) item.get("tag")))
                .sorted(Comparator.comparingLong(item -> -((Number) item.get("lastSeen")).longValue())).toList();
    }

    private Optional<String> getCurrentNameTag(String puuid) {
        GetItemResponse response = ddb.getItem(GetItemRequest.builder().tableName(tableName)
                .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid), "SK", AttributeValue.fromS("PROFILE")))
                .projectionExpression("#n, #t").expressionAttributeNames(Map.of("#n", "name", "#t", "tag")).build());
        if (!response.hasItem() || !response.item().containsKey("name") || !response.item().containsKey("tag")) return Optional.empty();
        return Optional.of(response.item().get("name").s() + "#" + response.item().get("tag").s());
    }

    public Optional<Map<String, String>> getCurrentIdentity(String puuid) {
        GetItemResponse response = ddb.getItem(GetItemRequest.builder().tableName(tableName)
                .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid), "SK", AttributeValue.fromS("PROFILE"))).build());
        if (!response.hasItem()) return Optional.empty();
        Map<String, AttributeValue> item = response.item();
        if (!item.containsKey("accountLevel") || !item.containsKey("cardSmall")) {
            return Optional.empty();
        }
        return Optional.of(Map.of(
                "name", item.getOrDefault("name", AttributeValue.fromS("")).s(),
                "tag", item.getOrDefault("tag", AttributeValue.fromS("")).s(),
                "region", item.getOrDefault("region", AttributeValue.fromS("na")).s()
        ));
    }

    public Optional<Map<String, Object>> getCachedAccount(String name, String tag) {
        Optional<String> puuid = getPuuidByNameTag(name, tag);
        if (puuid.isEmpty()) return Optional.empty();
        GetItemResponse response = ddb.getItem(GetItemRequest.builder().tableName(tableName)
                .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid.get()), "SK", AttributeValue.fromS("PROFILE")))
                .build());
        if (!response.hasItem()) return Optional.empty();
        Map<String, AttributeValue> item = response.item();
        // Identity resolution creates a minimal PROFILE row. Do not mistake it
        // for a complete account response or the card and account level will
        // remain missing indefinitely.
        if (!item.containsKey("accountLevel") || !item.containsKey("cardSmall")) {
            return Optional.empty();
        }
        Map<String, Object> data = new HashMap<>();
        data.put("puuid", puuid.get());
        data.put("name", item.getOrDefault("name", AttributeValue.fromS(name)).s());
        data.put("tag", item.getOrDefault("tag", AttributeValue.fromS(tag)).s());
        data.put("region", item.getOrDefault("region", AttributeValue.fromS("na")).s());
        if (item.containsKey("accountLevel")) data.put("account_level", Long.parseLong(item.get("accountLevel").n()));
        if (item.containsKey("identityObservedAt") && item.get("identityObservedAt").n() != null) {
            data.put("identity_checked_at", Long.parseLong(item.get("identityObservedAt").n()));
        }
        Map<String, String> card = new HashMap<>();
        for (String field : List.of("id", "small", "large", "wide")) {
            String attribute = "card" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
            if (item.containsKey(attribute)) card.put(field, item.get(attribute).s());
        }
        if (!card.isEmpty()) data.put("card", card);
        return Optional.of(data);
    }

    public Optional<Map<String, Object>> getCachedIdentity(String puuid) {
        if (puuid == null || puuid.isBlank()) return Optional.empty();
        GetItemResponse response = ddb.getItem(GetItemRequest.builder().tableName(tableName)
                .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid),
                        "SK", AttributeValue.fromS("PROFILE"))).build());
        if (!response.hasItem()) return Optional.empty();
        Map<String, AttributeValue> item = response.item();
        Map<String, Object> data = new HashMap<>();
        data.put("puuid", puuid);
        data.put("name", item.getOrDefault("name", AttributeValue.fromS("")).s());
        data.put("tag", item.getOrDefault("tag", AttributeValue.fromS("")).s());
        data.put("region", item.getOrDefault("region", AttributeValue.fromS("na")).s());
        data.put("profile_complete", item.containsKey("accountLevel") && item.containsKey("cardSmall"));
        if (item.containsKey("accountLevel")) data.put("account_level", Long.parseLong(item.get("accountLevel").n()));
        Map<String, String> card = new HashMap<>();
        for (String field : List.of("id", "small", "large", "wide")) {
            String attribute = "card" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
            if (item.containsKey(attribute)) card.put(field, item.get(attribute).s());
        }
        if (!card.isEmpty()) data.put("card", card);
        return Optional.of(data);
    }

    public Optional<Map<String, Object>> getCachedIdentity(String name, String tag) {
        return getPuuidByNameTag(name, tag).flatMap(this::getCachedIdentity);
    }

    public void storeAccountProfile(Map<?, ?> data, String fallbackName, String fallbackTag, String fallbackRegion) {
        String puuid = java.util.Objects.toString(data.get("puuid"), "");
        if (puuid.isBlank()) return;
        identityWriter.store(data, puuid, fallbackName, fallbackTag, fallbackRegion);
        recordPlayerName(puuid, java.util.Objects.toString(data.get("name"), fallbackName),
                java.util.Objects.toString(data.get("tag"), fallbackTag), Instant.now().getEpochSecond());
    }

    /**
     * True when no other account currently claims this player's cached name.
     * A false result means the player has renamed and someone else took the old
     * name, so the cached name must not be used to address this player.
     */
    public boolean isCurrentNameOwner(String puuid, String name, String tag) {
        try {
            GetItemResponse response = ddb.getItem(GetItemRequest.builder().tableName(tableName)
                    .key(Map.of("PK", AttributeValue.fromS(AccountProfileWriter.lookupKey(name, tag)),
                            "SK", AttributeValue.fromS("PUUID")))
                    .projectionExpression("puuid").build());
            return !response.hasItem() || !response.item().containsKey("puuid")
                    || puuid.equals(response.item().get("puuid").s());
        } catch (DynamoDbException e) {
            LOG.warn("Could not verify name ownership for {}", puuid, e);
            return true;
        }
    }

    /**
     * Claims a background by-PUUID profile re-check when the cached Riot ID is
     * older than {@link #IDENTITY_REVALIDATE_SECONDS}. Returns true at most once per
     * interval, so concurrent page loads do not queue duplicate checks.
     */
    public boolean claimIdentityRevalidation(String puuid) {
        long now = Instant.now().getEpochSecond();
        long cutoff = now - IDENTITY_REVALIDATE_SECONDS;
        try {
            ddb.updateItem(UpdateItemRequest.builder().tableName(tableName)
                    .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid), "SK", AttributeValue.fromS("PROFILE")))
                    .updateExpression("SET identityCheckQueuedAt = :now")
                    .conditionExpression("attribute_exists(PK) "
                            + "AND (attribute_not_exists(identityObservedAt) OR identityObservedAt < :cutoff) "
                            + "AND (attribute_not_exists(identityCheckQueuedAt) OR identityCheckQueuedAt < :cutoff)")
                    .expressionAttributeValues(Map.of(
                            ":now", AttributeValue.fromN(String.valueOf(now)),
                            ":cutoff", AttributeValue.fromN(String.valueOf(cutoff))))
                    .build());
            return true;
        } catch (ConditionalCheckFailedException fresh) {
            return false;
        } catch (DynamoDbException e) {
            LOG.warn("Could not claim identity revalidation for {}", puuid, e);
            return false;
        }
    }

    public static boolean identityIsStale(Map<String, Object> cachedAccount) {
        Object checkedAt = cachedAccount.get("identity_checked_at");
        return !(checkedAt instanceof Number number)
                || Instant.now().getEpochSecond() - number.longValue() > IDENTITY_REVALIDATE_SECONDS;
    }

    public boolean shouldBackfillNameHistory(String puuid) {
        GetItemResponse response = ddb.getItem(GetItemRequest.builder().tableName(tableName)
                .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid), "SK", AttributeValue.fromS(NAME_HISTORY_META_SK))).build());
        if (!response.hasItem()) return true;
        String status = response.item().getOrDefault("status", AttributeValue.fromS("")).s();
        if ("QUEUED".equals(status)) return false;
        if ("RUNNING".equals(status) || "RETRYING".equals(status))
            return !hasActiveNameHistoryWorker(response.item());
        // Historical name discovery is a one-time backfill. New stored-match
        // payloads provide names as matches arrive, so a completed scan must not
        // become automatically eligible again. A caller can still explicitly
        // request a forced refresh through the name-history refresh endpoint.
        return !"COMPLETE".equals(status);
    }

    public Map<String, Object> getNameHistoryScanState(String puuid) {
        GetItemResponse response = ddb.getItem(GetItemRequest.builder().tableName(tableName)
                .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid), "SK", AttributeValue.fromS(NAME_HISTORY_META_SK))).build());
        if (!response.hasItem()) return Map.of("refreshing", false, "complete", false);
        String status = response.item().getOrDefault("status", AttributeValue.fromS("")).s();
        boolean refreshing = "QUEUED".equals(status);
        if ("RUNNING".equals(status) || "RETRYING".equals(status)) {
            refreshing = hasActiveNameHistoryWorker(response.item());
            if (!refreshing) status = "FAILED";
        }
        return Map.of("refreshing", refreshing, "complete", "COMPLETE".equals(status), "scanStatus", status);
    }

    private boolean hasActiveNameHistoryWorker(Map<String, AttributeValue> item) {
        String updatedAt = item.getOrDefault("updatedAt", AttributeValue.fromS("")).s();
        try {
            return !updatedAt.isBlank()
                    && Instant.now().getEpochSecond() - Instant.parse(updatedAt).getEpochSecond()
                    < NAME_HISTORY_WORKER_LEASE_SECONDS;
        } catch (Exception ignored) {
            // A missing or malformed lease cannot belong to a live worker.
            return false;
        }
    }

    public void markNameHistoryQueued(String puuid) {
        ddb.updateItem(UpdateItemRequest.builder().tableName(tableName)
                .key(Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid), "SK", AttributeValue.fromS(NAME_HISTORY_META_SK)))
                .updateExpression("SET #status = :queued, updatedAt = :now")
                .expressionAttributeNames(Map.of("#status", "status"))
                .expressionAttributeValues(Map.of(
                        ":queued", AttributeValue.fromS("QUEUED"),
                        ":now", AttributeValue.fromS(Instant.now().toString())))
                .build());
    }

    public void markNameHistoryBackfilled(String puuid) {
        ddb.putItem(PutItemRequest.builder().tableName(tableName).item(Map.of(
                "PK", AttributeValue.fromS("PLAYER#" + puuid),
                "SK", AttributeValue.fromS(NAME_HISTORY_META_SK),
                "lastBackfill", AttributeValue.fromN(String.valueOf(Instant.now().getEpochSecond())),
                "status", AttributeValue.fromS("COMPLETE"),
                "updatedAt", AttributeValue.fromS(Instant.now().toString())
                )).build());
    }

    public boolean isNameHistoryCheckpointProcessed(String puuid, String matchId) {
        GetItemResponse response = ddb.getItem(GetItemRequest.builder()
                .tableName(tableName)
                .key(Map.of(
                        "PK", AttributeValue.fromS("PLAYER#" + puuid),
                        "SK", AttributeValue.fromS(NAME_HISTORY_CHECKPOINT_PREFIX + matchId)
                ))
                .projectionExpression("SK")
                .build());
        return response.hasItem();
    }

    public void markNameHistoryCheckpointProcessed(String puuid, String matchId) {
        ddb.putItem(PutItemRequest.builder()
                .tableName(tableName)
                .item(Map.of(
                        "PK", AttributeValue.fromS("PLAYER#" + puuid),
                        "SK", AttributeValue.fromS(NAME_HISTORY_CHECKPOINT_PREFIX + matchId),
                        "processedAt", AttributeValue.fromS(Instant.now().toString())
                ))
                .build());
    }

    /**
     * Get puuid by name and tag.
     */
    public Optional<String> getPuuidByNameTag(String name, String tag) {
        String lookupPk = AccountProfileWriter.lookupKey(name, tag);

        try {
            GetItemResponse response = ddb.getItem(GetItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(
                            "PK", AttributeValue.fromS(lookupPk),
                            "SK", AttributeValue.fromS("PUUID")
                    ))
                    .build());

            if (response.hasItem() && response.item().containsKey("puuid")) {
                String puuid = response.item().get("puuid").s();
                // The lookup is only valid while that player's profile still carries
                // this name. Otherwise the player renamed (and the name may now
                // belong to someone else), so resolve it again through Henrik.
                Optional<String> current = getCurrentNameTag(puuid);
                if (current.isPresent() && !current.get().toLowerCase(java.util.Locale.ROOT)
                        .equals((name + "#" + tag).toLowerCase(java.util.Locale.ROOT))) {
                    LOG.info("Dropping stale lookup {}#{} -> {} (now {})", name, tag, puuid, current.get());
                    identityWriter.releaseLookup(lookupPk, puuid);
                    return Optional.empty();
                }
                return Optional.of(puuid);
            }
        } catch (DynamoDbException e) {
            LOG.error("Error looking up puuid for {}#{}", name, tag, e);
        }
        return Optional.empty();
    }
}
