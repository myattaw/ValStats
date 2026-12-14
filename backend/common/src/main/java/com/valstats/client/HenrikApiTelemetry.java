package com.valstats.client;

import io.micronaut.context.annotation.Value;
import jakarta.inject.Singleton;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/** Best-effort, cross-Lambda Henrik health telemetry stored in the application table. */
@Singleton
public class HenrikApiTelemetry {
    private static final Map<String, AttributeValue> KEY = Map.of(
            "PK", AttributeValue.fromS("ADMIN#METRICS"), "SK", AttributeValue.fromS("HENRIK"));
    private final DynamoDbClient dynamo;
    private final String tableName;

    public HenrikApiTelemetry(DynamoDbClient dynamo, @Value("${dynamodb.table-name:valstats}") String tableName) {
        this.dynamo = dynamo;
        this.tableName = tableName;
    }

    public void success(String operation) { record("HEALTHY", operation, 0, "successfulRequests"); }
    public void failure(String operation) { record("ERROR", operation, 0, "failedRequests"); }
    public void rateLimited(String operation, long retrySeconds) {
        record("THROTTLED", operation, Instant.now().getEpochSecond() + retrySeconds, "rateLimitedRequests");
    }

    private void record(String status, String operation, long throttledUntil, String counter) {
        try {
            String now = Instant.now().toString();
            Map<String, AttributeValue> values = new HashMap<>();
            values.put(":status", AttributeValue.fromS(status));
            values.put(":operation", AttributeValue.fromS(operation == null ? "unknown" : operation));
            values.put(":now", AttributeValue.fromS(now));
            values.put(":until", AttributeValue.fromN(Long.toString(throttledUntil)));
            values.put(":one", AttributeValue.fromN("1"));
            dynamo.updateItem(UpdateItemRequest.builder().tableName(tableName).key(KEY)
                    .updateExpression("SET #status = :status, lastOperation = :operation, lastEventAt = :now, "
                            + "throttledUntil = :until ADD totalRequests :one, " + counter + " :one")
                    .expressionAttributeNames(Map.of("#status", "status"))
                    .expressionAttributeValues(values).build());
        } catch (RuntimeException ignored) {
            // Observability must never make a Henrik request fail.
        }
    }
}
