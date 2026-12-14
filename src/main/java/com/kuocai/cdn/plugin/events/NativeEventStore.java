package com.kuocai.cdn.plugin.events;

import com.alibaba.fastjson.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import javax.annotation.PostConstruct;
import java.net.IDN;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.LongSupplier;

/** Source records and events use the exact business datasource and REQUIRED transaction. */
@Component
@ConditionalOnProperty(name="plugin-platform.native-events-enabled",havingValue="true")
public class NativeEventStore {
    public static final String CREATED="cdn.domain.created.v1", CHANGED="cdn.domain.config.changed.v1";
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private final JdbcTemplate jdbc;
    private final String site;
    private final LongSupplier clock;
    @Autowired public NativeEventStore(JdbcTemplate jdbc,Environment environment){this(jdbc,environment.getRequiredProperty("plugin-platform.site-host"),System::currentTimeMillis);}
    NativeEventStore(JdbcTemplate jdbc,String site,LongSupplier clock){
        this.jdbc=jdbc;this.site=IDN.toASCII(site).toLowerCase(Locale.ROOT);this.clock=clock;
        if(!this.site.matches("[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?"))throw new IllegalArgumentException("Invalid native event site");
    }
    @PostConstruct public void initialize(){new ResourceDatabasePopulator(new ClassPathResource("plugin/events/native-events-v1.sql")).execute(Objects.requireNonNull(jdbc.getDataSource()));}
    private void transactionRequired(){if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Native event writes require original business transaction");}
    public void pending(long domainId,String topic,String actor,String owner,JSONObject details,String bindingKey){
        transactionRequired();if(domainId<1||!Arrays.asList(CREATED,CHANGED).contains(topic)||actor==null||owner==null||!actor.matches("[0-9]{1,20}")||!owner.matches("[0-9]{1,20}"))throw new IllegalArgumentException("Invalid native event source");
        if(details==null||(CREATED.equals(topic)&&!details.isEmpty())||(CHANGED.equals(topic)&&(!details.keySet().equals(new HashSet<>(Arrays.asList("action","status")))||!"origin.range.set".equals(details.getString("action"))||!Arrays.asList("on","off").contains(details.getString("status")))))throw new IllegalArgumentException("Invalid finite native event details");
        if(bindingKey==null||!bindingKey.matches("[a-f0-9]{64}"))throw new IllegalArgumentException("Native event requires original binding fingerprint");
        long now=clock.getAsLong();jdbc.update("INSERT INTO plugin_native_event_pending(domain_id,topic,operation_id,actor_id,owner_id,detail_json,created_at,deadline_at,binding_key) VALUES(?,?,?,?,?,?,?,?,?)",domainId,topic,"nativeop_"+UUID.randomUUID(),actor,owner,details.toJSONString(),now,now+86400000L,bindingKey);
    }
    public boolean hasPending(long domainId,String topic){return !jdbc.queryForList("SELECT domain_id FROM plugin_native_event_pending WHERE domain_id=? AND topic=?",domainId,topic).isEmpty();}
    public void lockDomain(long id){jdbc.queryForObject("SELECT id FROM cdn_domain WHERE id=? FOR UPDATE",Long.class,id);}
    public List<Map<String,Object>> pending(long domainId){return jdbc.queryForList("SELECT * FROM plugin_native_event_pending WHERE domain_id=? AND state IN ('PENDING','CHECKING') AND deadline_at>=? AND confirm_attempts<120 ORDER BY created_at,topic FOR UPDATE",domainId,clock.getAsLong());}
    public Map<String,Object> claimPending(){
        transactionRequired();long now=clock.getAsLong();
        jdbc.update("UPDATE plugin_native_event_pending SET state='DEAD_LETTER',fence=fence+1,last_error='READINESS_EXPIRED' WHERE state IN ('PENDING','CHECKING') AND lease_until<=? AND (deadline_at<? OR confirm_attempts>=120)",now,now);
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM plugin_native_event_pending WHERE (state='PENDING' AND next_check_at<=?) OR (state='CHECKING' AND lease_until<=?) ORDER BY created_at,domain_id,topic LIMIT 1 FOR UPDATE",now,now);
        if(rows.isEmpty())return null;Map<String,Object> row=rows.get(0);jdbc.update("UPDATE plugin_native_event_pending SET state='CHECKING',confirm_attempts=confirm_attempts+1,fence=fence+1,lease_until=? WHERE domain_id=? AND topic=?",now+120000,row.get("domain_id"),row.get("topic"));return jdbc.queryForMap("SELECT * FROM plugin_native_event_pending WHERE domain_id=? AND topic=?",row.get("domain_id"),row.get("topic"));
    }
    public boolean ownsPending(Map<String,Object> row){return !jdbc.queryForList("SELECT domain_id FROM plugin_native_event_pending WHERE domain_id=? AND topic=? AND fence=? AND state='CHECKING' AND lease_until>? FOR UPDATE",row.get("domain_id"),row.get("topic"),row.get("fence"),clock.getAsLong()).isEmpty();}
    public boolean deferPending(Map<String,Object> row,String code){return jdbc.update("UPDATE plugin_native_event_pending SET state='PENDING',lease_until=0,next_check_at=?,last_error=? WHERE domain_id=? AND topic=? AND fence=? AND state='CHECKING' AND lease_until>?",clock.getAsLong()+30000,code,row.get("domain_id"),row.get("topic"),row.get("fence"),clock.getAsLong())==1;}
    public boolean replayPending(long domainId,String topic){return jdbc.update("UPDATE plugin_native_event_pending SET state='PENDING',confirm_attempts=0,fence=fence+1,lease_until=0,next_check_at=?,last_error=NULL,deadline_at=? WHERE domain_id=? AND topic=? AND state='DEAD_LETTER'",clock.getAsLong(),clock.getAsLong()+86400000L,domainId,topic)==1;}
    public void ready(Map<String,Object> pending){
        transactionRequired();long id=((Number)pending.get("domain_id")).longValue();
        List<Long> version=jdbc.queryForList("SELECT resource_version FROM plugin_native_event_version WHERE domain_id=? FOR UPDATE",Long.class,id);
        long next=version.isEmpty()?1:version.get(0)+1;
        if(version.isEmpty())jdbc.update("INSERT INTO plugin_native_event_version VALUES(?,?)",id,next);else jdbc.update("UPDATE plugin_native_event_version SET resource_version=? WHERE domain_id=?",next,id);
        long now=clock.getAsLong();String eventId="native_"+UUID.randomUUID();JSONObject event=new JSONObject(true),resource=new JSONObject(true),detail=JSONObject.parseObject((String)pending.get("detail_json"));
        resource.put("type","cdn.domain");resource.put("id",String.valueOf(id));resource.put("ownerActorId",pending.get("owner_id"));detail.put("state","READY");
        event.put("schemaVersion","1");event.put("eventId",eventId);event.put("topic",pending.get("topic"));event.put("siteId",site);event.put("actorId",pending.get("actor_id"));event.put("resource",resource);event.put("resourceVersion",next);event.put("occurredAt",TIME.format(Instant.ofEpochMilli(now)));event.put("operationId",pending.get("operation_id"));event.put("data",detail);
        jdbc.update("INSERT INTO plugin_native_event_outbox VALUES(?,?,'PENDING',0,0,0,?,?,NULL)",eventId,event.toJSONString(),now,now);
        jdbc.update("DELETE FROM plugin_native_event_pending WHERE domain_id=? AND topic=?",id,pending.get("topic"));
    }
    public Map<String,Object> claim(long leaseMillis,int maxAttempts){
        transactionRequired();long now=clock.getAsLong();
        jdbc.update("UPDATE plugin_native_event_outbox SET state='DEAD_LETTER',fence=fence+1,last_error='ATTEMPTS_EXHAUSTED' WHERE attempts>=? AND lease_until<=? AND state IN ('PENDING','RETRY','EXECUTING')",maxAttempts,now);
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM plugin_native_event_outbox WHERE attempts<? AND ((state IN ('PENDING','RETRY') AND available_at<=?) OR (state='EXECUTING' AND lease_until<=?)) ORDER BY created_at,event_id LIMIT 1 FOR UPDATE",maxAttempts,now,now);
        if(rows.isEmpty())return null;Map<String,Object> row=rows.get(0);long fence=((Number)row.get("fence")).longValue()+1;
        jdbc.update("UPDATE plugin_native_event_outbox SET state='EXECUTING',attempts=attempts+1,fence=?,lease_until=? WHERE event_id=?",fence,now+leaseMillis,row.get("event_id"));
        return jdbc.queryForMap("SELECT * FROM plugin_native_event_outbox WHERE event_id=?",row.get("event_id"));
    }
    public boolean ack(Map<String,Object> row){return jdbc.update("UPDATE plugin_native_event_outbox SET state='ACKED',lease_until=0,last_error=NULL WHERE event_id=? AND fence=? AND state='EXECUTING' AND lease_until>?",row.get("event_id"),row.get("fence"),clock.getAsLong())==1;}
    public boolean fail(Map<String,Object> row,String code,boolean permanent,int maxAttempts){
        long now=clock.getAsLong();int attempts=((Number)row.get("attempts")).intValue();String state=permanent||attempts>=maxAttempts?"DEAD_LETTER":"RETRY";
        return jdbc.update("UPDATE plugin_native_event_outbox SET state=?,last_error=?,available_at=?,lease_until=0 WHERE event_id=? AND fence=? AND state='EXECUTING' AND lease_until>?",state,code,now+Math.min(60000,1000L*(1L<<Math.min(attempts,6))),row.get("event_id"),row.get("fence"),now)==1;
    }
    /** Trusted operator only; no plugin capability or public replay route is provided. Same eventId survives replay. */
    public boolean replay(String eventId){return jdbc.update("UPDATE plugin_native_event_outbox SET state='PENDING',attempts=0,fence=fence+1,lease_until=0,available_at=?,last_error=NULL WHERE event_id=? AND state='DEAD_LETTER'",clock.getAsLong(),eventId)==1;}
}
