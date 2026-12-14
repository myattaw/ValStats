package com.valstats.service.player;

import com.valstats.service.DynamoDbService;
import com.valstats.service.match.FullMatchCache;
import com.valstats.service.match.FullMatchCache.RosterPlayer;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class PlayerInsightsServiceTest {

    private final DynamoDbService db = mock(DynamoDbService.class);
    private final FullMatchCache cache = mock(FullMatchCache.class);
    private final PlayerInsightsService service = new PlayerInsightsService(db, cache);

    private static Map<String, AttributeValue> row(String id, long start, String mode, String map, String agent,
                                                   String team, int red, int blue, int kills, int deaths) {
        Map<String, AttributeValue> row = new HashMap<>();
        row.put("matchId", AttributeValue.fromS(id));
        row.put("gameStart", AttributeValue.fromN(Long.toString(start)));
        row.put("seasonId", AttributeValue.fromS("act-1"));
        row.put("mode", AttributeValue.fromS(mode));
        row.put("map", AttributeValue.fromS(map));
        row.put("mapId", AttributeValue.fromS(map.toLowerCase() + "-id"));
        row.put("agentName", AttributeValue.fromS(agent));
        row.put("agentId", AttributeValue.fromS(agent.toLowerCase() + "-id"));
        row.put("team", AttributeValue.fromS(team));
        row.put("redRoundsWon", AttributeValue.fromN(Integer.toString(red)));
        row.put("blueRoundsWon", AttributeValue.fromN(Integer.toString(blue)));
        row.put("kills", AttributeValue.fromN(Integer.toString(kills)));
        row.put("deaths", AttributeValue.fromN(Integer.toString(deaths)));
        row.put("score", AttributeValue.fromN("4000"));
        row.put("rounds_played", AttributeValue.fromN(Integer.toString(red + blue)));
        row.put("damage_made", AttributeValue.fromN("3000"));
        row.put("headshots", AttributeValue.fromN("5"));
        row.put("bodyshots", AttributeValue.fromN("15"));
        row.put("legshots", AttributeValue.fromN("0"));
        return row;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> data(Map<String, Object> response) {
        return (Map<String, Object>) response.get("data");
    }

    @Test
    void mapsAndAgentsFollowTheModeFilterAndCountResultsFromThePlayersSide() {
        when(db.getStoredMatchesForPlayer(anyString(), anyInt(), anyInt())).thenReturn(List.of(
                row("m1", 300, "competitive", "Ascent", "Jett", "Red", 13, 7, 20, 10),   // win
                row("m2", 200, "competitive", "Ascent", "Sova", "Blue", 13, 11, 10, 20), // loss
                row("m3", 100, "deathmatch", "Bind", "Jett", "", 0, 0, 40, 20)));
        when(cache.getRosters(anyList())).thenReturn(Map.of());

        Map<String, Object> data = data(service.getInsights("me", "all", "competitive"));

        assertEquals(2, data.get("matches"));
        List<Map<String, Object>> maps = (List<Map<String, Object>>) data.get("maps");
        assertEquals(1, maps.size());
        assertEquals("Ascent", maps.get(0).get("name"));
        assertEquals(2L, maps.get(0).get("games"));
        assertEquals(50.0, maps.get(0).get("winRate"));
        assertEquals(1.0, maps.get(0).get("kd"));
        assertEquals(2, ((List<?>) data.get("agents")).size());
    }

    @Test
    void teammatesAndOpponentsComeFromStoredRosters() {
        when(db.getStoredMatchesForPlayer(anyString(), anyInt(), anyInt())).thenReturn(List.of(
                row("m1", 300, "competitive", "Ascent", "Jett", "Red", 13, 7, 20, 10),
                row("m2", 200, "competitive", "Bind", "Jett", "Red", 13, 9, 20, 10),
                row("m3", 100, "competitive", "Lotus", "Jett", "Blue", 13, 5, 20, 10)));
        Map<String, Map<String, RosterPlayer>> rosters = Map.of(
                "m1", Map.of("me", new RosterPlayer("Me", "1", "Red"),
                        "duo", new RosterPlayer("DuoNew", "NA1", "Red"),
                        "rival", new RosterPlayer("Rival", "EU", "Blue")),
                "m2", Map.of("me", new RosterPlayer("Me", "1", "Red"),
                        "duo", new RosterPlayer("DuoOld", "NA1", "Red"),
                        "rival", new RosterPlayer("Rival", "EU", "Blue")),
                "m3", Map.of("me", new RosterPlayer("Me", "1", "Blue"),
                        "duo", new RosterPlayer("DuoOld", "NA1", "Red")));
        when(cache.getRosters(anyList())).thenReturn(rosters);
        // The rival has since renamed; their stored profile knows the new Riot ID.
        when(db.getProfileNames(org.mockito.ArgumentMatchers.anyCollection()))
                .thenReturn(Map.of("rival", Map.of("name", "RivalRenamed", "tag", "EU2")));

        Map<String, Object> data = data(service.getInsights("me", "all", "competitive"));

        List<Map<String, Object>> teammates = (List<Map<String, Object>>) data.get("teammates");
        assertEquals(1, teammates.size());
        assertEquals("duo", teammates.get(0).get("puuid"));
        assertEquals("DuoNew", teammates.get(0).get("name"), "latest name wins");
        assertEquals(2L, teammates.get(0).get("games"));
        assertEquals(100.0, teammates.get(0).get("winRate"));

        List<Map<String, Object>> opponents = (List<Map<String, Object>>) data.get("opponents");
        assertEquals(List.of("rival"), opponents.stream().map(o -> o.get("puuid")).toList(),
                "the duo met once as an opponent, below the two-game minimum");
        assertEquals("RivalRenamed", opponents.get(0).get("name"));
        assertEquals("EU2", opponents.get(0).get("tag"));
        assertEquals(3L, ((Map<?, ?>) data.get("social")).get("matchesAnalyzed"));
        verify(cache, never()).get(anyString());
    }

    @Test
    void missingRostersAreBackfilledFromCachedScoreboardsWithinABudget() {
        List<Map<String, AttributeValue>> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) rows.add(row("m" + i, 1000 - i, "competitive", "Ascent", "Jett", "Red", 13, 7, 1, 1));
        when(db.getStoredMatchesForPlayer(anyString(), anyInt(), anyInt())).thenReturn(rows);
        when(cache.getRosters(anyList())).thenReturn(Map.of());
        when(cache.get(anyString())).thenReturn(Optional.empty());

        service.getInsights("me", "all", "competitive");

        verify(cache, times(PlayerInsightsService.ROSTER_UPGRADES_PER_REQUEST)).get(anyString());
    }

    private static int anyInt() {
        return org.mockito.ArgumentMatchers.anyInt();
    }
}
