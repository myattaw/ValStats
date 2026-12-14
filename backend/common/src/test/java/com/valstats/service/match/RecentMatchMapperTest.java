package com.valstats.service.match;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class RecentMatchMapperTest {
    static Map<String, Object> fullMatch() {
        try {
            return new ObjectMapper().readValue("""
                {"is_available":true,"metadata":{"matchid":"m1","game_start":1767323045,
                 "season_id":"season1","map":"Ascent","mode":"Competitive","mode_id":"competitive",
                 "cluster":"US Central","region":"na"},
                 "players":{"all_players":[
                   {"puuid":"p1","name":"Player","tag":"Tag","team":"Red","character":"Jett",
                    "currenttier":20,"damage_made":3200,"damage_received":2500,
                    "assets":{"agent":{"small":"https://media.valorant-api.com/agents/add6443a-41bd-e414-f6ad-e58d267f4e95/displayicon.png"}},
                    "stats":{"kills":22,"deaths":12,"assists":7,"score":5100,"headshots":25,"bodyshots":40,"legshots":3}},
                   {"puuid":"p2","name":"Other","tag":"Tag","team":"Blue","stats":{"score":3000}}]},
                 "teams":{"red":{"rounds_won":13},"blue":{"rounds_won":7}},
                 "rounds":[{"winning_team":"Red","player_stats":[]}],"kills":[]}
                """, new TypeReference<>() {});
        } catch (Exception e) { throw new AssertionError(e); }
    }

    @Test void mapsFullDataToTheExistingSummarySchema() {
        var result = RecentMatchMapper.summary(fullMatch(), "p1").orElseThrow();
        assertEquals("m1", result.meta().id());
        assertEquals("2026-01-02T03:04:05Z", result.meta().startedAt());
        assertEquals("season1", result.meta().season().id());
        assertEquals("7eaecc1b-4337-bbf6-6ab9-04b8f06b3319", result.meta().map().id());
        assertEquals("add6443a-41bd-e414-f6ad-e58d267f4e95", result.stats().character().id());
        assertEquals(3200, result.stats().damage().made());
        assertEquals(5100, result.stats().score());
        assertEquals(20, result.teams().red() + result.teams().blue());
        assertEquals(2, result.players().size());
    }

    @Test void skipsUnavailableMatchesAndMissingViewer() {
        assertTrue(RecentMatchMapper.summary(fullMatch(), "stranger").isEmpty());
        var data = fullMatch();
        data.put("is_available", false);
        assertTrue(RecentMatchMapper.summary(data, "p1").isEmpty());
    }
}
