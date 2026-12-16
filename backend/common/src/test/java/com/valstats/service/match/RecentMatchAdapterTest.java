package com.valstats.service.match;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class RecentMatchAdapterTest {
    @Test void convertsV4ScoreboardsDamageRanksAndRoundLocationsWithoutLosingTheOriginal() throws Exception {
        var json = new ObjectMapper();
        Map<String, Object> raw = json.readValue("""
            {"metadata":{"match_id":"m1","started_at":"2026-09-27T04:40:47.939Z","is_completed":true,
              "map":{"id":"7eaecc1b-4337-bbf6-6ab9-04b8f06b3319","name":"Ascent"},
              "season":{"id":"season1","short":"e11a5"},"queue":{"id":"competitive","name":"Competitive"},
              "region":"na","cluster":"US Central"},
             "players":[{"puuid":"p1","name":"Player","tag":"Tag","team_id":"Red","account_level":200,
              "agent":{"id":"add6443a-41bd-e414-f6ad-e58d267f4e95","name":"Jett"},
              "tier":{"id":19,"name":"Diamond 2"},"party_id":"party1","customization":{"card":"card1"},
              "stats":{"kills":19,"deaths":20,"assists":4,"score":5516,"headshots":19,"bodyshots":26,"legshots":5,
              "damage":{"dealt":3469,"received":3591}},"economy":{"spent":{"overall":57300}}}],
             "teams":[{"team_id":"Red","rounds":{"won":13,"lost":9},"won":true},
                      {"team_id":"Blue","rounds":{"won":9,"lost":13},"won":false}],
             "rounds":[{"id":0,"winning_team":"Red","result":"Defuse"},
                       {"id":1,"winning_team":"Blue","result":"Eliminated",
                        "plant":{"player":{"puuid":"p1","name":"Player","tag":"Tag"}}}],
             "kills":[{"round":1,"time_in_round_in_ms":1000,
               "killer":{"puuid":"p1","name":"Player","tag":"Tag","team":"Red"},
               "victim":{"puuid":"p2","name":"Other","tag":"Tag","team":"Blue"},
               "weapon":{"id":"weapon1","name":"Classic","type":"Weapon"},"location":{"x":10,"y":20},
               "player_locations":[{"player":{"puuid":"p1","team":"Red"},"location":{"x":30,"y":40},"view_radians":1.5}]}]}
            """, new TypeReference<>() {});
        var adapted = RecentMatchAdapter.adapt(raw);
        assertEquals(raw, adapted.get("source_v4"));
        assertTrue(FullMatchCache.isComplete("m1", adapted));
        var summary = RecentMatchMapper.summary(adapted, "p1").orElseThrow();
        assertEquals(3469, summary.stats().damage().made());
        assertEquals(19, summary.stats().tier());
        assertEquals("e11a5", summary.meta().season().shortName());
        assertEquals(22, summary.teams().red() + summary.teams().blue());
        assertEquals("2026-09-27T04:40:47Z", summary.meta().startedAt());
        var view = json.valueToTree(MatchDetailProjection.forDisplay(adapted));
        assertEquals(200, view.path("players").path("all_players").get(0).path("level").asInt());
        assertEquals("party1", view.path("players").path("all_players").get(0).path("party_id").asText());
        assertEquals(2, view.path("kills").get(0).path("round").asInt(), "Round zero can have no kills");
        assertEquals("p1", view.path("kills").get(0).path("player_locations_on_kill").get(0).path("player_puuid").asText());
        assertEquals("Player#Tag", view.path("rounds").get(1).path("plant_events").path("planted_by").path("display_name").asText());
        assertFalse(view.has("source_v4"));
    }

    @Test void abilityKillsWithNullWeaponFieldsLeaveTheWeaponOut() throws Exception {
        Map<String, Object> raw = new ObjectMapper().readValue("""
            {"metadata":{"match_id":"m2","started_at":"2026-09-27T04:40:47.939Z"},
             "kills":[
               {"round":0,"killer":{"puuid":"p1"},"victim":{"puuid":"p2"},"weapon":{"id":null,"name":null,"type":"Ability"}},
               {"round":0,"killer":{"puuid":"p1"},"victim":{"puuid":"p3"},"weapon":{"id":null,"name":null,"type":"Weapon"}},
               {"round":0,"killer":{"puuid":"p1"},"victim":{"puuid":"p4"},"weapon":{"id":"vandal","name":"Vandal","type":"Weapon"}}]}
            """, new TypeReference<>() {});
        var kills = (java.util.List<?>) RecentMatchAdapter.adapt(raw).get("kills");
        var ability = (Map<?, ?>) kills.get(0);
        var noId = (Map<?, ?>) kills.get(1);
        var vandal = (Map<?, ?>) kills.get(2);
        assertFalse(ability.containsKey("damage_weapon_name"));
        assertFalse(ability.containsKey("damage_weapon_assets"));
        assertFalse(noId.containsKey("damage_weapon_assets"), "No icon URL is built around a missing id");
        assertEquals("Vandal", vandal.get("damage_weapon_name"));
        assertEquals("https://media.valorant-api.com/weapons/vandal/killstreamicon.png",
                ((Map<?, ?>) vandal.get("damage_weapon_assets")).get("killfeed_icon"));
    }

    @Test void cachedNullTextWeaponsAreDroppedWhenServed() {
        var full = RecentMatchMapperTest.fullMatch();
        full.put("kills", java.util.List.of(
                Map.of("killer_puuid", "p1", "victim_puuid", "p2", "damage_weapon_name", "null",
                        "damage_weapon_assets", Map.of("killfeed_icon", "https://media.valorant-api.com/weapons/null/killstreamicon.png")),
                Map.of("killer_puuid", "p1", "victim_puuid", "p3", "damage_weapon_name", "Vandal",
                        "damage_weapon_assets", Map.of("killfeed_icon", "https://media.valorant-api.com/weapons/vandal/killstreamicon.png"))));
        var kills = (java.util.List<?>) MatchDetailProjection.forDisplay(full).get("kills");
        var stale = (Map<?, ?>) kills.get(0);
        assertFalse(stale.containsKey("damage_weapon_name"));
        assertFalse(stale.containsKey("damage_weapon_assets"));
        assertEquals("Vandal", ((Map<?, ?>) kills.get(1)).get("damage_weapon_name"));
    }

    @Test void existingV2AndV3DetailPayloadsRemainCompatible() {
        var existing = RecentMatchMapperTest.fullMatch();
        assertSame(existing, RecentMatchAdapter.adapt(existing));
    }
}
