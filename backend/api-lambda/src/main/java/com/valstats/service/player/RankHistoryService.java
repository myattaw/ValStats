package com.valstats.service.player;

import com.valstats.service.DynamoDbService;
import jakarta.inject.Singleton;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.*;

/**
 * Game-by-game competitive RR for the rank graph.
 *
 * <p>Points come only from Henrik's MMR records, which carry the exact RR after each
 * game. The player's own match rows add context (act, map, agent, result) but never
 * invent a point: a game with no MMR record is simply absent from the graph.
 */
@Singleton
public class RankHistoryService {

    /** Current tier names (since Episode 5, when Ascendant was added). */
    static final String[] TIER_NAMES = {
            "Unrated", "Unused 1", "Unused 2",
            "Iron 1", "Iron 2", "Iron 3", "Bronze 1", "Bronze 2", "Bronze 3",
            "Silver 1", "Silver 2", "Silver 3", "Gold 1", "Gold 2", "Gold 3",
            "Platinum 1", "Platinum 2", "Platinum 3", "Diamond 1", "Diamond 2", "Diamond 3",
            "Ascendant 1", "Ascendant 2", "Ascendant 3", "Immortal 1", "Immortal 2", "Immortal 3", "Radiant"
    };

    private final DynamoDbService dynamoDbService;

    public RankHistoryService(DynamoDbService dynamoDbService) {
        this.dynamoDbService = dynamoDbService;
    }

    public Map<String, Object> getRankHistory(String puuid, String seasonId) {
        String season = seasonId == null || seasonId.isBlank() ? "all" : seasonId;

        Map<String, Map<String, AttributeValue>> matches = new HashMap<>();
        for (var row : dynamoDbService.getStoredMatchesForPlayer(puuid, 50_000, 1)) {
            String id = s(row, "matchId");
            if (!id.isBlank()) matches.put(id, row);
        }

        // One record per match. A game can be stored twice (recent and full history
        // imports use different timestamps); prefer the record that knows its act.
        Map<String, Map<String, AttributeValue>> byMatch = new HashMap<>();
        for (var row : dynamoDbService.getMMRHistory(puuid)) {
            String id = s(row, "matchId");
            if (id.isBlank() || n(row, "timestamp") <= 0) continue;
            byMatch.merge(id, row, (a, b) -> seasonOf(a).isBlank() && !seasonOf(b).isBlank() ? b : a);
        }

        List<Map<String, Object>> points = new ArrayList<>();
        Map<String, String> seasons = new LinkedHashMap<>();
        for (var entry : byMatch.entrySet()) {
            var mmr = entry.getValue();
            var match = matches.get(entry.getKey());
            String pointSeason = firstNonBlank(seasonOf(mmr), match == null ? "" : seasonOf(match));
            String seasonShort = firstNonBlank(s(mmr, "seasonShort"), match == null ? "" : s(match, "seasonShort"));
            if (!"all".equalsIgnoreCase(season) && !season.equals(pointSeason)) continue;
            // Placement games before a rank exists report tier 0 and carry no RR.
            int tier = (int) n(mmr, "currenttier");
            if (tier < 3) continue;

            Map<String, Object> point = new LinkedHashMap<>();
            point.put("matchId", entry.getKey());
            point.put("timestamp", n(mmr, "timestamp"));
            point.put("elo", n(mmr, "mmr"));
            point.put("rrChange", n(mmr, "rr"));
            point.put("tier", tier);
            point.put("rankingInTier", n(mmr, "ranking_in_tier"));
            point.put("tierName", tierName(s(mmr, "rank"), tier));
            point.put("seasonId", pointSeason);
            point.put("seasonShort", seasonShort);
            point.put("map", firstNonBlank(match == null ? "" : s(match, "map"), s(mmr, "map")));
            if (match != null) {
                point.put("agentId", s(match, "agentId"));
                point.put("agentName", s(match, "agentName"));
                point.put("result", switch (PlayerInsightsService.outcome(match)) {
                    case WIN -> "win";
                    case LOSS -> "loss";
                    case DRAW -> "draw";
                    default -> "";
                });
                if (match.containsKey("redRoundsWon") && match.containsKey("blueRoundsWon")) {
                    boolean red = "red".equalsIgnoreCase(s(match, "team"));
                    long own = n(match, red ? "redRoundsWon" : "blueRoundsWon");
                    long other = n(match, red ? "blueRoundsWon" : "redRoundsWon");
                    point.put("score", own + "-" + other);
                }
            }
            points.add(point);
        }
        points.sort(Comparator.comparingLong(p -> (Long) p.get("timestamp")));
        for (var point : points) {
            String id = (String) point.get("seasonId");
            if (!id.isBlank()) seasons.putIfAbsent(id, (String) point.get("seasonShort"));
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("points", points);
        data.put("seasons", seasons.entrySet().stream()
                .map(e -> Map.of("id", e.getKey(), "short", e.getValue() == null ? "" : e.getValue()))
                .toList());
        return Map.of("status", 200, "data", data);
    }

    /** Season ids are UUIDs; Henrik sometimes reports placeholders such as "0", which mean unknown. */
    static String seasonOf(Map<String, AttributeValue> row) {
        String id = s(row, "seasonId");
        return id.length() >= 32 ? id : "";
    }

    static String tierName(String stored, int tier) {
        if (stored != null && !stored.isBlank() && !"Unknown".equalsIgnoreCase(stored)) return stored;
        return tier >= 0 && tier < TIER_NAMES.length ? TIER_NAMES[tier] : "Unknown";
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
    }

    private static String s(Map<String, AttributeValue> row, String key) {
        AttributeValue value = row.get(key);
        return value == null || value.s() == null ? "" : value.s();
    }

    private static long n(Map<String, AttributeValue> row, String key) {
        AttributeValue value = row.get(key);
        if (value == null || value.n() == null) return 0L;
        try {
            return (long) Double.parseDouble(value.n());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
