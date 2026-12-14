package com.valstats.client;

import com.valstats.model.stored.StoredMatchesResponse;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.http.client.annotation.Client;

import java.util.Map;

@Client("https://api.henrikdev.xyz")
public interface ValorantApiClient {

    @Get("/valorant/v4/matches/{region}/pc/{name}/{tag}")
    Map<String, Object> getRecentMatches(
            @PathVariable String region, @PathVariable String name, @PathVariable String tag,
            @QueryValue("size") Integer size, @QueryValue("start") Integer start);

    @Get("/valorant/v4/matches/{region}/pc/{name}/{tag}")
    Map<String, Object> getRecentMatchesByMode(
            @PathVariable String region, @PathVariable String name, @PathVariable String tag,
            @QueryValue("size") Integer size, @QueryValue("start") Integer start,
            @QueryValue("mode") String mode);

    @Get("/valorant/v1/stored-matches/{region}/{name}/{tag}")
    StoredMatchesResponse getStoredMatches(
            @PathVariable String region,
            @PathVariable String name,
            @PathVariable String tag,
            @QueryValue(value = "size", defaultValue = "10") Integer size,
            @QueryValue(value = "page", defaultValue = "1") Integer page,
            @Nullable @QueryValue("mode") String filter
    );

    /** Returns Henrik's complete compact stored-match collection without enabling pagination. */
    @Get("/valorant/v1/stored-matches/{region}/{name}/{tag}")
    StoredMatchesResponse getAllStoredMatches(
            @PathVariable String region,
            @PathVariable String name,
            @PathVariable String tag
    );

    @Get("/valorant/v1/mmr-history/{region}/{name}/{tag}")
    Map<String, Object> getMMRHistory(
            @PathVariable String region,
            @PathVariable String name,
            @PathVariable String tag
    );

    /** Every competitive game Henrik has stored for the player, with exact RR (no size = unlimited). */
    @Get("/valorant/v1/by-puuid/stored-mmr-history/{region}/{puuid}")
    Map<String, Object> getStoredMMRHistory(
            @PathVariable String region,
            @PathVariable String puuid
    );

    @Get("/valorant/v1/account/{name}/{tag}")
    Map<String, Object> getAccount(
            @PathVariable String name,
            @PathVariable String tag
    );

    @Get("/valorant/v1/by-puuid/account/{puuid}")
    Map<String, Object> getAccountByPuuid(
            @PathVariable String puuid
    );

    @Get("/valorant/v2/match/{matchid}")
    Map<String, Object> getMatchById(
            @PathVariable String matchid
    );

    @Get("/valorant/v2/mmr/{region}/{name}/{tag}")
    Map<String, Object> getMMR(
            @PathVariable String region,
            @PathVariable String name,
            @PathVariable String tag
    );
}
