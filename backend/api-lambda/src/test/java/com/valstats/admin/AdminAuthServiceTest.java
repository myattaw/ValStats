package com.valstats.admin;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;

import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminAuthServiceTest {
    @Test
    void sendsHashedCodeAndExchangesItForHashedSession() {
        DynamoDbClient dynamo = mock(DynamoDbClient.class);
        SesV2Client ses = mock(SesV2Client.class);
        AdminAuthConfiguration config = new AdminAuthConfiguration();
        config.setEmail("admin@example.com");
        config.setFromEmail("sender@example.com");
        AdminAuthService service = new AdminAuthService(dynamo, ses, config, "test-table");

        when(dynamo.getItem(any(GetItemRequest.class)))
                .thenReturn(GetItemResponse.builder().build());
        assertEquals(AdminAuthService.RequestResult.SENT, service.requestCode("admin@example.com"));

        ArgumentCaptor<PutItemRequest> putCaptor = ArgumentCaptor.forClass(PutItemRequest.class);
        verify(dynamo).putItem(putCaptor.capture());
        var codeItem = putCaptor.getValue().item();
        assertFalse(codeItem.containsKey("code"));
        assertNotNull(codeItem.get("codeHash"));
        assertNotNull(codeItem.get("expiresAt"));

        ArgumentCaptor<SendEmailRequest> emailCaptor = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(ses).sendEmail(emailCaptor.capture());
        String body = emailCaptor.getValue().content().simple().body().text().data();
        var matcher = Pattern.compile("\\b(\\d{6})\\b").matcher(body);
        assertFalse(!matcher.find());

        when(dynamo.getItem(any(GetItemRequest.class)))
                .thenReturn(GetItemResponse.builder().item(codeItem).build());
        String sessionToken = service.verifyCode(matcher.group(1));
        assertNotNull(sessionToken);

        verify(dynamo, times(2)).putItem(putCaptor.capture());
        List<PutItemRequest> writes = putCaptor.getAllValues();
        var sessionItem = writes.get(writes.size() - 1).item();
        assertFalse(sessionItem.values().stream().anyMatch(value -> sessionToken.equals(value.s())));
        assertNotNull(sessionItem.get("expiresAt"));
    }
}
