package com.valstats.service.player;

import io.micronaut.context.annotation.Value;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ReturnValue;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Single owner of the "which Riot ID belongs to which PUUID" mapping.
 *
 * <p>Two rows describe a player's identity: {@code PLAYER#puuid / PROFILE} (the
 * player's current name) and {@code LOOKUP#name#tag / PUUID} (who currently owns a
 * name). Riot IDs are not stable: a player can rename, and another account can then
 * claim the old name. Every write therefore carries the time the name was observed
 * ({@code identityObservedAt}) and only a newer observation may replace an older
 * one. When a player's name changes, the lookup for the old name is removed so it
 * can never resolve to the wrong account.
 */
@Singleton
public class AccountProfileWriter {
    private static final Logger LOG = LoggerFactory.getLogger(AccountProfileWriter.class);

    private final DynamoDbClient ddb;

    @Value("${dynamodb.table-name:valstats}")
    private String tableName = "valstats";

    public AccountProfileWriter(DynamoDbClient ddb) {
        this.ddb = ddb;
    }

    public static String lookupKey(String name, String tag) {
        return "LOOKUP#" + (name + "#" + tag).toLowerCase(Locale.ROOT);
    }

    /** Stores an authoritative Henrik account response (fetched just now). */
    public void store(Map<?, ?> data, String puuid, String name, String tag, String region) {
        String resolvedPuuid = Objects.toString(data.get("puuid"), puuid);
        if (resolvedPuuid == null || resolvedPuuid.isBlank()) return;
        String resolvedName = Objects.toString(data.get("name"), name);
        String resolvedTag = Objects.toString(data.get("tag"), tag);
        String resolvedRegion = Objects.toString(data.get("region"), region);
        moveIdentity(resolvedPuuid, resolvedName, resolvedTag, resolvedRegion,
                Instant.now().getEpochSecond(), true);

        Map<String, AttributeValue> values = new HashMap<>();
        StringBuilder update = new StringBuilder("SET updatedAt = :now");
        values.put(":now", AttributeValue.fromS(Instant.now().toString()));
        if (data.get("account_level") instanceof Number level) {
            update.append(", accountLevel = :level");
            values.put(":level", AttributeValue.fromN(String.valueOf(level.longValue())));
        }
        if (data.get("card") instanceof Map<?, ?> card) {
            for (String field : List.of("id", "small", "large", "wide")) {
                String value = Objects.toString(card.get(field), "");
                if (value.isBlank()) continue;
                String token = ":card" + field;
                update.append(", card").append(Character.toUpperCase(field.charAt(0)))
                        .append(field.substring(1)).append(" = ").append(token);
                values.put(token, AttributeValue.fromS(value));
            }
        }
        ddb.updateItem(UpdateItemRequest.builder()
                .tableName(tableName)
                .key(profileKey(resolvedPuuid))
                .updateExpression(update.toString())
                .expressionAttributeValues(values)
                .build());
    }

    /**
     * Records that {@code puuid} was known as {@code name#tag} at {@code observedAt}.
     *
     * @param authoritative true when the name comes from Henrik's account endpoint
     *                      right now; false when it was seen in a (possibly old)
     *                      match, which may only fill in or advance a profile.
     * @return whether the profile's current name was updated.
     */
    public boolean moveIdentity(String puuid, String name, String tag, String region,
                                long observedAt, boolean authoritative) {
        if (isBlank(puuid) || isBlank(name) || isBlank(tag)
                || "null".equalsIgnoreCase(name) || "null".equalsIgnoreCase(tag)) return false;
        String safeRegion = isBlank(region) ? "na" : region;
        String now = Instant.now().toString();

        Map<String, AttributeValue> values = new HashMap<>();
        values.put(":puuid", AttributeValue.fromS(puuid));
        values.put(":name", AttributeValue.fromS(name));
        values.put(":tag", AttributeValue.fromS(tag));
        values.put(":region", AttributeValue.fromS(safeRegion));
        values.put(":now", AttributeValue.fromS(now));
        values.put(":seen", AttributeValue.fromN(String.valueOf(observedAt)));
        UpdateItemRequest.Builder profile = UpdateItemRequest.builder()
                .tableName(tableName)
                .key(profileKey(puuid))
                .updateExpression("SET puuid = :puuid, #n = :name, #t = :tag, #r = :region, "
                        + "updatedAt = :now, identityObservedAt = :seen")
                .expressionAttributeNames(Map.of("#n", "name", "#t", "tag", "#r", "region"))
                .returnValues(ReturnValue.UPDATED_OLD);
        if (!authoritative) {
            // Profiles written before identityObservedAt existed are treated as
            // newer than any match observation; only an account fetch replaces them.
            profile.conditionExpression("attribute_not_exists(PK) OR identityObservedAt < :seen");
        }

        UpdateItemResponse response;
        try {
            response = ddb.updateItem(profile.expressionAttributeValues(values).build());
        } catch (ConditionalCheckFailedException stale) {
            return false;
        } catch (DynamoDbException e) {
            LOG.error("Failed to store player identity {}#{}", name, tag, e);
            return false;
        }

        Map<String, AttributeValue> previous = response != null && response.hasAttributes()
                ? response.attributes() : Map.of();
        String previousName = previous.containsKey("name") ? previous.get("name").s() : null;
        String previousTag = previous.containsKey("tag") ? previous.get("tag").s() : null;
        if (!isBlank(previousName) && !isBlank(previousTag)
                && !lookupKey(previousName, previousTag).equals(lookupKey(name, tag))) {
            LOG.info("Player {} renamed from {}#{} to {}#{}", puuid, previousName, previousTag, name, tag);
            releaseLookup(lookupKey(previousName, previousTag), puuid);
        }
        claimLookup(puuid, name, tag, safeRegion, observedAt, now);
        return true;
    }

    /** Deletes a name lookup, but only while it still points at {@code puuid}. */
    public void releaseLookup(String lookupPk, String puuid) {
        try {
            ddb.deleteItem(DeleteItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of("PK", AttributeValue.fromS(lookupPk), "SK", AttributeValue.fromS("PUUID")))
                    .conditionExpression("puuid = :puuid")
                    .expressionAttributeValues(Map.of(":puuid", AttributeValue.fromS(puuid)))
                    .build());
        } catch (ConditionalCheckFailedException alreadyReassigned) {
            // Another account owns this name now; leave its lookup alone.
        } catch (DynamoDbException e) {
            LOG.warn("Failed to release stale lookup {} for {}", lookupPk, puuid, e);
        }
    }

    private void claimLookup(String puuid, String name, String tag, String region, long observedAt, String now) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("PK", AttributeValue.fromS(lookupKey(name, tag)));
        item.put("SK", AttributeValue.fromS("PUUID"));
        item.put("puuid", AttributeValue.fromS(puuid));
        item.put("region", AttributeValue.fromS(region));
        item.put("observedAt", AttributeValue.fromN(String.valueOf(observedAt)));
        item.put("updatedAt", AttributeValue.fromS(now));
        try {
            // A newer observation of a different owner must win over an older one,
            // e.g. an old match must not hand a name back to its previous owner.
            ddb.putItem(PutItemRequest.builder()
                    .tableName(tableName)
                    .item(item)
                    .conditionExpression("attribute_not_exists(PK) OR puuid = :puuid "
                            + "OR attribute_not_exists(observedAt) OR observedAt <= :seen")
                    .expressionAttributeValues(Map.of(
                            ":puuid", AttributeValue.fromS(puuid),
                            ":seen", AttributeValue.fromN(String.valueOf(observedAt))))
                    .build());
        } catch (ConditionalCheckFailedException newerOwner) {
            LOG.info("Lookup {}#{} kept for a more recently observed owner", name, tag);
        } catch (DynamoDbException e) {
            LOG.error("Failed to store lookup for {}#{}", name, tag, e);
        }
    }

    private static Map<String, AttributeValue> profileKey(String puuid) {
        return Map.of("PK", AttributeValue.fromS("PLAYER#" + puuid), "SK", AttributeValue.fromS("PROFILE"));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
