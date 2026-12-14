package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.api.tencent.dns.properties.TencentDns;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.service.CdnDomainService;
import com.kuocai.cdn.util.DomainUtil;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

/** Native DNS completion for the original async create state machine, separate from untrusted provider execution. */
@Service
public class ProviderDnsOwner {
    private final ProviderNativeService nativeService;private final ProviderBindingStore store;private final ProviderDnsTransport dns;private final CdnDomainService domains;private final ProviderNativePolicy policy;private final TransactionTemplate tx;
    public ProviderDnsOwner(ProviderNativeService nativeService,ProviderBindingStore store,ProviderDnsTransport dns,CdnDomainService domains,ProviderNativePolicy policy,PlatformTransactionManager manager){this.nativeService=nativeService;this.store=store;this.dns=dns;this.domains=domains;this.policy=policy;tx=new TransactionTemplate(manager);tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);}
    public CdnDomain configure(ResolvedRoute route,CdnDomain domain){
        Map<String,Object> binding=nativeService.bound(domain,route.routeId);long id=ProviderBindingStore.number(binding,"domain_id");
        JSONObject response=nativeService.invoke(route,"domain.config.get",domain,new JSONObject()),config=response.getJSONObject("domainConfig"),basic=config==null?null:config.getJSONObject("domainBasicInfo");
        if(basic==null||!domain.getDomainName().equals(basic.getString("domainName"))||!dnsName(basic.getString("cname"))||!Arrays.asList("online","offline","configuring","configure_failed","checking").contains(basic.getString("domainStatus")))throw new IllegalArgumentException("Verified provider CNAME/status required for native DNS");
        String target=basic.getString("cname").toLowerCase(Locale.ROOT),zone=TencentDns.LOCAL_DOMAIN_NAME;
        if(!dnsName(zone))throw new IllegalArgumentException("Native managed DNS zone not configured");
        Map<String,Object> intent=tx.execute(s->{List<Map<String,Object>> rows=store.jdbc().queryForList("SELECT * FROM kc_plugin_provider_dns WHERE domain_id=? AND route_id=? FOR UPDATE",id,route.routeId);
            if(rows.isEmpty()){String sub=DomainUtil.convertSubDomain(domain.getDomainName());store.jdbc().update("INSERT INTO kc_plugin_provider_dns(domain_id,route_id,zone_name,sub_domain,upstream_cname,state) VALUES(?,?,?,?,?,'creating')",id,route.routeId,zone,sub,target);return store.jdbc().queryForMap("SELECT * FROM kc_plugin_provider_dns WHERE domain_id=? AND route_id=?",id,route.routeId);}
            Map<String,Object> row=rows.get(0);String state=ProviderBindingStore.text(row,"state");if(!"created".equals(state))throw new IllegalArgumentException("NATIVE_DNS_PENDING_RECONCILIATION");if(!zone.equals(ProviderBindingStore.text(row,"zone_name")))throw new IllegalArgumentException("Native DNS zone migration required");
            if(!target.equals(ProviderBindingStore.text(row,"upstream_cname"))){store.jdbc().update("UPDATE kc_plugin_provider_dns SET state='updating',upstream_cname=? WHERE domain_id=? AND route_id=?",target,id,route.routeId);row.put("state","updating");row.put("upstream_cname",target);}return row;});
        String state=ProviderBindingStore.text(intent,"state"),sub=ProviderBindingStore.text(intent,"sub_domain");long record="creating".equals(state)?0:ProviderBindingStore.number(intent,"record_id");
        if(!"created".equals(state))try{
            policy.current(route,"domain.config.get");nativeService.bound(domain,route.routeId);
            if("creating".equals(state))record=dns.create(zone,sub,target);else dns.modify(zone,sub,target,record);
            final long completedRecord=record;tx.execute(s->{store.jdbc().update("UPDATE kc_plugin_provider_dns SET state='created',record_id=? WHERE domain_id=? AND route_id=?",completedRecord,id,route.routeId);return null;});
        }catch(Exception e){tx.execute(s->{store.jdbc().update("UPDATE kc_plugin_provider_dns SET state='unknown' WHERE domain_id=? AND route_id=?",id,route.routeId);return null;});CdnDomain failed=domains.queryById(id);if(failed!=null&&route.routeId.equals(failed.getRoute())){failed.setDomainStatus("configure_failed");failed.setFailureReason("托管 DNS 结果待核对，请联系管理员");domains.save(failed);}throw new IllegalArgumentException("Native DNS outcome unknown; reconciliation required",e);}
        policy.current(route,"domain.config.get");nativeService.bound(domain,route.routeId);
        CdnDomain actual=domains.queryById(id);domain.setCname(sub+"."+zone);domain.setTencentDnsId(record);domain.setDomainStatus(basic.getString("domainStatus"));domain.setFailureReason(null);
        // Multi-CDN scheduling already has its own trusted DNS owner and keeps parent route identity.
        if(actual!=null&&route.routeId.equals(actual.getRoute()))return domains.save(domain);return domain;
    }
    public JSONObject project(ResolvedRoute route,CdnDomain domain,JSONObject config){
        if(config==null||config.getJSONObject("domainBasicInfo")==null)throw new IllegalArgumentException("Native domain config DTO required");
        Map<String,Object> binding=nativeService.bound(domain,route.routeId);long id=ProviderBindingStore.number(binding,"domain_id");
        CdnDomain actual=domains.queryById(id);if(actual!=null&&"multi_cdn".equals(actual.getRoute()))return config;
        List<Map<String,Object>> rows=store.jdbc().queryForList("SELECT * FROM kc_plugin_provider_dns WHERE domain_id=? AND route_id=?",id,route.routeId);
        boolean ready=rows.size()==1&&"created".equals(ProviderBindingStore.text(rows.get(0),"state"))&&actual!=null&&actual.getTencentDnsId()!=null&&actual.getTencentDnsId()==ProviderBindingStore.number(rows.get(0),"record_id");
        if(!ready){JSONObject basic=config.getJSONObject("domainBasicInfo");basic.put("domainStatus",!rows.isEmpty()&&"unknown".equals(ProviderBindingStore.text(rows.get(0),"state"))?"configure_failed":"configuring");basic.put("failureReason","托管 DNS 尚未确认完成");}
        return config;
    }
    public void remove(ResolvedRoute route,CdnDomain domain){
        long id=ProviderBindingStore.number(nativeService.bound(domain,route.routeId),"domain_id");
        List<Map<String,Object>> rows=store.jdbc().queryForList("SELECT * FROM kc_plugin_provider_dns WHERE domain_id=? AND route_id=?",id,route.routeId);if(rows.isEmpty())return;
        Map<String,Object> row=rows.get(0);String state=ProviderBindingStore.text(row,"state");if("deleted".equals(state)){domain.setTencentDnsId(null);return;}if(!"created".equals(state))throw new IllegalArgumentException("Native DNS deletion requires reconciliation");
        int owned=tx.execute(s->store.jdbc().update("UPDATE kc_plugin_provider_dns SET state='deleting' WHERE domain_id=? AND route_id=? AND state='created'",id,route.routeId));if(owned!=1)throw new IllegalArgumentException("Native DNS deletion already owned");
        try{policy.current(route,"domain.delete");dns.delete(ProviderBindingStore.text(row,"zone_name"),ProviderBindingStore.number(row,"record_id"));tx.execute(s->store.jdbc().update("UPDATE kc_plugin_provider_dns SET state='deleted' WHERE domain_id=? AND route_id=?",id,route.routeId));domain.setTencentDnsId(null);}
        catch(Exception e){tx.execute(s->store.jdbc().update("UPDATE kc_plugin_provider_dns SET state='unknown' WHERE domain_id=? AND route_id=?",id,route.routeId));throw new IllegalArgumentException("Native DNS deletion outcome unknown; reconciliation required",e);}
    }
    static boolean dnsName(String value){return value!=null&&value.length()<=253&&value.matches("[A-Za-z0-9][A-Za-z0-9.-]*[A-Za-z0-9]")&&value.contains(".")&&!value.matches("[0-9.]+")&&!value.toLowerCase(Locale.ROOT).endsWith(".localhost")&&!value.toLowerCase(Locale.ROOT).endsWith(".local");}
}
