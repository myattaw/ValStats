package com.valstats.service.player;

import com.valstats.service.DynamoDbService;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class PlayerStatsServiceTest {

    @Test
    void overallStatsReadThePrecomputedTotalRow() {
        DynamoDbService dynamo = mock(DynamoDbService.class);
        when(dynamo.getPlayerTotalStats("puuid")).thenReturn(Map.of(
                "matches_played", 10L,
                "total_kills", 20L,
                "total_deaths", 10L,
                "total_rounds", 100L,
                "total_damage", 15000L));

        Map<String, Object> response = new PlayerStatsService(dynamo).getOverallStats("puuid");

        Map<?, ?> data = (Map<?, ?>) response.get("data");
        assertEquals(10L, data.get("matches_played"));
        assertEquals(2.0, data.get("kd_ratio"));
        assertEquals(150.0, data.get("adr"));
        verify(dynamo).getPlayerTotalStats("puuid");
        verifyNoMoreInteractions(dynamo);
    }
}
