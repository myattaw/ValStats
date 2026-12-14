package com.valstats.controller;

import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.valstats.lambda.ValStatsApiLambdaFunction;
import com.valstats.service.ValorantService;
import io.micronaut.context.ApplicationContext;
import io.micronaut.test.annotation.MockBean;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

@MicronautTest
class CachedMatchDetailsControllerTest {
    @Inject ApplicationContext applicationContext;
    @Inject ValorantService service;
    @Inject @io.micronaut.http.client.annotation.Client("/")
    io.micronaut.http.client.HttpClient client;

    @MockBean(ValorantService.class)
    ValorantService service() { return mock(ValorantService.class); }

    @Test
    void localHttpAlsoPassesAllTwentyCommaSeparatedIdsToTheCache() {
        var ids = IntStream.range(0, 20).mapToObj(i -> "match-" + i).toList();
        when(service.getCachedMatchDetails(anyList())).thenReturn(Map.of("status", 200, "data", Map.of()));
        client.toBlocking().exchange("/api/valorant/matches/cached-details?ids=" + String.join("%2C", ids));
        verify(service).getCachedMatchDetails(ids);
    }

    @Test
    void payloadV2PassesAllTwentyCommaSeparatedIdsToTheCache() {
        var ids = IntStream.range(0, 20).mapToObj(i -> "match-" + i).toList();
        when(service.getCachedMatchDetails(anyList())).thenReturn(Map.of("status", 200, "data", Map.of()));
        String path = "/api/valorant/matches/cached-details";
        var event = new APIGatewayV2HTTPEvent();
        event.setVersion("2.0");
        event.setRouteKey("$default");
        event.setRawPath(path);
        event.setRawQueryString("ids=" + String.join("%2C", ids));
        event.setQueryStringParameters(Map.of("ids", String.join(",", ids)));
        event.setHeaders(Map.of("host", "localhost"));
        var http = new APIGatewayV2HTTPEvent.RequestContext.Http();
        http.setMethod("GET");
        http.setPath(path);
        http.setSourceIp("127.0.0.1");
        var context = new APIGatewayV2HTTPEvent.RequestContext();
        context.setHttp(http);
        event.setRequestContext(context);
        var response = new ValStatsApiLambdaFunction(applicationContext).handleRequest(event, null);
        assertEquals(200, response.getStatusCode());
        verify(service).getCachedMatchDetails(ids);
    }
}
