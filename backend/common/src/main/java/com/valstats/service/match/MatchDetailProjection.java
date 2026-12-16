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
        result.put("damage_matrix", damageMatrix(data));
        return result;
    }

    /** The full match with a compact damage summary added; the source map is not changed. */
    static Map<String, Object> withDamageMatrix(Map<String, Object> data) {
        Map<String, Object> result = new LinkedHashMap<>(data);
        result.put("damage_matrix", damageMatrix(data));
        return result;
    }

    /**
     * Total damage each player dealt to each other player over the match, as
     * {from, to, damage} rows. The per-round damage events this is built from
     * are far too large to send to the page.
     */
    static List<Map<String, Object>> damageMatrix(Map<String, Object> data) {
        Map<String, Map<String, Integer>> totals = new LinkedHashMap<>();
        addRoundDamage(totals, list(data.get("rounds")));
        // Matches adapted from v4 keep their damage events only in the original payload.
        if (totals.isEmpty()) addRoundDamage(totals, list(map(data.get("source_v4")).get("rounds")));
        List<Map<String, Object>> rows = new ArrayList<>();
        totals.forEach((from, targets) -> targets.forEach((to, damage) ->
                rows.add(Map.of("from", from, "to", to, "damage", damage))));
        return rows;
    }

    private static void addRoundDamage(Map<String, Map<String, Integer>> totals, List<?> rounds) {
        for (Object round : rounds) {
            var fields = map(round);
            // v2 rounds: player_stats[].player_puuid, damage_events[].receiver_puuid
            for (Object stat : list(fields.get("player_stats"))) {
                var player = map(stat);
                String from = text(player.get("player_puuid"));
                for (Object event : list(player.get("damage_events"))) {
                    add(totals, from, text(map(event).get("receiver_puuid")), map(event).get("damage"));
                }
            }
            // v4 rounds: stats[].player.puuid, damage_events[].player.puuid
            for (Object stat : list(fields.get("stats"))) {
                var player = map(stat);
                String from = text(map(player.get("player")).get("puuid"));
                for (Object event : list(player.get("damage_events"))) {
                    add(totals, from, text(map(map(event).get("player")).get("puuid")), map(event).get("damage"));
                }
            }
        }
    }

    private static void add(Map<String, Map<String, Integer>> totals, String from, String to, Object damage) {
        if (from.isBlank() || to.isBlank() || from.equals(to) || !(damage instanceof Number amount)) return;
        totals.computeIfAbsent(from, key -> new LinkedHashMap<>()).merge(to, amount.intValue(), Integer::sum);
    }

    private static String text(Object value) { return value == null ? "" : value.toString(); }

    private static Map<String, Object> kill(Object value) {
        var kill = pick(map(value), "round", "killer_puuid", "killer_display_name", "victim_puuid", "victim_display_name",
                "damage_weapon_name", "damage_weapon_assets", "finishing_damage", "is_headshot", "kill_time_in_round",
                "player_locations_on_kill", "player_locations", "victim_death_location");
        // Matches cached before the adapter fix hold the text "null" for a missing weapon.
        if (isNullText(kill.get("damage_weapon_name"))) kill.remove("damage_weapon_name");
        var icon = map(kill.get("damage_weapon_assets")).get("killfeed_icon");
        if (icon instanceof String url && (url.contains("/null/") || isNullText(url))) kill.remove("damage_weapon_assets");
        return kill;
    }

    private static boolean isNullText(Object value) {
        return value instanceof String text && (text.isBlank() || "null".equals(text.trim()));
    }

    private static Map<?, ?> map(Object value) { return value instanceof Map<?, ?> fields ? fields : Map.of(); }
    private static List<?> list(Object value) { return value instanceof List<?> items ? items : List.of(); }
    private static Map<String, Object> pick(Map<?, ?> source, String... names) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String name : names) if (source.get(name) != null) result.put(name, source.get(name));
        return result;
    }
}
