package com.valstats.service.match;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MatchResponseFormatterTest {

    private final MatchResponseFormatter formatter = new MatchResponseFormatter();

    @Test
    void formatsAnEmptyCachedMatchPage() {
        var response = formatter.formatCachedMatches(List.of(), List.of());

        assertEquals(200, response.status());
        assertTrue(response.cached());
        assertTrue(response.data().isEmpty());
    }

    @Test
    void formatsCachedMatchDetails() {
        Map<String, AttributeValue> metadata = Map.of(
                "matchId", AttributeValue.fromS("match-1"),
                "map", AttributeValue.fromS("Ascent"),
                "gameStart", AttributeValue.fromN("123"),
                "roundsPlayed", AttributeValue.fromN("20")
        );

        var response = formatter.formatCachedMatchDetails(metadata, List.of());

        assertEquals(200, response.status());
        assertTrue(response.cached());
        assertEquals("match-1", response.data().metadata().matchid());
        assertEquals("Ascent", response.data().metadata().map());
        assertTrue(response.data().players().allPlayers().isEmpty());
    }

    @Test
    void calculatesAdrForOlderRowsWithoutPrecomputedAdr() {
        Map<String, AttributeValue> match = Map.ofEntries(
                Map.entry("matchId", AttributeValue.fromS("match-1")),
                Map.entry("gameStart", AttributeValue.fromN("123")),
                Map.entry("damage_made", AttributeValue.fromN("3600")),
                Map.entry("rounds_played", AttributeValue.fromN("24")),
                Map.entry("redRoundsWon", AttributeValue.fromN("13")),
                Map.entry("blueRoundsWon", AttributeValue.fromN("11"))
        );

        var response = formatter.formatCachedMatches(List.of(match), List.of());

        assertEquals(150L, response.data().get(0).adr());
        assertEquals(24, response.data().get(0).roundsPlayed());
    }

    @Test
    void distinguishesMissingRrFromAZeroRrChange() {
        var matches = List.of(
                Map.of("matchId", AttributeValue.fromS("missing")),
                Map.of("matchId", AttributeValue.fromS("zero")),
                Map.of("matchId", AttributeValue.fromS("loss")));
        var mmr = List.of(
                Map.of("matchId", AttributeValue.fromS("zero"), "rr", AttributeValue.fromN("0")),
                Map.of("matchId", AttributeValue.fromS("loss"), "rr", AttributeValue.fromN("-17")));

        var rows = formatter.formatCachedMatches(matches, mmr).data();

        assertNull(rows.get(0).rrChange());
        assertEquals(Integer.valueOf(0), rows.get(1).rrChange());
        assertEquals(Integer.valueOf(-17), rows.get(2).rrChange());
    }
}
