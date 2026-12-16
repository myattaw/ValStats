package com.valstats.service.match;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.Map;

/** Adapts paginated v4 matches to the v2 detail shape already consumed by the UI. */
final class RecentMatchAdapter {
    private static final ObjectMapper JSON = new ObjectMapper();

    static Map<String, Object> adapt(Map<String, Object> data) {
        JsonNode raw = JSON.valueToTree(data);
        JsonNode meta = raw.path("metadata");
        if (!meta.hasNonNull("match_id")) return data;
        ObjectNode result = JSON.createObjectNode();
        // Keep the original full match, including fields not yet displayed by the UI.
        result.set("source_v4", raw);
        result.put("is_available", meta.path("is_completed").asBoolean(true));
        ObjectNode metadata = result.putObject("metadata");
        metadata.put("matchid", meta.path("match_id").asText());
        metadata.put("map", meta.path("map").path("name").asText());
        metadata.put("map_id", meta.path("map").path("id").asText());
        metadata.put("game_start", Instant.parse(meta.path("started_at").asText()).getEpochSecond());
        metadata.put("game_length", meta.path("game_length_in_ms").asLong() / 1000);
        metadata.put("season_id", meta.path("season").path("id").asText());
        metadata.put("season_short", meta.path("season").path("short").asText());
        metadata.put("mode_id", meta.path("queue").path("id").asText());
        metadata.put("mode", meta.path("queue").path("name").asText());
        metadata.put("rounds_played", raw.path("rounds").size());
        copy(meta, metadata, "region", "cluster", "platform", "game_version");

        var players = result.putObject("players").putArray("all_players");
        for (JsonNode player : raw.path("players")) {
            ObjectNode converted = players.addObject();
            copy(player, converted, "puuid", "name", "tag", "stats", "economy", "party_id", "account_level");
            converted.put("team", player.path("team_id").asText());
            converted.put("character", player.path("agent").path("name").asText());
            converted.put("currenttier", player.path("tier").path("id").asInt());
            converted.put("currenttier_patched", player.path("tier").path("name").asText());
            converted.put("level", player.path("account_level").asInt());
            converted.put("damage_made", player.path("stats").path("damage").path("dealt").asInt());
            converted.put("damage_received", player.path("stats").path("damage").path("received").asInt());
            var assets = converted.putObject("assets");
            assets.putObject("agent").put("small", "https://media.valorant-api.com/agents/"
                    + player.path("agent").path("id").asText() + "/displayicon.png");
            assets.putObject("card").put("small", "https://media.valorant-api.com/playercards/"
                    + player.path("customization").path("card").asText() + "/smallart.png");
        }
        var teams = result.putObject("teams");
        for (JsonNode team : raw.path("teams")) {
            var converted = teams.putObject(team.path("team_id").asText().toLowerCase(java.util.Locale.ROOT));
            converted.put("rounds_won", team.path("rounds").path("won").asInt());
            converted.put("rounds_lost", team.path("rounds").path("lost").asInt());
            converted.put("has_won", team.path("won").asBoolean());
        }
        var rounds = result.putArray("rounds");
        for (JsonNode round : raw.path("rounds")) {
            var converted = rounds.addObject();
            converted.put("winning_team", round.path("winning_team").asText());
            converted.put("end_type", round.path("result").asText());
            converted.putObject("plant_events").putObject("planted_by")
                    .put("display_name", displayName(round.path("plant").path("player")));
            converted.putObject("defuse_events").putObject("defused_by")
                    .put("display_name", displayName(round.path("defuse").path("player")));
        }
        var kills = result.putArray("kills");
        for (JsonNode kill : raw.path("kills")) {
            var converted = kills.addObject();
            // v4 round numbers are always zero-based, even if round zero has no kills.
            converted.put("round", kill.path("round").asInt() + 1);
            converted.put("kill_time_in_round", kill.path("time_in_round_in_ms").asLong());
            converted.put("killer_puuid", kill.path("killer").path("puuid").asText());
            converted.put("killer_display_name", displayName(kill.path("killer")));
            converted.put("victim_puuid", kill.path("victim").path("puuid").asText());
            converted.put("victim_display_name", displayName(kill.path("victim")));
            // asText() turns a JSON null into the text "null", so only copy values that are really there.
            JsonNode weapon = kill.path("weapon");
            String weaponName = presentText(weapon.path("name"));
            if (weaponName != null) converted.put("damage_weapon_name", weaponName);
            String weaponId = presentText(weapon.path("id"));
            if (weaponId != null && "Weapon".equalsIgnoreCase(weapon.path("type").asText())) {
                converted.putObject("damage_weapon_assets").put("killfeed_icon",
                        "https://media.valorant-api.com/weapons/" + weaponId + "/killstreamicon.png");
            }
            if (kill.hasNonNull("location")) converted.set("victim_death_location", kill.get("location"));
            var locations = converted.putArray("player_locations_on_kill");
            for (JsonNode location : kill.path("player_locations")) {
                var entry = locations.addObject();
                entry.put("player_puuid", location.path("player").path("puuid").asText());
                entry.put("player_team", location.path("player").path("team").asText());
                copy(location, entry, "location", "view_radians");
            }
        }
        return JSON.convertValue(result, new TypeReference<>() {});
    }

    private static String displayName(JsonNode player) {
        String name = player.path("name").asText("");
        String tag = player.path("tag").asText("");
        return tag.isBlank() ? name : name + "#" + tag;
    }

    /** The node's text, or null when it is missing, JSON null, blank, or the text "null". */
    static String presentText(JsonNode node) {
        if (node == null || !node.isTextual()) return null;
        String text = node.asText().trim();
        return text.isEmpty() || "null".equals(text) ? null : text;
    }

    private static void copy(JsonNode from, ObjectNode to, String... keys) {
        for (String key : keys) if (from.hasNonNull(key)) to.set(key, from.get(key));
    }
}
