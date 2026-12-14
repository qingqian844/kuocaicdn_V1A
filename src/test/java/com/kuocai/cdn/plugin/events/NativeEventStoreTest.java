package com.kuocai.cdn.plugin.events;

import com.alibaba.fastjson.JSONObject;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class NativeEventStoreTest {
    JdbcTemplate jdbc;NativeEventStore store;TransactionTemplate tx;AtomicLong now;
    @BeforeEach void setup(){JdbcDataSource source=new JdbcDataSource();source.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");jdbc=new JdbcTemplate(source);tx=new TransactionTemplate(new DataSourceTransactionManager(source));now=new AtomicLong(1792310400000L);store=new NativeEventStore(jdbc,"site.example",now::get);store.initialize();jdbc.execute("CREATE TABLE cdn_domain(id BIGINT PRIMARY KEY, domain_status VARCHAR(32))");}
    private String createEvent(){return tx.execute(status->{jdbc.update("INSERT INTO cdn_domain VALUES(42,'online')");store.pending(42,NativeEventStore.CREATED,"9","2",new JSONObject(),"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");store.ready(store.pending(42).get(0));return jdbc.queryForObject("SELECT event_id FROM plugin_native_event_outbox",String.class);});}
    @Test void sourceRollbackErasesDomainPendingVersionAndOutbox(){
        assertThrows(IllegalStateException.class,()->tx.execute(status->{jdbc.update("INSERT INTO cdn_domain VALUES(42,'online')");store.pending(42,NativeEventStore.CREATED,"1","2",new JSONObject(),"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");store.ready(store.pending(42).get(0));throw new IllegalStateException("source transaction aborted");}));
        for(String table:Arrays.asList("cdn_domain","plugin_native_event_pending","plugin_native_event_version","plugin_native_event_outbox"))assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM "+table,Integer.class));
        assertThrows(IllegalStateException.class,()->store.pending(42,NativeEventStore.CREATED,"1","2",new JSONObject(),"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"));
    }
    @Test void pendingIsNotAnEventAndReadyEnvelopeContainsOnlyFiniteFacts(){
        tx.execute(status->{jdbc.update("INSERT INTO cdn_domain VALUES(42,'configuring')");store.pending(42,NativeEventStore.CREATED,"9","2",new JSONObject(),"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");return null;});assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM plugin_native_event_outbox",Integer.class));
        tx.execute(status->{jdbc.update("UPDATE cdn_domain SET domain_status='online' WHERE id=42");store.ready(store.pending(42).get(0));return null;});JSONObject e=JSONObject.parseObject(jdbc.queryForObject("SELECT envelope_json FROM plugin_native_event_outbox",String.class));assertEquals("READY",e.getJSONObject("data").getString("state"));assertEquals("2",e.getJSONObject("resource").getString("ownerActorId"));assertEquals("9",e.getString("actorId"));assertEquals(1,e.getLongValue("resourceVersion"));assertTrue(e.getString("occurredAt").matches(".*\\.000Z"));
    }
    @Test void crashLeaseReclaimFencesStaleAckAndRetryBecomesDeadLetter(){
        String id=createEvent();Map<String,Object> one=tx.execute(status->store.claim(1000,3));assertNull(tx.execute(status->store.claim(1000,3)));now.addAndGet(1001);Map<String,Object> two=tx.execute(status->store.claim(1000,3));assertFalse(store.ack(one));assertTrue(store.fail(two,"UNAVAILABLE",false,3));now.addAndGet(5000);Map<String,Object> three=tx.execute(status->store.claim(1000,3));assertTrue(store.fail(three,"UNAVAILABLE",false,3));assertEquals("DEAD_LETTER",jdbc.queryForObject("SELECT state FROM plugin_native_event_outbox",String.class));
        assertTrue(store.replay(id));Map<String,Object> replay=tx.execute(status->store.claim(1000,3));assertEquals(id,replay.get("event_id"));assertTrue(store.ack(replay));assertNull(tx.execute(status->store.claim(1000,3)));
    }
    @Test void expiredLeaseCannotAckOrOverwriteNewOwner(){createEvent();Map<String,Object> row=tx.execute(status->store.claim(1000,3));now.addAndGet(1001);assertFalse(store.ack(row));assertFalse(store.fail(row,"STALE",true,3));assertNotNull(tx.execute(status->store.claim(1000,3)));}
    @Test void relayRejectsRedirectTargetsHostnamesCredentialsAndNonLoopback(){assertEquals("http://127.0.0.1:8092/internal/native-events",NativeEventRelay.endpoint("http://127.0.0.1:8092").toString());for(String value:Arrays.asList("http://localhost:8092","http://192.168.1.1:8092","https://127.0.0.1:8092","http://u:p@127.0.0.1:8092","http://127.0.0.1:8092/api","http://127.0.0.1:8092?x=y"))assertThrows(IllegalArgumentException.class,()->NativeEventRelay.endpoint(value));}
}
