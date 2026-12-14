package com.valstats.lambda;

import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ValStatsApiLambdaFunctionTest {
    @Test
    void movesSetCookieHeaderToPayloadV2Cookies() {
        APIGatewayV2HTTPResponse response = new APIGatewayV2HTTPResponse();
        response.setHeaders(Map.of("Location", "/admin", "Set-Cookie", "fallback=ignored"));
        response.setMultiValueHeaders(Map.of(
                "set-cookie", List.of("valstats_admin=token; Path=/; Secure; HttpOnly"),
                "X-Test", List.of("value")));

        APIGatewayV2HTTPResponse normalized = ValStatsApiLambdaFunction.normalizeResponseCookies(response);

        assertEquals(List.of("valstats_admin=token; Path=/; Secure; HttpOnly"), normalized.getCookies());
        assertEquals("/admin", normalized.getHeaders().get("Location"));
        assertEquals(List.of("value"), normalized.getMultiValueHeaders().get("X-Test"));
        assertFalse(normalized.getHeaders().keySet().stream().anyMatch("set-cookie"::equalsIgnoreCase));
        assertFalse(normalized.getMultiValueHeaders().keySet().stream().anyMatch("set-cookie"::equalsIgnoreCase));
    }

    @Test
    void movesPayloadV2CookiesToRequestHeader() {
        APIGatewayV2HTTPEvent event = new APIGatewayV2HTTPEvent();
        event.setHeaders(Map.of("Accept", "text/html"));
        event.setCookies(List.of("valstats_admin=token", "preference=compact"));

        APIGatewayV2HTTPEvent normalized = ValStatsApiLambdaFunction.normalizeRequestCookies(event);

        assertEquals("valstats_admin=token; preference=compact", normalized.getHeaders().get("Cookie"));
        assertEquals("text/html", normalized.getHeaders().get("Accept"));
    }
}
