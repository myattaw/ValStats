package com.valstats.service.player;

import com.valstats.service.DynamoDbService;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RankHistoryServiceTest {

    private static Map<String, AttributeValue> mmr(String matchId, long ts, int elo, int rr, int tier, String rank, String seasonId) {
        Map<String, AttributeValue> row = new HashMap<>();
        row.put("matchId", AttributeValue.fromS(matchId));
        row.put("timestamp", AttributeValue.fromN(String.valueOf(ts)));
        row.put("mmr", AttributeValue.fromN(String.valueOf(elo)));
        row.put("rr", AttributeValue.fromN(String.valueOf(rr)));
        row.put("currenttier", AttributeValue.fromN(String.valueOf(tier)));
        row.put("ranking_in_tier", AttributeValue.fromN(String.valueOf(elo % 100)));
        row.put("rank", AttributeValue.fromS(rank));
        if (seasonId != null) row.put("seasonId", AttributeValue.fromS(seasonId));
        return row;
    }

    private static Map<String, AttributeValue> match(String matchId, String seasonId, String team, int red, int blue) {
        return Map.of(
                "matchId", AttributeValue.fromS(matchId),
                "seasonId", AttributeValue.fromS(seasonId),
                "seasonShort", AttributeValue.fromS("e11a3"),
                "map", AttributeValue.fromS("Pearl"),
                "agentName", AttributeValue.fromS("Fade"),
                "team", AttributeValue.fromS(team),
                "redRoundsWon", AttributeValue.fromN(String.valueOf(red)),
                "blueRoundsWon", AttributeValue.fromN(String.valueOf(blue)));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> points(Map<String, Object> response) {
        return (List<Map<String, Object>>) ((Map<String, Object>) response.get("data")).get("points");
    }

    @Test
    void ordersPointsOldestFirstAndAddsMatchContext() {
        DynamoDbService db = mock(DynamoDbService.class);
        when(db.getMMRHistory("p")).thenReturn(List.of(
                mmr("m2", 200, 2110, -15, 24, "Unknown", null),
                mmr("m1", 100, 2125, 25, 24, "Immortal 1", "11111111-1111-1111-1111-111111111111")));
        when(db.getStoredMatchesForPlayer(eq("p"), anyInt(), anyInt())).thenReturn(List.of(
                match("m2", "11111111-1111-1111-1111-111111111111", "Red", 11, 13)));

        var result = points(new RankHistoryService(db).getRankHistory("p", "all"));

        assertEquals(List.of("m1", "m2"), result.stream().map(p -> p.get("matchId")).toList());
        assertEquals("Immortal 1", result.get(1).get("tierName"), "unknown names fall back to the tier table");
        assertEquals("loss", result.get(1).get("result"));
        assertEquals("11-13", result.get(1).get("score"));
        assertEquals("11111111-1111-1111-1111-111111111111", result.get(1).get("seasonId"), "act comes from the match row when the MMR row lacks it");
    }

    @Test
    void placeholderSeasonIdsFallBackToTheMatchRow() {
        DynamoDbService db = mock(DynamoDbService.class);
        when(db.getMMRHistory("p")).thenReturn(List.of(mmr("m1", 100, 2125, 25, 24, "Immortal 1", "0")));
        when(db.getStoredMatchesForPlayer(eq("p"), anyInt(), anyInt())).thenReturn(List.of(
                match("m1", "11111111-1111-1111-1111-111111111111", "Blue", 11, 13)));

        var result = points(new RankHistoryService(db).getRankHistory("p", "11111111-1111-1111-1111-111111111111"));

        assertEquals(1, result.size());
        assertEquals("e11a3", result.get(0).get("seasonShort"));
    }

    @Test
    void dedupesMatchesFiltersActAndDropsUnrankedGames() {
        DynamoDbService db = mock(DynamoDbService.class);
        when(db.getMMRHistory("p")).thenReturn(List.of(
                mmr("m1", 100, 2125, 25, 24, "Immortal 1", null),
                mmr("m1", 101, 2125, 25, 24, "Immortal 1", "11111111-1111-1111-1111-111111111111"),
                mmr("m2", 300, 0, 0, 0, "Unrated", "11111111-1111-1111-1111-111111111111"),
                mmr("m3", 400, 1900, 18, 22, "Ascendant 2", "00000000-0000-0000-0000-000000000000")));
        when(db.getStoredMatchesForPlayer(eq("p"), anyInt(), anyInt())).thenReturn(List.of());

        var result = points(new RankHistoryService(db).getRankHistory("p", "11111111-1111-1111-1111-111111111111"));

        assertEquals(1, result.size());
        assertEquals("m1", result.get(0).get("matchId"));
        assertEquals("11111111-1111-1111-1111-111111111111", result.get(0).get("seasonId"));
    }
}
