package com.valstats.service.match;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class MatchDetailProjectionTest {
    @Test void removesDuplicatePayloadWhileRetainingScoreboardAndRoundEvents() throws Exception {
        var full = RecentMatchMapperTest.fullMatch();
        @SuppressWarnings("unchecked") var players = (Map<String, Object>) full.get("players");
        players.put("red", "x".repeat(2_100_000));
        var kill = Map.of("round", 0, "killer_puuid", "p1", "victim_puuid", "p2", "kill_time_in_round", 1000);
        full.put("kills", List.of(kill));
        full.put("rounds", List.of(Map.of("winning_team", "Red", "player_stats", List.of(Map.of(
                "kill_events", List.of(kill), "damage_events", "x".repeat(1_000_000))))));
        var projected = MatchDetailProjection.forDisplay(full);
        assertTrue(new ObjectMapper().writeValueAsBytes(projected).length < 10_000);
        assertEquals(players.get("all_players"), ((Map<?, ?>) projected.get("players")).get("all_players"));
        assertEquals(List.of(kill), projected.get("kills"));
        assertEquals("Red", ((Map<?, ?>) ((List<?>) projected.get("rounds")).get(0)).get("winning_team"));
    }

    @Test void preservesNestedKillEventsWhenGlobalKillsAreAbsent() {
        var full = RecentMatchMapperTest.fullMatch();
        var kill = Map.of("killer_puuid", "p1", "victim_puuid", "p2");
        full.put("rounds", List.of(Map.of("player_stats", List.of(Map.of("player_puuid", "p1", "kill_events", List.of(kill))))));
        var round = (Map<?, ?>) ((List<?>) MatchDetailProjection.forDisplay(full).get("rounds")).get(0);
        var stat = (Map<?, ?>) ((List<?>) round.get("player_stats")).get(0);
        assertEquals(List.of(kill), stat.get("kill_events"));
    }
}
