package com.valstats.service.match;

import java.util.*;

/** Retains the fields used by the UI, without duplicated team rosters and round kill data. */
final class MatchDetailProjection {
    static Map<String, Object> forDisplay(Map<String, Object> data) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("metadata", data.getOrDefault("metadata", Map.of()));
        var players = map(data.get("players"));
        result.put("players", Map.of("all_players", list(players.get("all_players")).stream()
                .map(player -> pick(map(player), "puuid", "name", "tag", "character", "stats", "damage_made", "damage_received",
                        "assets", "team", "currenttier", "currenttier_patched", "level", "account_level",
                        "economy", "party_id")).toList()));
        var kills = list(data.get("kills"));
        result.put("kills", kills.stream().map(MatchDetailProjection::kill).toList());
        result.put("rounds", list(data.get("rounds")).stream().map(value -> {
            var raw = map(value);
            var round = pick(raw, "winning_team", "end_type");
            round.put("plant_events", pick(map(raw.get("plant_events")), "planted_by"));
            round.put("defuse_events", pick(map(raw.get("defuse_events")), "defused_by"));
            if (kills.isEmpty()) {
                round.put("player_stats", list(raw.get("player_stats")).stream().map(stat -> {
                    var fields = map(stat);
                    var player = pick(fields, "player_puuid");
                    player.put("kill_events", list(fields.get("kill_events")).stream().map(MatchDetailProjection::kill).toList());
                    return player;
                }).toList());
            }
            return round;
        }).toList());
        return result;
    }

    private static Map<String, Object> kill(Object value) {
        return pick(map(value), "round", "killer_puuid", "killer_display_name", "victim_puuid", "victim_display_name",
                "damage_weapon_name", "damage_weapon_assets", "finishing_damage", "is_headshot", "kill_time_in_round",
                "player_locations_on_kill", "player_locations", "victim_death_location");
    }

    private static Map<?, ?> map(Object value) { return value instanceof Map<?, ?> fields ? fields : Map.of(); }
    private static List<?> list(Object value) { return value instanceof List<?> items ? items : List.of(); }
    private static Map<String, Object> pick(Map<?, ?> source, String... names) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String name : names) if (source.get(name) != null) result.put(name, source.get(name));
        return result;
    }
}
