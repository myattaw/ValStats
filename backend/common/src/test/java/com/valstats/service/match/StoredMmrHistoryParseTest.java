package com.valstats.service.match;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoredMmrHistoryParseTest {

    @Test
    void parsesHenrikStoredMmrHistoryEntries() {
        Map<String, Object> response = Map.of("status", 200, "data", List.of(
                Map.of("match_id", "m1", "date", "2026-05-22T05:24:38.000Z", "elo", 2110, "last_mmr_change", -15,
                        "ranking_in_tier", 10, "tier", Map.of("id", 24, "name", "Immortal 1"),
                        "season", Map.of("id", "s-uuid", "short", "e11a3"), "map", Map.of("id", "x", "name", "Pearl")),
                Map.of("match_id", "", "date", "2026-05-22T05:24:38Z"),
                Map.of("match_id", "m2", "date", "not a date")));

        var entries = MatchDataService.parseStoredMMRHistory(response);

        assertEquals(1, entries.size());
        var entry = entries.get(0);
        assertEquals("m1", entry.matchId());
        assertEquals(-15, entry.rrChange());
        assertEquals(2110, entry.elo());
        assertEquals(24, entry.tier());
        assertEquals("Immortal 1", entry.rank());
        assertEquals(1779427478L, entry.timestamp());
        assertEquals("s-uuid", entry.seasonId());
        assertEquals("e11a3", entry.seasonShort());
        assertEquals("Pearl", entry.mapName());
    }

    @Test
    void toleratesMissingOrMalformedResponses() {
        assertTrue(MatchDataService.parseStoredMMRHistory(null).isEmpty());
        assertTrue(MatchDataService.parseStoredMMRHistory(Map.of("errors", List.of())).isEmpty());
    }
}
