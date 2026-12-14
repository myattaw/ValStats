package com.valstats.service;

import com.valstats.client.HenrikApiRequestQueue;
import com.valstats.client.ValorantApiClient;
import com.valstats.service.match.MatchDataService;
import com.valstats.service.player.PlayerCacheService;
import com.valstats.service.player.PlayerStatsService;
import com.valstats.service.queue.RefreshQueuePublisher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;
import java.util.Optional;
import com.valstats.model.queue.RefreshJob;
import com.valstats.model.response.MatchResponses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

@ExtendWith(MockitoExtension.class)
class ValorantServiceTest {

    @Mock MatchDataService matchDataService;
    @Mock PlayerStatsService playerStatsService;
    @Mock PlayerCacheService playerCacheService;
    @Mock ValorantApiClient apiClient;
    @Mock DynamoDbService dynamoDbService;
    @Mock HenrikApiRequestQueue apiRequestQueue;
    @Mock RefreshQueuePublisher refreshQueuePublisher;

    @Test
    void recentResponseDoesNotWaitForOrQueueOlderHistory() {
        when(playerCacheService.getPuuidByNameTag("Player", "Tag")).thenReturn(Optional.of("p1"));
        when(matchDataService.needsRefresh("p1", "na", "Player", "Tag", "all")).thenReturn(true);
        when(dynamoDbService.tryQueueBackfill("p1", "RECENT_VIEW#all")).thenReturn(true);
        var expected = Map.<String, Object>of("status", 200, "data", java.util.List.of(), "updated", true);
        when(matchDataService.getRecentMatchHistory("p1", "na", "Player", "Tag", "all", true)).thenReturn(expected);
        var service = new ValorantService(matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);
        assertEquals(expected, service.getRecentMatches("na", "Player", "Tag", "all"));
        verify(dynamoDbService).updateBackfillState("p1", "RECENT_VIEW#all", "COMPLETE", 1);
        verifyNoInteractions(apiClient, apiRequestQueue);
        verify(refreshQueuePublisher, org.mockito.Mockito.never()).enqueue(any());
    }

    @Test
    void recentRefreshQueuesSelectedModeAndImmediatelyReturnsCachedMatches() {
        when(playerCacheService.getPuuidByNameTag("Player", "Tag")).thenReturn(Optional.of("p1"));
        when(matchDataService.needsRefresh("p1", "na", "Player", "Tag", "competitive")).thenReturn(true);
        when(dynamoDbService.tryQueueBackfill("p1", "RECENT_VIEW#competitive")).thenReturn(true);
        when(refreshQueuePublisher.isConfigured()).thenReturn(true);
        var expected = Map.<String, Object>of("status", 200, "data", java.util.List.of("cached"), "updated", false);
        when(matchDataService.getRecentMatchHistory("p1", "na", "Player", "Tag", "competitive", false))
                .thenReturn(expected);
        var service = new ValorantService(matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);
        var response = service.getRecentMatches("na", "Player", "Tag", "competitive");
        assertEquals(expected.get("data"), response.get("data"));
        assertEquals(false, response.get("updated"));
        assertEquals(true, response.get("refreshing"));
        verify(refreshQueuePublisher).enqueue(argThat(job -> "RECENT_VIEW#competitive".equals(job.kind())
                && "p1".equals(job.puuid())));
        verify(matchDataService, org.mockito.Mockito.never())
                .getRecentMatchHistory("p1", "na", "Player", "Tag", "competitive", true);
        verifyNoInteractions(apiClient, apiRequestQueue);
    }

    @Test
    void failedRecentEnqueueReleasesTheRefreshLease() {
        when(playerCacheService.getPuuidByNameTag("Player", "Tag")).thenReturn(Optional.of("p1"));
        when(matchDataService.needsRefresh("p1", "na", "Player", "Tag", "all")).thenReturn(true);
        when(dynamoDbService.tryQueueBackfill("p1", "RECENT_VIEW#all")).thenReturn(true);
        when(refreshQueuePublisher.isConfigured()).thenReturn(true);
        org.mockito.Mockito.doThrow(new IllegalStateException("queue unavailable"))
                .when(refreshQueuePublisher).enqueue(any());
        var service = new ValorantService(matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> service.getRecentMatches("na", "Player", "Tag", "all"));
        verify(dynamoDbService).updateBackfillState("p1", "RECENT_VIEW#all", "FAILED", 1);
    }

    @Test
    void concurrentRecentRequestUsesCachedResponseWhileTheFirstRequestRuns() {
        when(playerCacheService.getPuuidByNameTag("Player", "Tag")).thenReturn(Optional.of("p1"));
        when(matchDataService.needsRefresh("p1", "na", "Player", "Tag", "all")).thenReturn(true);
        when(matchDataService.getRecentMatchHistory("p1", "na", "Player", "Tag", "all", false))
                .thenReturn(Map.of("status", 200, "data", java.util.List.of()));
        var service = new ValorantService(matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);
        assertEquals(true, service.getRecentMatches("na", "Player", "Tag", "all").get("refreshing"));
        org.mockito.Mockito.verify(matchDataService, org.mockito.Mockito.never())
                .getRecentMatchHistory("p1", "na", "Player", "Tag", "all", true);
    }

    @Test
    void historyContinuationUsesLowPriorityQueueAfterRecentResponse() {
        when(playerCacheService.getPuuidByNameTag("Player", "Tag")).thenReturn(Optional.of("p1"));
        when(dynamoDbService.tryQueueBackfill("p1", "HISTORY")).thenReturn(true);
        when(refreshQueuePublisher.isConfigured()).thenReturn(true);
        var service = new ValorantService(matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);
        assertEquals(202, service.refreshHistory("na", "Player", "Tag", true).get("status"));
        verify(refreshQueuePublisher).enqueueLowPriority(argThat((RefreshJob job) ->
                "HISTORY".equals(job.kind()) && job.page() == 1));
        verifyNoInteractions(matchDataService);
    }

    @Test
    void summaryUsesCachedAggregateAndBoundedRecentMatches() {
        when(playerCacheService.getCachedAccount("Player", "NA1"))
                .thenReturn(Optional.of(Map.of(
                        "puuid", "puuid", "name", "Player", "tag", "NA1", "account_level", 100L)));
        when(playerStatsService.getOverallStats("puuid"))
                .thenReturn(Map.of("status", 200, "data", Map.of("matches_played", 25L)));
        when(matchDataService.getPlayerMatches("puuid", "na", "Player", "NA1", 10, null, "all", "all"))
                .thenReturn(new MatchResponses.MatchHistoryResponse(200, true, java.util.List.of(), null));
        ValorantService service = new ValorantService(
                matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);

        Map<String, Object> response = service.getPlayerSummary("na", "Player", "NA1", 99);

        assertEquals(200, response.get("status"));
        Map<?, ?> data = (Map<?, ?>) response.get("data");
        assertEquals(10, data.get("recent_match_limit"));
        assertEquals(25L, ((Map<?, ?>) data.get("overall")).get("matches_played"));
        assertEquals(java.util.List.of(), data.get("recent_matches"));
        verifyNoInteractions(apiClient, apiRequestQueue);
    }

    @Test
    void summaryUsesKnownPuuidWithoutWaitingForHenrik() {
        when(playerCacheService.getCachedAccount("Player", "NA1")).thenReturn(Optional.empty());
        when(playerCacheService.getCachedIdentity("known-puuid")).thenReturn(Optional.of(Map.of(
                "puuid", "known-puuid", "name", "Player", "tag", "NA1", "profile_complete", false)));
        when(playerStatsService.getOverallStats("known-puuid"))
                .thenReturn(Map.of("status", 200, "data", Map.of("matches_played", 0L)));
        when(matchDataService.getPlayerMatches("known-puuid", "na", "Player", "NA1", 10, null, "all", "all"))
                .thenReturn(new MatchResponses.MatchHistoryResponse(200, true, java.util.List.of(), null));
        when(refreshQueuePublisher.isConfigured()).thenReturn(true);
        ValorantService service = new ValorantService(
                matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);

        Map<String, Object> response = service.getPlayerSummary(
                "na", "Player", "NA1", "known-puuid", 10);

        assertEquals(200, response.get("status"));
        verify(playerCacheService).storeUnverifiedIdentity("known-puuid", "Player", "NA1", "na");
        verify(refreshQueuePublisher).enqueue(argThat((RefreshJob job) ->
                "PROFILE".equals(job.kind()) && "known-puuid".equals(job.puuid())));
        verifyNoInteractions(apiClient, apiRequestQueue);
    }

    @Test
    void accountReturnsPartialIdentityAndQueuesEnrichment() {
        when(playerCacheService.getCachedAccount("Player", "NA1")).thenReturn(Optional.empty());
        when(playerCacheService.getCachedIdentity("Player", "NA1")).thenReturn(Optional.of(Map.of(
                "puuid", "known-puuid", "name", "Player", "tag", "NA1",
                "region", "na", "profile_complete", false)));
        when(refreshQueuePublisher.isConfigured()).thenReturn(true);
        ValorantService service = new ValorantService(
                matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);

        Map<String, Object> response = service.getAccountDetails("Player", "NA1");

        assertEquals(200, response.get("status"));
        assertEquals(false, ((Map<?, ?>) response.get("data")).get("profile_complete"));
        verify(refreshQueuePublisher).enqueue(argThat((RefreshJob job) ->
                "PROFILE".equals(job.kind()) && "known-puuid".equals(job.puuid())));
        verifyNoInteractions(apiClient, apiRequestQueue);
    }

    @Test
    void playerIdentityUsesObservedScoreboardNameWithoutHenrik() {
        when(playerCacheService.getCachedIdentity("known-puuid")).thenReturn(Optional.empty());
        when(playerCacheService.isCurrentNameOwner("known-puuid", "Player", "NA1")).thenReturn(true);
        when(playerCacheService.getPlayerNameHistory("known-puuid")).thenReturn(java.util.List.of(Map.of(
                "name", "Player", "tag", "NA1", "lastSeen", 123L)));
        when(refreshQueuePublisher.isConfigured()).thenReturn(true);
        ValorantService service = new ValorantService(
                matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);

        Map<String, Object> response = service.getPlayerIdentity("known-puuid");

        assertEquals(200, response.get("status"));
        verify(playerCacheService).storeUnverifiedIdentity("known-puuid", "Player", "NA1", "na");
        verify(refreshQueuePublisher).enqueue(argThat((RefreshJob job) -> "PROFILE".equals(job.kind())));
        verifyNoInteractions(apiClient, apiRequestQueue);
    }

    @Test
    void refreshIsQueuedWhenSqsIsConfigured() {
        when(playerCacheService.getPuuidByNameTag("Player", "NA1"))
                .thenReturn(Optional.of("puuid"));
        when(matchDataService.needsRefresh("puuid", "na", "Player", "NA1"))
                .thenReturn(true);
        when(refreshQueuePublisher.isConfigured()).thenReturn(true);
        when(dynamoDbService.tryQueueBackfill("puuid", "RECENT")).thenReturn(true);
        ValorantService service = new ValorantService(
                matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);

        Map<String, Object> response = service.refreshMatches("na", "Player", "NA1");

        assertEquals(202, response.get("status"));
        verify(refreshQueuePublisher).enqueue(argThat((RefreshJob job) ->
                "puuid".equals(job.puuid()) && "na".equals(job.region())));
    }

    @Test
    void stalledHistoryIsResumedBeforeStartingAnotherRecentRefresh() {
        when(playerCacheService.getPuuidByNameTag("Player", "NA1"))
                .thenReturn(Optional.of("puuid"));
        when(refreshQueuePublisher.isConfigured()).thenReturn(true);
        when(dynamoDbService.getBackfillState("puuid", "HISTORY")).thenReturn(Optional.of(Map.of(
                "status", "STALLED", "refreshing", false, "nextPage", 16L)));
        when(dynamoDbService.tryQueueBackfill("puuid", "HISTORY")).thenReturn(true);
        ValorantService service = new ValorantService(
                matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);

        Map<String, Object> response = service.refreshMatches("na", "Player", "NA1");

        assertEquals(202, response.get("status"));
        verify(refreshQueuePublisher).enqueueLowPriority(argThat((RefreshJob job) ->
                "HISTORY".equals(job.kind()) && job.page() == 16));
        verifyNoInteractions(matchDataService);
    }

    @Test
    void actBackfillIsNotQueuedWhileFullHistoryIsActive() {
        when(playerCacheService.getPuuidByNameTag("Player", "NA1"))
                .thenReturn(Optional.of("puuid"));
        when(refreshQueuePublisher.isConfigured()).thenReturn(true);
        when(dynamoDbService.getBackfillState("puuid", "HISTORY")).thenReturn(Optional.of(Map.of(
                "status", "RUNNING", "refreshing", true, "nextPage", 4L)));
        ValorantService service = new ValorantService(
                matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);

        Map<String, Object> response = service.refreshActMatches(
                "na", "Player", "NA1", "season-1");

        assertEquals(202, response.get("status"));
        verify(refreshQueuePublisher, org.mockito.Mockito.never()).enqueue(any());
    }

    @Test
    void invalidAccountReturnsPlayerNotFoundWhenHenrikResponseIsNull() {
        when(playerCacheService.getPuuidByNameTag("mentally chill", "lol"))
                .thenReturn(Optional.empty());
        ValorantService service = new ValorantService(
                matchDataService,
                playerStatsService,
                playerCacheService,
                apiClient,
                dynamoDbService,
                apiRequestQueue,
                refreshQueuePublisher);

        Object response = service.getUnifiedMatches(
                "na", "mentally chill", "lol", 10, null, "all", "competitive");

        Map<?, ?> error = assertInstanceOf(Map.class, response);
        assertEquals(404, error.get("status"));
        assertEquals("Player not found", error.get("error"));
        verifyNoInteractions(matchDataService);
    }

    @Test
    void currentPromotionRaisesPeakAboveLaggingHighestRank() {
        Map<String, Object> data = new java.util.HashMap<>();
        data.put("highest_rank", Map.of(
                "tier", 26,
                "patched_tier", "Immortal 3",
                "season", "e11a4"));
        data.put("current_data", Map.of(
                "currenttier", 27,
                "currenttierpatched", "Radiant"));
        data.put("by_season", Map.of());
        Map<String, Object> response = new java.util.HashMap<>(Map.of("status", 200, "data", data));
        when(apiRequestQueue.<Map<String, Object>>execute(anyString(), any())).thenReturn(response);
        ValorantService service = new ValorantService(
                matchDataService,
                playerStatsService,
                playerCacheService,
                apiClient,
                dynamoDbService,
                apiRequestQueue,
                refreshQueuePublisher);

        Map<String, Object> result = service.getPlayerMMR("na", "Rages", "1337", "all");

        Map<?, ?> resultData = (Map<?, ?>) result.get("data");
        Map<?, ?> highestRank = (Map<?, ?>) resultData.get("highest_rank");
        assertEquals(27, highestRank.get("tier"));
        assertEquals("Radiant", highestRank.get("patched_tier"));
    }

    @Test
    void historicalRadiantNameBeatsLargerOldOrCurrentNumericTier() {
        Map<String, Object> data = new java.util.HashMap<>();
        data.put("highest_rank", Map.of("tier", 24, "patched_tier", "Radiant", "season", "e1a1", "old", true));
        data.put("current_data", Map.of("currenttier", 26, "currenttierpatched", "Immortal 3"));
        data.put("by_season", Map.of(
                "e1a1", Map.of("final_rank", 18, "final_rank_patched", "Diamond 1", "old", true),
                "e1a2", Map.of("error", "No data available")));
        Map<String, Object> response = new java.util.HashMap<>(Map.of("status", 200, "data", data));
        when(apiRequestQueue.<Map<String, Object>>execute(anyString(), any())).thenReturn(response);
        ValorantService service = new ValorantService(
                matchDataService, playerStatsService, playerCacheService, apiClient,
                dynamoDbService, apiRequestQueue, refreshQueuePublisher);

        Map<String, Object> result = service.getPlayerMMR("na", "Rages", "1337", "all");

        Map<?, ?> highestRank = (Map<?, ?>) ((Map<?, ?>) result.get("data")).get("highest_rank");
        assertEquals(27, highestRank.get("tier"));
        assertEquals("Radiant", highestRank.get("patched_tier"));
        assertEquals("e1a1", highestRank.get("season"));
    }
}
