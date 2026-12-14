package com.kuocai.cdn.service;

import com.mongodb.MongoClientSettings;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.MongoExceptionTranslator;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.WriteConcernResolver;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Actual Spring Data 3.4 MongoTemplate configuration resolution; all driver transports are local mocks. */
class NativeBillingMongoConcernTest {
    MongoTemplate template;MongoCollection<Document> collection;
    @BeforeEach @SuppressWarnings("unchecked") void setup(){
        MongoDatabaseFactory factory=mock(MongoDatabaseFactory.class);MongoDatabase database=mock(MongoDatabase.class);collection=mock(MongoCollection.class);
        when(factory.getExceptionTranslator()).thenReturn(new MongoExceptionTranslator());
        when(factory.getMongoDatabase()).thenReturn(database);
        when(factory.getCodecRegistry()).thenReturn(MongoClientSettings.getDefaultCodecRegistry());
        when(database.getCodecRegistry()).thenReturn(MongoClientSettings.getDefaultCodecRegistry());
        when(database.getCollection(anyString(),eq(Document.class))).thenReturn(collection);
        when(collection.getWriteConcern()).thenReturn(WriteConcern.ACKNOWLEDGED);
        template=new MongoTemplate(factory);
    }
    @Test void defaultResolverInheritsActualAcknowledgedCollectionWithoutIssuingWrite(){
        assertDoesNotThrow(()->NativeBillingExecutionReceiptService.requireAcknowledgedMongo(template,"flow_billing_logic","flow_billing_carry"));
        verify(collection,times(2)).getWriteConcern();verifyNoMoreInteractions(collection);
    }
    @Test void globalUnacknowledgedConcernOverridesAcknowledgedCollectionAndIsRejected(){
        template.setWriteConcern(WriteConcern.UNACKNOWLEDGED);
        IllegalStateException failure=assertThrows(IllegalStateException.class,()->NativeBillingExecutionReceiptService.requireAcknowledgedMongo(template,"flow_billing_logic"));
        assertEquals("NATIVE_MONGO_ACKNOWLEDGED_WRITE_CONCERN_REQUIRED",failure.getMessage());
        assertEquals(WriteConcern.UNACKNOWLEDGED,org.springframework.test.util.ReflectionTestUtils.getField(template,"writeConcern"));
        verifyNoInteractions(collection);
    }
    @Test void inheritedUnacknowledgedConcernFailsButExplicitAcknowledgedDefaultSucceeds(){
        when(collection.getWriteConcern()).thenReturn(WriteConcern.UNACKNOWLEDGED);
        assertThrows(IllegalStateException.class,()->NativeBillingExecutionReceiptService.requireAcknowledgedMongo(template,"flow_billing_logic"));
        template.setWriteConcern(WriteConcern.ACKNOWLEDGED);
        assertDoesNotThrow(()->NativeBillingExecutionReceiptService.requireAcknowledgedMongo(template,"flow_billing_logic"));
        assertEquals(WriteConcern.UNACKNOWLEDGED,collection.getWriteConcern());
    }
    @Test void customResolverCannotBecomeAnAcknowledgementByReturningAnOptimisticDefault(){
        WriteConcernResolver custom=mock(WriteConcernResolver.class);when(custom.resolve(any())).thenReturn(WriteConcern.ACKNOWLEDGED);template.setWriteConcernResolver(custom);
        IllegalStateException failure=assertThrows(IllegalStateException.class,()->NativeBillingExecutionReceiptService.requireAcknowledgedMongo(template,"flow_billing_logic"));
        assertEquals("NATIVE_MONGO_WRITE_CONCERN_RESOLVER_UNPROVEN",failure.getMessage());verifyNoInteractions(custom,collection);
    }
}
