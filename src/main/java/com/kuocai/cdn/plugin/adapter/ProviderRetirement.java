package com.kuocai.cdn.plugin.adapter;

import cn.hutool.extra.spring.SpringUtil;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.service.NativeBillingExecutionReceiptService;
import com.kuocai.cdn.dao.CdnDomainDao;
import com.kuocai.cdn.entity.CdnDomain;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.Serializable;
import java.util.*;

/** Retains the original billing enumeration row. Only the existing financial owner may provide a future final ACK. */
@Service
public class ProviderRetirement {
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.kuocai.cdn.service.NativeResourceGenerationService resourceGenerations;
    private final ProviderBindingStore store;private final CdnDomainDao domains;private final Environment env;private final TransactionTemplate tx,bindingTx;
    public ProviderRetirement(ProviderBindingStore store,CdnDomainDao domains,Environment env,PlatformTransactionManager manager){this.store=store;this.domains=domains;this.env=env;tx=new TransactionTemplate(manager);tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);bindingTx=new TransactionTemplate(manager);bindingTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);}
    public static void beforeDelete(Serializable id){try{SpringUtil.getBean(ProviderRetirement.class).retain(id);}catch(org.springframework.beans.factory.NoSuchBeanDefinitionException absent){/* Absent only in legacy-only fixtures. */}}
    public static void prepare(Serializable id){try{SpringUtil.getBean(ProviderRetirement.class).prepareSnapshot(id);}catch(org.springframework.beans.factory.NoSuchBeanDefinitionException absent){}}
    public static boolean preserveBindings(Serializable id){try{return SpringUtil.getBean(ProviderRetirement.class).pending(id);}catch(org.springframework.beans.factory.NoSuchBeanDefinitionException absent){return false;}}
    public static void requireMutable(Serializable id){if(id!=null&&preserveBindings(id))throw new IllegalStateException("PROVIDER_RETIREMENT_PENDING: resource bindings are frozen");}
    public static void mutateBindings(CdnDomain parent,Runnable mutation){
        ProviderRetirement owner;try{owner=SpringUtil.getBean(ProviderRetirement.class);}catch(org.springframework.beans.factory.NoSuchBeanDefinitionException absent){mutation.run();return;}
        boolean proposed=ResolvedRoute.isPlugin(parent.getRoute())||(parent.getRouteBindings()!=null&&parent.getRouteBindings().stream().anyMatch(child->ResolvedRoute.isPlugin(child.getRoute())));
        owner.mutateBindings(parent.getId(),parent,proposed,false,mutation);
    }
    public static void deleteBindings(Serializable id,Runnable mutation){
        ProviderRetirement owner;try{owner=SpringUtil.getBean(ProviderRetirement.class);}catch(org.springframework.beans.factory.NoSuchBeanDefinitionException absent){mutation.run();return;}
        owner.mutateBindings(id,null,false,true,mutation);
    }
    /** Joins native create's SQL transaction, including remap. Parent row locking makes the complete batch indivisible. */
    private void mutateBindings(Serializable id,CdnDomain expected,boolean proposed,boolean preserve,Runnable mutation){bindingTx.execute(s->{
        CdnDomain observed=domains.selectById(id);if(observed==null)throw new IllegalStateException("PROVIDER_BINDING_PARENT_REQUIRED");
        boolean provider=proposed||ResolvedRoute.isPlugin(observed.getRoute());
        try{Long links=store.jdbc().queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_resource WHERE domain_id=?",Long.class,id);provider=provider||(links!=null&&links>0);}catch(org.springframework.jdbc.BadSqlGrammarException absent){if(provider||env.getProperty("plugin-platform.dynamic-providers-enabled",Boolean.class,false))throw absent;}
        if(!provider&&resourceGenerations!=null){Long generated=store.jdbc().queryForObject("SELECT COUNT(*) FROM kc_native_resource_generation g LEFT JOIN kc_native_resource_binding b ON b.generation_id=g.generation_id WHERE g.native_domain_id=? OR b.parent_domain_id=?",Long.class,id,id);provider=generated!=null&&generated>0;}
        if(provider)NativeBillingExecutionReceiptService.lockRetirementAdmission(store.jdbc(),observed.getUserId());
        List<CdnDomain> locked=store.jdbc().query("SELECT * FROM cdn_domain WHERE id=? FOR UPDATE",new org.springframework.jdbc.core.BeanPropertyRowMapper<>(CdnDomain.class),id);
        CdnDomain actual=locked.size()==1?locked.get(0):null;if(actual==null||!Objects.equals(actual.getUserId(),observed.getUserId())||!Objects.equals(actual.getDomainName(),observed.getDomainName())||(expected!=null&&(!Objects.equals(actual.getUserId(),expected.getUserId())||!Objects.equals(actual.getDomainName(),expected.getDomainName()))))throw new IllegalStateException("PROVIDER_BINDING_PARENT_CHANGED");
        if(currentPending(id)){if(preserve)return null;throw new IllegalStateException("PROVIDER_RETIREMENT_PENDING: resource bindings are frozen");}
        mutation.run();return null;
    });}
    public boolean pending(Serializable id){try{Long n=store.jdbc().queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_retirement WHERE domain_id=? AND state<>'released'",Long.class,id);return n!=null&&n>0;}catch(org.springframework.jdbc.BadSqlGrammarException missing){if(!env.getProperty("plugin-platform.dynamic-providers-enabled",Boolean.class,false))return false;throw missing;}}
    /** Current locking read, not the pre-lock InnoDB REPEATABLE_READ snapshot. Caller holds user/parent locks. */
    private boolean currentPending(Serializable id){try{return !store.jdbc().queryForList("SELECT state FROM kc_plugin_provider_retirement WHERE domain_id=? AND state<>'released' FOR UPDATE",id).isEmpty();}catch(org.springframework.jdbc.BadSqlGrammarException missing){if(!env.getProperty("plugin-platform.dynamic-providers-enabled",Boolean.class,false))return false;throw missing;}}
    /** Captures actual DB children before any remote mutation; retries cannot replace the identity. */
    public void prepareSnapshot(Serializable id){tx.execute(s->{
        CdnDomain observed=domains.selectById(id);if(observed==null)return null;
        // Do not add an admission/schema requirement to legacy resources with no provider link.
        try{Long links=store.jdbc().queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_resource WHERE domain_id=?",Long.class,id);if((links==null||links==0)&&!ResolvedRoute.isPlugin(observed.getRoute()))return null;}catch(org.springframework.jdbc.BadSqlGrammarException absent){if(!env.getProperty("plugin-platform.dynamic-providers-enabled",Boolean.class,false)&&!ResolvedRoute.isPlugin(observed.getRoute()))return null;throw absent;}
        NativeBillingExecutionReceiptService.lockRetirementAdmission(store.jdbc(),observed.getUserId());
        // Read the locked DB row directly; a pre-lock MyBatis session cache must not become the snapshot.
        List<CdnDomain> locked=store.jdbc().query("SELECT * FROM cdn_domain WHERE id=? FOR UPDATE",new org.springframework.jdbc.core.BeanPropertyRowMapper<>(CdnDomain.class),id);
        CdnDomain domain=locked.size()==1?locked.get(0):null;if(domain==null)return null;
        if(!Objects.equals(observed.getUserId(),domain.getUserId()))throw new IllegalStateException("PROVIDER_RETIREMENT_DOMAIN_OWNER_CHANGED");
            List<Map<String,Object>> resources;try{resources=normalized(store.jdbc().queryForList("SELECT r.*,a.native_route,a.connector_kind FROM kc_plugin_provider_resource r LEFT JOIN kc_plugin_provider_account a ON a.id=r.account_id AND a.route_id=r.route_id WHERE r.domain_id=? ORDER BY r.route_id FOR UPDATE",domain.getId()));}catch(org.springframework.jdbc.BadSqlGrammarException missing){if(!env.getProperty("plugin-platform.dynamic-providers-enabled",Boolean.class,false)&&!ResolvedRoute.isPlugin(domain.getRoute()))return null;throw missing;}
        if(resources.isEmpty()){if(ResolvedRoute.isPlugin(domain.getRoute()))throw new IllegalStateException("PROVIDER_RETIREMENT_RESOURCE_BINDING_REQUIRED");return null;}
        List<Map<String,Object>> children=normalized(store.jdbc().queryForList("SELECT * FROM cdn_domain_route_binding WHERE domain_id=? ORDER BY id FOR UPDATE",domain.getId()));
        if("multi_cdn".equals(domain.getRoute())&&children.isEmpty()&&!currentPending(id))throw new IllegalStateException("PROVIDER_RETIREMENT_CHILD_SNAPSHOT_REQUIRED");
        JSONObject identity=new JSONObject(true);identity.put("domainId",domain.getId());identity.put("userId",domain.getUserId());identity.put("domainName",domain.getDomainName());identity.put("nativeRoute",domain.getRoute());identity.put("providerResourceId",domain.getDomainId());
        List<Map<String,Object>> stableResources=new ArrayList<>(),stableChildren=new ArrayList<>();
        for(Map<String,Object> row:resources){if(ProviderBindingStore.number(row,"user_id")!=domain.getUserId())throw new IllegalStateException("PROVIDER_RETIREMENT_RESOURCE_OWNER_CHANGED");Map<String,Object> stable=new TreeMap<>();for(String key:Arrays.asList("domain_id","user_id","route_id","account_id","provider_resource_id","native_route","connector_kind"))stable.put(key,row.get(key));stableResources.add(stable);}
        for(Map<String,Object> row:children){if(ProviderBindingStore.number(row,"user_id")!=domain.getUserId()||!domain.getDomainName().equals(ProviderBindingStore.text(row,"domain_name")))throw new IllegalStateException("PROVIDER_RETIREMENT_CHILD_OWNER_CHANGED");Map<String,Object> stable=new TreeMap<>();for(String key:Arrays.asList("id","domain_id","user_id","route","vendor_account_id","upstream_domain_id","local_domain_id"))stable.put(key,row.get(key));stableChildren.add(stable);}
        identity.put("resources",stableResources);identity.put("children",stableChildren);String fingerprint=ProviderUsageStore.hash(NativeBillingExecutionReceiptService.canonical(identity));
        JSONObject snapshot=new JSONObject(true);snapshot.put("domain",JSON.toJSON(domain));snapshot.put("billingZone",TimeZone.getDefault().getID());snapshot.put("meteringStart",domain.getCreateTime()==null?-1L:cn.hutool.core.date.DateUtil.beginOfHour(domain.getCreateTime()).getTime());snapshot.put("resources",resources);snapshot.put("children",children);snapshot.put("identity",identity);
        // New identities are captured, never invented for old resources. Finality remains a separate source-owner proof.
        JSONObject generations=new JSONObject(true);if(resourceGenerations!=null)for(Map<String,Object> resource:resources){String route=ProviderBindingStore.text(resource,"route_id");com.kuocai.cdn.service.usage.NativeResourceIdentity generation=resourceGenerations.requireProviderIdentity(domain.getId(),route);generations.put(route,generation.json());}snapshot.put("resourceGenerations",generations);
        for(Map<String,Object> resource:resources){String route=ProviderBindingStore.text(resource,"route_id");List<Map<String,Object>> old=store.jdbc().queryForList("SELECT * FROM kc_plugin_provider_retirement WHERE domain_id=? AND route_id=? FOR UPDATE",domain.getId(),route);if(!old.isEmpty()){String prior=ProviderBindingStore.text(old.get(0),"binding_fingerprint");if(prior!=null&&!prior.equals(fingerprint))throw new IllegalStateException("PROVIDER_RETIREMENT_SNAPSHOT_CONFLICT");continue;}String retirement=ProviderUsageStore.hash(domain.getId()+":"+route+":"+fingerprint);store.jdbc().update("INSERT INTO kc_plugin_provider_retirement(domain_id,route_id,domain_json,requested_at,state,reason,retirement_id,binding_fingerprint,snapshot_json,snapshot_state,version) VALUES(?,?,?,?,'pending','SOURCE_FINALITY_AND_NATIVE_OWNER_ACK_REQUIRED',?,?,?,'prepared',0)",domain.getId(),route,JSON.toJSONString(domain),retirementTime(),retirement,fingerprint,NativeBillingExecutionReceiptService.canonical(snapshot));}
        return null;
    });}
    /** Production clock; protected only for deterministic native-owner transport fixtures. */
    protected long retirementTime(){return System.currentTimeMillis();}
    private static List<Map<String,Object>> normalized(List<Map<String,Object>> rows){List<Map<String,Object>> result=new ArrayList<>();for(Map<String,Object> row:rows){Map<String,Object> lower=new TreeMap<>();for(Map.Entry<String,Object> entry:row.entrySet())lower.put(entry.getKey().toLowerCase(Locale.ROOT),entry.getValue());result.add(lower);}return result;}
    public void retain(Serializable id){
        prepareSnapshot(id);
        if(pending(id)){tx.execute(s->{store.jdbc().update("UPDATE cdn_domain SET domain_status='offline',failure_reason=? WHERE id=?","退役计量待核对：保留原域名记录，等待原计费 owner 确认尾段",id);return null;});throw new IllegalStateException("PROVIDER_RETIREMENT_PENDING: 保留原域名供尾段计量与结算核对，尚无原计费 owner 最终确认");}
    }
    public static void meter(String route,String name,String projection,long start,long end,boolean success){try{SpringUtil.getBean(ProviderRetirement.class).meterWindow(route,name,projection,start,end,success);}catch(org.springframework.beans.factory.NoSuchBeanDefinitionException absent){}}
    public void meterWindow(String route,String name,String projection,long start,long end,boolean success){
        tx.execute(s->{List<Long> ids=store.jdbc().queryForList("SELECT d.id FROM cdn_domain d JOIN kc_plugin_provider_resource r ON r.domain_id=d.id WHERE r.route_id=? AND d.domain_name=?",Long.class,route,name);if(ids.size()!=1)return null;long id=ids.get(0);int updated=store.jdbc().update("UPDATE kc_plugin_provider_meter_pending SET state=?,reason=? WHERE domain_id=? AND route_id=? AND projection=? AND period_start=? AND period_end=?",success?"recovered":"pending",success?"SOURCE_COVERAGE_RECOVERED":"READ_FAILED_OR_INCOMPLETE",id,route,projection,start,end);if(updated==0&&!success)store.jdbc().update("INSERT INTO kc_plugin_provider_meter_pending(domain_id,route_id,projection,period_start,period_end,state,reason) VALUES(?,?,?,?,?,'pending','READ_FAILED_OR_INCOMPLETE')",id,route,projection,start,end);return null;});
    }
}
