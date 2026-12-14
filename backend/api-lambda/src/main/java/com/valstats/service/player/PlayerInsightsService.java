package com.valstats.service.player;

import com.valstats.service.DynamoDbService;
import com.valstats.service.match.FullMatchCache;
import com.valstats.service.match.FullMatchCache.RosterPlayer;
import jakarta.inject.Singleton;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.*;

/**
 * Map, agent and teammate breakdowns for one player, honouring the same act and
 * mode filters as the stats overview.
 *
 * <p>Map and agent figures come from the player's own match rows (full history).
 * Teammate figures need rosters, which Henrik's bulk history lacks, so they cover
 * only the most recent matches whose scoreboard has been fetched at some point;
 * the response says how many matches that was.
 */
@Singleton
public class PlayerInsightsService {

    static final int SOCIAL_MATCH_WINDOW = 100;
    /** Full payloads read per request to backfill rosters for older cached matches. */
    static final int ROSTER_UPGRADES_PER_REQUEST = 6;
    static final int MIN_GAMES_TOGETHER = 2;
    static final int MAX_PLAYERS = 12;

    private final DynamoDbService dynamoDbService;
    private final FullMatchCache fullMatchCache;

    public PlayerInsightsService(DynamoDbService dynamoDbService, FullMatchCache fullMatchCache) {
        this.dynamoDbService = dynamoDbService;
        this.fullMatchCache = fullMatchCache;
    }

    public Map<String, Object> getInsights(String puuid, String seasonId, String mode) {
        String season = seasonId == null || seasonId.isBlank() ? "all" : seasonId;
        String normalizedMode = mode == null || mode.isBlank() ? "all"
                : mode.replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);

        List<Map<String, AttributeValue>> rows = dynamoDbService.getStoredMatchesForPlayer(puuid, 50_000, 1).stream()
                .filter(row -> "all".equalsIgnoreCase(season) || season.equals(s(row, "seasonId")))
                .filter(row -> "all".equals(normalizedMode) || normalizedMode.equals(s(row, "mode")))
                .sorted(Comparator.comparingLong((Map<String, AttributeValue> row) -> n(row, "gameStart")).reversed())
                .toList();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("matches", rows.size());
        data.put("maps", breakdown(rows, "mapId", "map"));
        data.put("agents", breakdown(rows, "agentId", "agentName"));
        data.putAll(social(puuid, rows));
        return Map.of("status", 200, "data", data);
    }

    // ---------------------------------------------------------------- maps / agents

    private List<Map<String, Object>> breakdown(List<Map<String, AttributeValue>> rows, String idField, String nameField) {
        Map<String, Totals> groups = new LinkedHashMap<>();
        for (var row : rows) {
            String name = s(row, nameField);
            String id = s(row, idField);
            if (name.isBlank() && id.isBlank()) continue;
            String key = id.isBlank() ? name.toLowerCase(Locale.ROOT) : id;
            groups.computeIfAbsent(key, ignored -> new Totals(id, name)).add(row);
        }
        return groups.values().stream()
                .sorted(Comparator.comparingLong((Totals t) -> t.games).reversed()
                        .thenComparing(t -> t.name))
                .map(Totals::toMap)
                .toList();
    }

    private static final class Totals {
        final String id;
        final String name;
        long games, wins, losses, draws, kills, deaths, assists, score, damage, rounds, head, body, leg;

        Totals(String id, String name) { this.id = id; this.name = name; }

        void add(Map<String, AttributeValue> row) {
            games++;
            switch (outcome(row)) {
                case WIN -> wins++;
                case LOSS -> losses++;
                case DRAW -> draws++;
                default -> { }
            }
            kills += n(row, "kills"); deaths += n(row, "deaths"); assists += n(row, "assists");
            score += n(row, "score"); damage += n(row, "damage_made"); rounds += n(row, "rounds_played");
            head += n(row, "headshots"); body += n(row, "bodyshots"); leg += n(row, "legshots");
        }

        Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("name", name);
            out.put("games", games);
            out.put("wins", wins);
            out.put("losses", losses);
            out.put("draws", draws);
            out.put("winRate", rate(wins, wins + losses));
            out.put("kd", round2(deaths == 0 ? kills : (double) kills / deaths));
            out.put("acs", rounds == 0 ? 0.0 : Math.round((double) score / rounds * 10) / 10.0);
            out.put("adr", rounds == 0 ? 0.0 : Math.round((double) damage / rounds * 10) / 10.0);
            long shots = head + body + leg;
            out.put("headshotPercent", shots == 0 ? 0.0 : Math.round(head * 1000.0 / shots) / 10.0);
            out.put("kills", kills);
            out.put("deaths", deaths);
            out.put("assists", assists);
            return out;
        }
    }

    // ---------------------------------------------------------------- teammates

    private Map<String, Object> social(String puuid, List<Map<String, AttributeValue>> rows) {
        List<Map<String, AttributeValue>> window = rows.stream()
                .filter(row -> isTeamSide(s(row, "team")))
                .limit(SOCIAL_MATCH_WINDOW)
                .toList();
        List<String> ids = window.stream().map(row -> s(row, "matchId")).filter(id -> !id.isBlank()).toList();
        Map<String, Map<String, RosterPlayer>> rosters = new HashMap<>(fullMatchCache.getRosters(ids));
        upgradeMissingRosters(ids, rosters);

        Map<String, Partner> with = new LinkedHashMap<>();
        Map<String, Partner> against = new LinkedHashMap<>();
        long analyzed = 0, wins = 0, losses = 0;
        for (var row : window) {
            Map<String, RosterPlayer> roster = rosters.get(s(row, "matchId"));
            if (roster == null || !roster.containsKey(puuid)) continue;
            analyzed++;
            Outcome result = outcome(row);
            if (result == Outcome.WIN) wins++;
            if (result == Outcome.LOSS) losses++;
            String myTeam = s(row, "team");
            roster.forEach((otherPuuid, player) -> {
                if (otherPuuid.equals(puuid) || !isTeamSide(player.team())) return;
                Map<String, Partner> bucket = player.team().equalsIgnoreCase(myTeam) ? with : against;
                // Rows are newest first, so the first sighting carries the latest name.
                bucket.computeIfAbsent(otherPuuid, id -> new Partner(id, player.name(), player.tag()))
                        .add(result, n(row, "gameStart"));
            });
        }

        List<Partner> teammates = partners(with);
        List<Partner> opponents = partners(against);
        // Rosters keep the name used in that match. Show the current Riot ID when we
        // know it, so renamed players are not listed under an old name.
        List<String> shown = new ArrayList<>();
        teammates.forEach(p -> shown.add(p.puuid));
        opponents.forEach(p -> shown.add(p.puuid));
        Map<String, Map<String, String>> current = shown.isEmpty() ? Map.of() : dynamoDbService.getProfileNames(shown);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("teammates", teammates.stream().map(p -> p.toMap(current.get(p.puuid))).toList());
        out.put("opponents", opponents.stream().map(p -> p.toMap(current.get(p.puuid))).toList());
        out.put("social", Map.of(
                "matchesAnalyzed", analyzed,
                "matchesConsidered", window.size(),
                "winRate", rate(wins, wins + losses)));
        return out;
    }

    /** Rosters were introduced after many full payloads were cached: derive a few per request. */
    private void upgradeMissingRosters(List<String> ids, Map<String, Map<String, RosterPlayer>> rosters) {
        int upgraded = 0;
        for (String id : ids) {
            if (upgraded >= ROSTER_UPGRADES_PER_REQUEST) break;
            if (rosters.containsKey(id)) continue;
            upgraded++;
            Optional<Map<String, Object>> full = fullMatchCache.get(id);
            if (full.isEmpty()) continue;
            fullMatchCache.persistRoster(id, full.get());
            rosters.putAll(fullMatchCache.getRosters(List.of(id)));
        }
    }

    private List<Partner> partners(Map<String, Partner> partners) {
        return partners.values().stream()
                .filter(p -> p.games >= MIN_GAMES_TOGETHER)
                .sorted(Comparator.comparingLong((Partner p) -> p.games).reversed()
                        .thenComparing(Comparator.comparingLong((Partner p) -> p.lastPlayed).reversed()))
                .limit(MAX_PLAYERS)
                .toList();
    }

    private static final class Partner {
        final String puuid, name, tag;
        long games, wins, losses, draws, lastPlayed;

        Partner(String puuid, String name, String tag) { this.puuid = puuid; this.name = name; this.tag = tag; }

        void add(Outcome result, long playedAt) {
            games++;
            if (result == Outcome.WIN) wins++;
            else if (result == Outcome.LOSS) losses++;
            else if (result == Outcome.DRAW) draws++;
            lastPlayed = Math.max(lastPlayed, playedAt);
        }

        Map<String, Object> toMap(Map<String, String> currentName) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("puuid", puuid);
            out.put("name", currentName == null ? name : currentName.get("name"));
            out.put("tag", currentName == null ? tag : currentName.get("tag"));
            out.put("games", games);
            out.put("wins", wins);
            out.put("losses", losses);
            out.put("draws", draws);
            out.put("winRate", rate(wins, wins + losses));
            out.put("lastPlayed", lastPlayed);
            return out;
        }
    }

    // ---------------------------------------------------------------- helpers

    enum Outcome { WIN, LOSS, DRAW, UNKNOWN }

    static Outcome outcome(Map<String, AttributeValue> row) {
        String team = s(row, "team").toLowerCase(Locale.ROOT);
        if (!row.containsKey("redRoundsWon") || !row.containsKey("blueRoundsWon") || !isTeamSide(team)) {
            return Outcome.UNKNOWN;
        }
        long red = n(row, "redRoundsWon"), blue = n(row, "blueRoundsWon");
        if (red == blue) return Outcome.DRAW;
        return (red > blue) == "red".equals(team) ? Outcome.WIN : Outcome.LOSS;
    }

    private static boolean isTeamSide(String team) {
        return "red".equalsIgnoreCase(team) || "blue".equalsIgnoreCase(team);
    }

    private static double rate(long wins, long decided) {
        return decided == 0 ? 0.0 : Math.round(wins * 1000.0 / decided) / 10.0;
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static String s(Map<String, AttributeValue> row, String key) {
        AttributeValue value = row.get(key);
        return value == null || value.s() == null ? "" : value.s();
    }

    private static long n(Map<String, AttributeValue> row, String key) {
        AttributeValue value = row.get(key);
        if (value == null || value.n() == null) return 0L;
        try { return (long) Double.parseDouble(value.n()); } catch (NumberFormatException e) { return 0L; }
    }
}
