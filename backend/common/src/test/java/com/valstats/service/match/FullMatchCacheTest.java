package com.valstats.service.match;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FullMatchCacheTest {
    @Test void unchangedPayloadIsNotRewrittenButMissingOrChangedPayloadIs() {
        var cache = spy(new FullMatchCache(mock(DynamoDbClient.class)));
        var full = RecentMatchMapperTest.fullMatch();
        doReturn(Optional.of(full)).when(cache).get("m1");
        doNothing().when(cache).put(anyString(), anyMap());
        cache.putIfChanged("m1", full);
        verify(cache, never()).put(anyString(), anyMap());
        var changed = new HashMap<>(full);
        changed.put("extra", "new data");
        cache.putIfChanged("m1", changed);
        verify(cache).put("m1", changed);
        doReturn(Optional.empty()).when(cache).get("m1");
        cache.putIfChanged("m1", full);
        verify(cache).put("m1", full);
    }

    @Test void preservesTheCompletePayloadIncludingLargeChunkedMatches() {
        var db = mock(DynamoDbClient.class);
        Map<String, Map<String, AttributeValue>> rows = new HashMap<>();
        when(db.putItem(any(PutItemRequest.class))).thenAnswer(call -> {
            var row = call.<PutItemRequest>getArgument(0).item();
            rows.put(row.get("SK").s(), row);
            return PutItemResponse.builder().build();
        });
        when(db.getItem(any(GetItemRequest.class))).thenAnswer(call -> GetItemResponse.builder()
                .item(rows.getOrDefault(call.<GetItemRequest>getArgument(0).key().get("SK").s(), Map.of())).build());
        when(db.batchGetItem(any(BatchGetItemRequest.class))).thenAnswer(call -> BatchGetItemResponse.builder()
                .responses(Map.of("valstats", rows.containsKey("PLACEMENTS") ? List.of(rows.get("PLACEMENTS")) : List.of()))
                .build());
        var cache = new FullMatchCache(db);
        var data = RecentMatchMapperTest.fullMatch();
        cache.put("m1", data);
        assertEquals(data, cache.get("m1").orElseThrow());
        assertTrue(rows.get("FULL").containsKey("payload"));
        assertFalse(rows.get("PLACEMENTS").containsKey("expiresAt"));
        assertEquals(1, cache.getPlacements(List.of("m1"), "p1").get("m1").position());
        assertTrue(cache.getPlacements(List.of("m1"), "p1").get("m1").matchMvp());
        assertEquals(2, cache.getPlacements(List.of("m1"), "p2").get("m1").position());
        assertTrue(cache.getPlacements(List.of("m1"), "p2").get("m1").teamMvp());

        byte[] random = new byte[800_000];
        new Random(123).nextBytes(random);
        data.put("largeRoundData", Base64.getEncoder().encodeToString(random));
        cache.put("m1", data);
        assertTrue(Integer.parseInt(rows.get("FULL").get("chunks").n()) > 1);
        assertEquals(data, cache.get("m1").orElseThrow());
        rows.remove("FULL#" + rows.get("FULL").get("version").s() + "#0");
        assertTrue(cache.get("m1").isEmpty(), "Incomplete chunks must be a cache miss");
        // A new service instance still sees placement after the full detail record has gone away.
        rows.remove("FULL");
        assertEquals(2, new FullMatchCache(db).getPlacements(List.of("m1"), "p2").get("m1").position());
    }

    @Test void deathmatchNeverAwardsTeamMvp() {
        var data = RecentMatchMapperTest.fullMatch();
        var metadata = new HashMap<String, Object>(castMap(data.get("metadata")));
        metadata.put("mode", "Deathmatch");
        metadata.put("mode_id", "deathmatch");
        data.put("metadata", metadata);
        var placements = FullMatchCache.placements(data);
        assertTrue(placements.get("p1").matchMvp());
        assertFalse(placements.get("p2").teamMvp());
        assertEquals(2, placements.get("p2").position());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return (Map<String, Object>) value;
    }

    @Test void neverCachesErrorsUnavailableMatchesOrWrongIds() {
        var db = mock(DynamoDbClient.class);
        var cache = new FullMatchCache(db);
        cache.put("m1", Map.of("errors", List.of("unavailable")));
        cache.put("wrong", RecentMatchMapperTest.fullMatch());
        var data = RecentMatchMapperTest.fullMatch();
        data.put("is_available", false);
        cache.put("m1", data);
        verifyNoInteractions(db);
    }
}
