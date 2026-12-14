package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.JSONObject;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import javax.annotation.PostConstruct;
import java.util.*;

/** Native-owned durable account/resource bindings; packages have no database access. */
@Repository
public class ProviderBindingStore {
    private final JdbcTemplate jdbc; private final Environment env;
    public ProviderBindingStore(JdbcTemplate jdbc,Environment env){this.jdbc=jdbc;this.env=env;}
    @PostConstruct public void initialize(){if(!"true".equals(env.getProperty("plugin-platform.dynamic-providers-enabled")))return;createSchema();}
    public void createSchema(){
        com.kuocai.cdn.service.NativeBillingExecutionReceiptService.initializeAdmissionSchema(jdbc);
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_account (id BIGINT PRIMARY KEY, route_id VARCHAR(64) NOT NULL, credential_ref VARCHAR(128) NOT NULL, enabled INTEGER NOT NULL, created_by BIGINT NOT NULL)");
        addOwnedColumn("kc_plugin_provider_account","native_route","VARCHAR(64)");addOwnedColumn("kc_plugin_provider_account","connector_kind","VARCHAR(32)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_user_binding (user_id BIGINT NOT NULL, route_id VARCHAR(64) NOT NULL, account_id BIGINT NOT NULL, PRIMARY KEY(user_id,route_id))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_resource (domain_id BIGINT NOT NULL, user_id BIGINT NOT NULL, route_id VARCHAR(64) NOT NULL, account_id BIGINT NOT NULL, provider_resource_id VARCHAR(256) NOT NULL, revision VARCHAR(128) NOT NULL, state VARCHAR(32) NOT NULL, PRIMARY KEY(domain_id,route_id))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_operation (request_id VARCHAR(64) PRIMARY KEY, route_id VARCHAR(64) NOT NULL, account_id BIGINT NOT NULL, domain_name VARCHAR(253) NOT NULL, operation_name VARCHAR(80) NOT NULL, state VARCHAR(32) NOT NULL, created_at BIGINT NOT NULL, result_json TEXT)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_operation_guard (scope_key VARCHAR(64) PRIMARY KEY, last_request_id VARCHAR(64) NOT NULL, fingerprint VARCHAR(64) NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_cache_anchor (route_id VARCHAR(64) NOT NULL, task_id VARCHAR(256) NOT NULL, domain_id BIGINT NOT NULL, user_id BIGINT NOT NULL, urls_json TEXT NOT NULL, archive_state VARCHAR(32) NOT NULL DEFAULT 'pending', archive_json TEXT, archive_digest VARCHAR(64), archived_at BIGINT, PRIMARY KEY(route_id,task_id))");
        addOwnedColumn("archive_state","VARCHAR(32) NOT NULL DEFAULT 'pending'");addOwnedColumn("archive_json","TEXT");addOwnedColumn("archive_digest","VARCHAR(64)");addOwnedColumn("archived_at","BIGINT");
        addOwnedColumn("native_route","VARCHAR(64)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_dns (domain_id BIGINT NOT NULL, route_id VARCHAR(64) NOT NULL, zone_name VARCHAR(253) NOT NULL, sub_domain VARCHAR(253) NOT NULL, upstream_cname VARCHAR(253) NOT NULL, record_id BIGINT, state VARCHAR(32) NOT NULL, PRIMARY KEY(domain_id,route_id))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_fact (fact_id VARCHAR(64) PRIMARY KEY, scope_id VARCHAR(64) NOT NULL, route_id VARCHAR(64) NOT NULL, account_id BIGINT NOT NULL, domain_id BIGINT NOT NULL, metric VARCHAR(32) NOT NULL, unit_name VARCHAR(16) NOT NULL, period_start BIGINT NOT NULL, period_end BIGINT NOT NULL, observed_at BIGINT NOT NULL, counter_epoch VARCHAR(128) NOT NULL, source_revision VARCHAR(128) NOT NULL, value_num BIGINT NOT NULL, payload_hash VARCHAR(64) NOT NULL, UNIQUE(scope_id,period_start,period_end))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_watermark (scope_id VARCHAR(64) PRIMARY KEY, period_end BIGINT NOT NULL, counter_epoch VARCHAR(128) NOT NULL, counter_value BIGINT NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_retirement (domain_id BIGINT NOT NULL, route_id VARCHAR(64) NOT NULL, domain_json TEXT NOT NULL, requested_at BIGINT NOT NULL, state VARCHAR(32) NOT NULL, reason VARCHAR(256) NOT NULL, PRIMARY KEY(domain_id,route_id))");
        addOwnedColumn("kc_plugin_provider_retirement","retirement_id","VARCHAR(64)");
        addOwnedColumn("kc_plugin_provider_retirement","binding_fingerprint","VARCHAR(64)");
        addOwnedColumn("kc_plugin_provider_retirement","snapshot_json","LONGTEXT");
        addOwnedColumn("kc_plugin_provider_retirement","snapshot_state","VARCHAR(32) NOT NULL DEFAULT 'legacy-unproven'");
        addOwnedColumn("kc_plugin_provider_retirement","settled_through","BIGINT");
        addOwnedColumn("kc_plugin_provider_retirement","source_final_through","BIGINT");
        addOwnedColumn("kc_plugin_provider_retirement","finality_owner","VARCHAR(128)");
        addOwnedColumn("kc_plugin_provider_retirement","finality_epoch","VARCHAR(128)");
        addOwnedColumn("kc_plugin_provider_retirement","version","BIGINT NOT NULL DEFAULT 0");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_plugin_provider_meter_pending (domain_id BIGINT NOT NULL, route_id VARCHAR(64) NOT NULL, projection VARCHAR(64) NOT NULL, period_start BIGINT NOT NULL, period_end BIGINT NOT NULL, state VARCHAR(32) NOT NULL, reason VARCHAR(256) NOT NULL, PRIMARY KEY(domain_id,route_id,projection,period_start,period_end))");
    }
    public JdbcTemplate jdbc(){return jdbc;}
    private void addOwnedColumn(String column,String definition){try{jdbc.queryForList("SELECT "+column+" FROM kc_plugin_provider_cache_anchor WHERE 1=0");}catch(org.springframework.jdbc.BadSqlGrammarException missing){try{jdbc.execute("ALTER TABLE kc_plugin_provider_cache_anchor ADD COLUMN "+column+" "+definition);}catch(org.springframework.dao.DataAccessException race){jdbc.queryForList("SELECT "+column+" FROM kc_plugin_provider_cache_anchor WHERE 1=0");}}}
    private void addOwnedColumn(String table,String column,String definition){try{jdbc.queryForList("SELECT "+column+" FROM "+table+" WHERE 1=0");}catch(org.springframework.jdbc.BadSqlGrammarException missing){try{jdbc.execute("ALTER TABLE "+table+" ADD COLUMN "+column+" "+definition);}catch(org.springframework.dao.DataAccessException race){jdbc.queryForList("SELECT "+column+" FROM "+table+" WHERE 1=0");}}}
    @Transactional public JSONObject configure(Long actorId,String route,String credentialRef){
        if(!ResolvedRoute.validId(route)||credentialRef==null||!credentialRef.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))throw new IllegalArgumentException("Invalid native provider account");
        long id=UUID.randomUUID().getMostSignificantBits()&Long.MAX_VALUE;
        jdbc.update("INSERT INTO kc_plugin_provider_account(id,route_id,credential_ref,enabled,created_by) VALUES(?,?,?,1,?)",id,route,credentialRef,actorId);
        JSONObject out=new JSONObject();out.put("accountId",String.valueOf(id));out.put("routeId",route);return out;
    }
    @Transactional public void bind(Long userId,String route,Long accountId){
        Map<String,Object> account=account(accountId,route);
        jdbc.update("DELETE FROM kc_plugin_provider_user_binding WHERE user_id=? AND route_id=?",userId,route);
        jdbc.update("INSERT INTO kc_plugin_provider_user_binding(user_id,route_id,account_id) VALUES(?,?,?)",userId,route,account.get("id"));
    }
    public List<Map<String,Object>> accounts(){return jdbc.queryForList("SELECT id,route_id,enabled,created_by,native_route,connector_kind FROM kc_plugin_provider_account ORDER BY route_id,id");}
    @Transactional public JSONObject configureDelegate(Long actorId,String route,String credentialRef,String kind,String nativeRoute){JSONObject out=configure(actorId,route,credentialRef);jdbc.update("UPDATE kc_plugin_provider_account SET connector_kind=?,native_route=? WHERE id=?",kind,nativeRoute,out.getLong("accountId"));out.put("nativeRoute",nativeRoute);out.put("connectorKind",kind);return out;}
    public void unbind(Long userId,String route){if(!ResolvedRoute.validId(route))throw new IllegalArgumentException("Invalid provider route");jdbc.update("DELETE FROM kc_plugin_provider_user_binding WHERE user_id=? AND route_id=?",userId,route);}
    public Map<String,Object> account(Long id,String route){
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM kc_plugin_provider_account WHERE id=? AND route_id=? AND enabled=1",id,route);
        if(rows.size()!=1)throw new IllegalArgumentException("PROVIDER_ACCOUNT_UNAVAILABLE");return rows.get(0);
    }
    public Map<String,Object> userAccount(Long userId,String route){
        List<Long> ids=jdbc.queryForList("SELECT account_id FROM kc_plugin_provider_user_binding WHERE user_id=? AND route_id=?",Long.class,userId,route);
        if(ids.size()!=1)throw new IllegalArgumentException("PROVIDER_USER_ACCOUNT_BINDING_REQUIRED");return account(ids.get(0),route);
    }
    public Map<String,Object> resource(Long domainId,String route){
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM kc_plugin_provider_resource WHERE domain_id=? AND route_id=? AND state IN ('active','deleted')",domainId,route);
        if(rows.size()!=1)throw new IllegalArgumentException("PROVIDER_RESOURCE_BINDING_REQUIRED");Map<String,Object> row=rows.get(0);account(number(row,"account_id"),route);return row;
    }
    public void addResource(Long domainId,Long userId,String route,Long accountId,String remoteId,String revision){jdbc.update("INSERT INTO kc_plugin_provider_resource(domain_id,user_id,route_id,account_id,provider_resource_id,revision,state) VALUES(?,?,?,?,?,?,'active')",domainId,userId,route,accountId,remoteId,revision);}
    public void deleted(Long domainId,String route){jdbc.update("UPDATE kc_plugin_provider_resource SET state='deleted' WHERE domain_id=? AND route_id=?",domainId,route);}
    public JSONObject refs(String route){
        if(!ResolvedRoute.validId(route))throw new IllegalArgumentException("Invalid route");
        JSONObject out=new JSONObject();out.put("routeId",route);
        long resources=count("SELECT COUNT(*) FROM kc_plugin_provider_resource WHERE route_id=? AND state='active'",route);
        long domains=count("SELECT COUNT(*) FROM cdn_domain WHERE route=?",route);
        long operations=count("SELECT COUNT(*) FROM kc_plugin_provider_operation WHERE route_id=? AND state IN ('started','unknown','remote-completed')",route);
        out.put("resources",resources);out.put("domains",domains);out.put("unresolvedOperations",operations);
        out.put("facts",count("SELECT COUNT(*) FROM kc_plugin_provider_fact WHERE route_id=?",route));
        long cache=count("SELECT COUNT(*) FROM cache_task c LEFT JOIN kc_plugin_provider_cache_anchor a ON a.route_id=c.cdn_supplier AND a.task_id=c.task_id WHERE c.cdn_supplier=? AND (a.archive_state IS NULL OR a.archive_state NOT IN ('completed','failed'))",route);
        cache+=count("SELECT COUNT(*) FROM kc_plugin_provider_cache_anchor a WHERE a.route_id=? AND a.native_route IS NOT NULL AND a.archive_state NOT IN ('completed','failed')",route);
        out.put("cacheTasks",cache);out.put("cacheHistory",count("SELECT COUNT(*) FROM cache_task WHERE cdn_supplier=?",route)+count("SELECT COUNT(*) FROM kc_plugin_provider_cache_anchor WHERE route_id=? AND native_route IS NOT NULL",route));
        long bindings=count("SELECT COUNT(*) FROM cdn_domain_route_binding WHERE route=? AND status<>'deleted'",route);out.put("routeBindings",bindings);
        long dns=count("SELECT COUNT(*) FROM kc_plugin_provider_dns WHERE route_id=? AND state IN ('creating','updating','deleting','unknown')",route);out.put("unresolvedDns",dns);
        long users=count("SELECT COUNT(*) FROM kc_plugin_provider_user_binding WHERE route_id=?",route),defaults=count("SELECT COUNT(*) FROM sys_user WHERE route=?",route);out.put("userBindings",users);out.put("defaultRoutes",defaults);
        long retirements=count("SELECT COUNT(*) FROM kc_plugin_provider_retirement WHERE route_id=? AND state<>'released'",route),meters=count("SELECT COUNT(*) FROM kc_plugin_provider_meter_pending WHERE route_id=? AND state='pending'",route);out.put("pendingRetirements",retirements);out.put("pendingMeterWindows",meters);
        out.put("canUninstall",resources==0&&domains==0&&operations==0&&cache==0&&bindings==0&&dns==0&&users==0&&defaults==0&&retirements==0&&meters==0);return out;
    }
    private long count(String sql,String route){Long n=jdbc.queryForObject(sql,Long.class,route);return n==null?0:n;}
    public static long number(Map<String,Object> row,String key){Object v=row.get(key);if(v==null)v=row.get(key.toUpperCase(Locale.ROOT));return ((Number)v).longValue();}
    public static String text(Map<String,Object> row,String key){Object v=row.get(key);if(v==null)v=row.get(key.toUpperCase(Locale.ROOT));return v==null?null:String.valueOf(v);}
}
