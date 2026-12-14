package com.valstats.service.match;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.valstats.model.stored.StoredMatchesResponse.*;

import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/** Converts v3 full matches into the same summaries used by the stored-history pipeline. */
final class RecentMatchMapper {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Properties MAP_IDS = new Properties();
    private static final Pattern AGENT_ID = Pattern.compile("/agents/([0-9a-fA-F-]{36})/");
    static {
        try (var input = RecentMatchMapper.class.getResourceAsStream("/match-map-ids.properties")) {
            if (input != null) MAP_IDS.load(input);
        } catch (IOException e) { throw new ExceptionInInitializerError(e); }
    }

    static Optional<StoredMatch> summary(Map<String, Object> data, String puuid) {
        JsonNode root = JSON.valueToTree(data);
        JsonNode meta = root.path("metadata");
        String id = meta.path("matchid").asText("");
        String season = meta.path("season_id").asText("");
        if (season.isBlank()) season = "unknown";
        long start = meta.path("game_start").asLong();
        if (!FullMatchCache.isComplete(id, data) || id.isBlank() || start <= 0) {
            return Optional.empty();
        }
        List<Player> roster = new ArrayList<>();
        JsonNode viewer = null;
        for (JsonNode player : root.path("players").path("all_players")) {
            roster.add(new Player(text(player, "puuid"), text(player, "name"),
                    text(player, "tag"), text(player, "team")));
            if (puuid.equals(text(player, "puuid"))) viewer = player;
        }
        if (viewer == null || !viewer.path("stats").isObject()) return Optional.empty();
        JsonNode stats = viewer.path("stats");
        String mapName = text(meta, "map");
        String mapId = meta.path("map_id").asText(MAP_IDS.getProperty(
                mapName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""), ""));
        var agent = AGENT_ID.matcher(viewer.path("assets").path("agent").path("small").asText(""));
        String agentId = agent.find() ? agent.group(1).toLowerCase(Locale.ROOT) : "";
        return Optional.of(new StoredMatch(
                new Meta(id, new MapInfo(mapId, mapName), text(meta, "game_version"),
                        meta.path("mode_id").asText(text(meta, "mode")), Instant.ofEpochSecond(start).toString(),
                        new Season(season, text(meta, "season_short")), text(meta, "region"), text(meta, "cluster")),
                new Stats(puuid, text(viewer, "name"), text(viewer, "tag"), text(viewer, "team"),
                        viewer.path("level").asInt(), new com.valstats.model.stored.StoredMatchesResponse.Character(
                                agentId, text(viewer, "character")), viewer.path("currenttier").asInt(),
                        stats.path("score").asInt(), stats.path("kills").asInt(), stats.path("deaths").asInt(),
                        stats.path("assists").asInt(), new Shots(stats.path("headshots").asInt(),
                                stats.path("bodyshots").asInt(), stats.path("legshots").asInt()),
                        new Damage(viewer.path("damage_made").asInt(), viewer.path("damage_received").asInt())),
                new Teams(root.path("teams").path("red").path("rounds_won").asInt(),
                        root.path("teams").path("blue").path("rounds_won").asInt()), roster));
    }

    private static String text(JsonNode node, String key) { return node.path(key).asText(""); }
}
