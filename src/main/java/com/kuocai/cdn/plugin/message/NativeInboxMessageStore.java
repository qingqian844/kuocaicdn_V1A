package com.kuocai.cdn.plugin.message;

import com.alibaba.fastjson.*;
import com.alibaba.fastjson.parser.Feature;
import com.alibaba.fastjson.serializer.SerializerFeature;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StreamUtils;
import javax.annotation.PostConstruct;
import java.io.InputStream;
import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Supplier;

/** Native SQL metadata only. The persistent gate covers every MessageService writer,
 * including late smaller-ID creates and disabled->enabled transitions. No plugin state or I/O. */
@Service
public class NativeInboxMessageStore {
    final JdbcTemplate jdbc;final Environment env;private final TransactionTemplate tx;
    public NativeInboxMessageStore(JdbcTemplate jdbc,Environment env,PlatformTransactionManager manager){this.jdbc=jdbc;this.env=env;tx=new TransactionTemplate(manager);tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);tx.setTimeout(15);}
    @PostConstruct public void initialize(){createSchema();}
    public void createSchema(){for(String name:Arrays.asList("native-inbox-v1.sql","native-inbox-v2.sql"))try(InputStream in=new ClassPathResource("plugin/message/"+name).getInputStream()){String sql=StreamUtils.copyToString(in,StandardCharsets.UTF_8);for(String statement:sql.split(";"))if(!statement.trim().isEmpty())jdbc.execute(statement);}catch(java.io.IOException unavailable){throw error("INBOX_SCHEMA_UNAVAILABLE",503);}}
    public <T>T transaction(Supplier<T> work){return tx.execute(status->{lockGate();return work.get();});}
    public void lockGate(){if(!TransactionSynchronizationManager.isActualTransactionActive())throw error("INBOX_TRANSACTION_REQUIRED",503);List<Integer> gate=jdbc.queryForList("SELECT id FROM kc_plugin_message_gate WHERE id=1 FOR UPDATE",Integer.class);if(gate.size()!=1)throw error("INBOX_SCHEMA_UNAVAILABLE",503);}
    public long mailbox(long actor){jdbc.update("INSERT IGNORE INTO kc_plugin_message_mailbox(actor_id,revision) VALUES(?,0)",actor);Long value=jdbc.queryForObject("SELECT revision FROM kc_plugin_message_mailbox WHERE actor_id=? FOR UPDATE",Long.class,actor);if(value==null||value<0)throw error("INBOX_SOURCE_INVALID",502);return value;}
    public void advance(Collection<Long> recipients){TreeSet<Long> sorted=new TreeSet<>();for(Long id:recipients)if(id!=null&&id>0)sorted.add(id);for(Long actor:sorted){long before=mailbox(actor);if(before==Long.MAX_VALUE)throw error("INBOX_REVISION_EXHAUSTED",503);if(jdbc.update("UPDATE kc_plugin_message_mailbox SET revision=? WHERE actor_id=? AND revision=?",before+1,actor,before)!=1)throw error("INBOX_VERSION_CONFLICT",409);}}
    // Bind operation IDs as bytes on every read and write of both VARBINARY ledgers.
    // No text collation, connection charset conversion or case folding participates in identity.
    public void rejectBatchIdentity(String site,long actor,String operation){Integer n=jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_command WHERE site_id=? AND actor_id=? AND operation_id=?",Integer.class,site,actor,operation.getBytes(StandardCharsets.UTF_8));if(n==null||n!=0)throw error("IDEMPOTENCY_CONFLICT",409);}
    JSONObject prior(String site,long actor,String operation,String action,JSONObject input){byte[] identity=operation.getBytes(StandardCharsets.UTF_8);Integer legacy=jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_receipt WHERE site_id=? AND actor_id=? AND operation_id=?",Integer.class,site,actor,identity);if(legacy==null||legacy!=0)throw error("IDEMPOTENCY_CONFLICT",409);List<Map<String,Object>> rows=jdbc.queryForList("SELECT action,request_hash,result_json FROM kc_plugin_message_command WHERE site_id=? AND actor_id=? AND operation_id=?",site,actor,identity);if(rows.isEmpty())return null;Map<String,Object> row=rows.get(0);if(!action.equals(value(row,"action"))||!digest(input).equals(value(row,"request_hash")))throw error("IDEMPOTENCY_CONFLICT",409);return JSON.parseObject(String.valueOf(value(row,"result_json")),Feature.OrderedField);}
    JSONObject save(String site,long actor,String operation,String action,JSONObject input,JSONObject result,long now){String wire=JSON.toJSONString(result,SerializerFeature.WriteMapNullValue);if(wire.getBytes(StandardCharsets.UTF_8).length>16384)throw error("INBOX_SOURCE_LIMIT",413);jdbc.update("INSERT INTO kc_plugin_message_command(site_id,actor_id,operation_id,action,request_hash,result_json,created_at) VALUES(?,?,?,?,?,?,?)",site,actor,operation.getBytes(StandardCharsets.UTF_8),action,digest(input),wire,now);return JSON.parseObject(wire,Feature.OrderedField);}
    String site(){try{String site=IDN.toASCII(env.getProperty("plugin-platform.site-host","")).toLowerCase(Locale.ROOT);if(site.isEmpty()||site.length()>253||!site.matches("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?"))throw new IllegalArgumentException();return site;}catch(Exception invalid){throw error("INBOX_CONFIG_INVALID",503);}}
    static String digest(JSONObject input){return hash(JSON.toJSONString(sorted(input)));}
    private static Object sorted(Object input){if(input instanceof Map){Map<String,Object> out=new TreeMap<>();for(Map.Entry<?,?> e:((Map<?,?>)input).entrySet())out.put(String.valueOf(e.getKey()),sorted(e.getValue()));return out;}if(input instanceof List){List<Object> out=new ArrayList<>();for(Object value:(List<?>)input)out.add(sorted(value));return out;}return input;}
    static String hash(String text){try{StringBuilder out=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)))out.append(String.format("%02x",b&255));return out.toString();}catch(Exception unavailable){throw new IllegalStateException(unavailable);}}
    static Object value(Map<String,Object> row,String key){return row.containsKey(key)?row.get(key):row.get(key.toUpperCase(Locale.ROOT));}
    static NativeInboxException error(String code,int status){return new NativeInboxException(code,"消息操作未通过当前归属、版本或事务核验，请重新读取原消息",status);}
}
