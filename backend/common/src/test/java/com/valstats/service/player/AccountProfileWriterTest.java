package com.valstats.service.player;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AccountProfileWriterTest {

    private final DynamoDbClient ddb = mock(DynamoDbClient.class);
    private final AccountProfileWriter writer = new AccountProfileWriter(ddb);

    private void previousName(String name, String tag) {
        when(ddb.updateItem(any(UpdateItemRequest.class))).thenReturn(UpdateItemResponse.builder()
                .attributes(Map.of("name", AttributeValue.fromS(name), "tag", AttributeValue.fromS(tag)))
                .build());
    }

    @Test
    void renameReleasesOldLookupOnlyWhileItStillPointsAtThisPlayer() {
        previousName("OldName", "NA1");

        assertTrue(writer.moveIdentity("player-a", "NewName", "NA1", "na", 1_000, true));

        ArgumentCaptor<DeleteItemRequest> delete = ArgumentCaptor.forClass(DeleteItemRequest.class);
        verify(ddb).deleteItem(delete.capture());
        assertEquals("LOOKUP#oldname#na1", delete.getValue().key().get("PK").s());
        assertEquals("puuid = :puuid", delete.getValue().conditionExpression());
        assertEquals("player-a", delete.getValue().expressionAttributeValues().get(":puuid").s());

        ArgumentCaptor<PutItemRequest> put = ArgumentCaptor.forClass(PutItemRequest.class);
        verify(ddb).putItem(put.capture());
        assertEquals("LOOKUP#newname#na1", put.getValue().item().get("PK").s());
        assertEquals("player-a", put.getValue().item().get("puuid").s());
    }

    @Test
    void capitalisationChangeKeepsTheSameLookup() {
        previousName("rages", "1337");

        writer.moveIdentity("player-a", "Rages", "1337", "na", 1_000, true);

        verify(ddb, never()).deleteItem(any(DeleteItemRequest.class));
    }

    @Test
    void oldMatchObservationCannotRollBackANewerName() {
        when(ddb.updateItem(any(UpdateItemRequest.class)))
                .thenThrow(ConditionalCheckFailedException.builder().message("newer").build());

        assertFalse(writer.moveIdentity("player-a", "OldName", "NA1", "na", 500, false));

        ArgumentCaptor<UpdateItemRequest> update = ArgumentCaptor.forClass(UpdateItemRequest.class);
        verify(ddb).updateItem(update.capture());
        assertTrue(update.getValue().conditionExpression().contains("identityObservedAt < :seen"));
        verify(ddb, never()).putItem(any(PutItemRequest.class));
        verify(ddb, never()).deleteItem(any(DeleteItemRequest.class));
    }

    @Test
    void lookupClaimRefusesToHandANameBackToAnOlderOwner() {
        previousName("Name", "NA1");
        when(ddb.putItem(any(PutItemRequest.class)))
                .thenThrow(ConditionalCheckFailedException.builder().message("newer owner").build());

        // Must not throw: the newer owner simply keeps the name.
        assertTrue(writer.moveIdentity("player-a", "Name", "NA1", "na", 500, false));

        ArgumentCaptor<PutItemRequest> put = ArgumentCaptor.forClass(PutItemRequest.class);
        verify(ddb).putItem(put.capture());
        assertTrue(put.getValue().conditionExpression().contains("observedAt <= :seen"));
    }
}
