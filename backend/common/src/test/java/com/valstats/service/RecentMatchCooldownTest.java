package com.valstats.service;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecentMatchCooldownTest {
    @Test void selectedModeHasItsOwnPersistentCooldown() {
        var db = mock(DynamoDbClient.class);
        when(db.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().build());
        var service = new DynamoDbService(db);
        service.getPlayerLastRecentMatchUpdate("na", "Player", "Tag", "competitive");
        service.updatePlayerLastRecentMatchUpdate("na", "Player", "Tag", "competitive");
        verify(db).getItem(argThat((GetItemRequest request) ->
                "RECENT_MATCHES#competitive".equals(request.key().get("SK").s())));
        verify(db).updateItem(argThat((UpdateItemRequest request) ->
                "RECENT_MATCHES#competitive".equals(request.key().get("SK").s())));
    }
    @Test void previousTenMatchCooldownDoesNotPreventTheTwentyMatchUpgrade() {
        var db = mock(DynamoDbClient.class);
        when(db.getItem(any(GetItemRequest.class))).thenReturn(
                GetItemResponse.builder().item(Map.of("updatedAt", AttributeValue.fromN("123"))).build(),
                GetItemResponse.builder().item(Map.of("updatedAt", AttributeValue.fromN("123"),
                        "recentFetchVersion", AttributeValue.fromN("2"))).build());
        var service = new DynamoDbService(db);
        assertTrue(service.getPlayerLastRecentMatchUpdate("na", "Player", "Tag").isEmpty());
        assertEquals(123L, service.getPlayerLastRecentMatchUpdate("na", "Player", "Tag").orElseThrow());
        service.updatePlayerLastRecentMatchUpdate("na", "Player", "Tag");
        verify(db).updateItem(argThat((UpdateItemRequest request) ->
                "2".equals(request.expressionAttributeValues().get(":version").n())));
    }
}
