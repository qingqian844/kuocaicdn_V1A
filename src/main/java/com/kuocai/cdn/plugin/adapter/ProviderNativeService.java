package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.*;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.kuocai.cdn.api.DomainConfig;
import com.kuocai.cdn.dao.CdnDomainDao;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.service.CdnDomainService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.util.*;

/** Invoked only from original CDN factories/controllers and the original statistics owner. */
@Service
public class ProviderNativeService {
    private final ProviderAgentClient agent;private final ProviderBindingStore store;private final CdnDomainService domains;private final CdnDomainDao dao;private final TransactionTemplate tx,currentRead;private final ProviderNativePolicy policy;private final ProviderOperationJournal journal;
    public ProviderNativeService(ProviderAgentClient agent,ProviderBindingStore store,CdnDomainService domains,CdnDomainDao dao,PlatformTransactionManager manager,ProviderNativePolicy policy,ProviderOperationJournal journal){this.agent=agent;this.store=store;this.domains=domains;this.dao=dao;tx=new TransactionTemplate(manager);currentRead=new TransactionTemplate(manager);currentRead.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);currentRead.setReadOnly(true);this.policy=policy;this.journal=journal;}
    private com.kuocai.cdn.service.NativeResourceGenerationService generations;
    @org.springframework.beans.factory.annotation.Autowired(required=false) public void setGenerations(com.kuocai.cdn.service.NativeResourceGenerationService value){this.generations=value;}
    public void requireCurrentUsage(ResolvedRoute route,CdnDomain domain){policy.current(route,"usage.query");Map<String,Object> proof=bound(domain,route.routeId);store.account(ProviderBindingStore.number(proof,"account_id"),route.routeId);}
    public CdnDomain find(String route,String name){
        if(name==null||name.contains(",")||name.contains(";"))throw new IllegalArgumentException("Exactly one native domain required");
        CdnDomain d=dao.selectOne(new QueryWrapper<CdnDomain>().eq("route",route).eq("domain_name",name).last("LIMIT 1"));
        if(d==null){List<Long> parents=store.jdbc().queryForList("SELECT d.id FROM cdn_domain d JOIN kc_plugin_provider_resource r ON r.domain_id=d.id JOIN cdn_domain_route_binding b ON b.domain_id=d.id AND b.route=r.route_id AND b.upstream_domain_id=r.provider_resource_id WHERE d.domain_name=? AND d.route='multi_cdn' AND r.route_id=? AND r.state='active' AND b.status='active'",Long.class,name,route);if(parents.size()!=1)throw new IllegalArgumentException("PROVIDER_DOMAIN_NOT_FOUND");d=dao.selectById(parents.get(0));Map<String,Object> binding=store.resource(d.getId(),route);d.setRoute(route);d.setDomainId(ProviderBindingStore.text(binding,"provider_resource_id"));}
        bound(d,route);return d;
    }
    public Map<String,Object> bound(CdnDomain submitted,String route){
        return currentRead.execute(s->boundCurrent(submitted,route));
    }
    private Map<String,Object> boundCurrent(CdnDomain submitted,String route){
        if(submitted==null)throw new IllegalArgumentException("Persisted native domain required");
        CdnDomain actual=submitted.getId()==null?null:dao.selectById(submitted.getId());
        if(actual==null){List<Long> ids=store.jdbc().queryForList("SELECT domain_id FROM cdn_domain_route_binding WHERE route=? AND domain_name=? AND user_id=? AND upstream_domain_id=? AND status='active'",Long.class,route,submitted.getDomainName(),submitted.getUserId(),submitted.getDomainId());if(ids.size()!=1)throw new IllegalArgumentException("PROVIDER_DOMAIN_BINDING_DENIED");actual=dao.selectById(ids.get(0));}
        if(actual==null||!Objects.equals(actual.getUserId(),submitted.getUserId())||!Objects.equals(actual.getDomainName(),submitted.getDomainName()))throw new IllegalArgumentException("PROVIDER_DOMAIN_BINDING_DENIED");
        if(!route.equals(actual.getRoute())){Long proof=store.jdbc().queryForObject("SELECT COUNT(*) FROM cdn_domain_route_binding WHERE domain_id=? AND user_id=? AND route=? AND upstream_domain_id=? AND status='active'",Long.class,actual.getId(),actual.getUserId(),route,submitted.getDomainId());if(!"multi_cdn".equals(actual.getRoute())||proof==null||proof!=1)throw new IllegalArgumentException("PROVIDER_NATIVE_ROUTE_BINDING_DENIED");}
        Map<String,Object> binding=store.resource(actual.getId(),route);
        if(ProviderBindingStore.number(binding,"user_id")!=actual.getUserId()||!Objects.equals(ProviderBindingStore.text(binding,"provider_resource_id"),submitted.getDomainId()))throw new IllegalArgumentException("PROVIDER_RESOURCE_BINDING_DENIED");return binding;
    }
    public CdnDomain create(ResolvedRoute route,Long userId,String domain,String businessType,String area,JSONObject params){
        if(!route.operations.containsAll(Arrays.asList("domain.create","domain.config.get","domain.enable","domain.disable","domain.delete","usage.query")))throw new IllegalArgumentException("PROVIDER_NATIVE_LIFECYCLE_AND_METERING_REQUIRED");
        if(userId==null||domain==null||!domain.matches("[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}")||dao.selectCount(new QueryWrapper<CdnDomain>().eq("domain_name",domain).eq("route",route.routeId))>0)throw new IllegalArgumentException("Invalid or existing native domain");
        Map<String,Object> account=store.userAccount(userId,route.routeId);
        JSONObject context=context(userId,null,domain,null,ProviderBindingStore.number(account,"id"));
        JSONObject result=call(route,"domain.create",context,ProviderBindingStore.text(account,"credential_ref"),params);
        String remote=result.getString("providerResourceId"),cname=result.getString("cname"),status=result.getString("status");
        if(remote==null||remote.isEmpty()||remote.length()>256||cname==null||!cname.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")||!Arrays.asList("configuring","online","offline","configure_failed","checking").contains(status))throw new IllegalArgumentException("PROVIDER_CREATE_INVALID_REMOTE_RESULT_RECONCILIATION_REQUIRED");
        final com.kuocai.cdn.service.NativeResourceGenerationService.Creation creation=generations==null?null:generations.reserveProviderCreation(journal.requireCreateBirth(route,ProviderBindingStore.number(account,"id"),domain,"providerResourceId",remote),userId,route.routeId,ProviderBindingStore.number(account,"id"));
        // The remote operation already happened. A local transaction cannot roll it back.
        return tx.execute(state->{policy.current(route,"domain.create");Map<String,Object> current=store.userAccount(userId,route.routeId);if(ProviderBindingStore.number(account,"id")!=ProviderBindingStore.number(current,"id"))throw new IllegalArgumentException("Provider account changed after remote operation; reconciliation required");CdnDomain d=CdnDomain.builder().userId(userId).domainName(domain).businessType(businessType).serviceArea(area).route(route.routeId).domainId(remote).cname(cname).domainStatus("configuring").build();d=domains.save(d);store.addResource(d.getId(),userId,route.routeId,ProviderBindingStore.number(account,"id"),remote,route.revision);if(creation!=null)generations.commitCreation(creation,d.getId());org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization(){@Override public void afterCommit(){journal.finalizeCreate(route.routeId,domain);}});return d;});
    }
    public JSONObject invoke(ResolvedRoute route,String operation,CdnDomain d,JSONObject params){
        if("domain.delete".equals(operation))ProviderRetirement.prepare(d.getId());else if(!operation.startsWith("usage.")&&!Arrays.asList("domain.get","domain.config.get","cache.task").contains(operation))ProviderRetirement.requireMutable(d.getId());
        Map<String,Object> binding=bound(d,route.routeId);Map<String,Object> account=store.account(ProviderBindingStore.number(binding,"account_id"),route.routeId);
        if("deleted".equals(ProviderBindingStore.text(binding,"state"))&&!Arrays.asList("domain.delete","usage.query").contains(operation))throw new IllegalArgumentException("Provider resource already deleted; local reconciliation required");
        JSONObject result=call(route,operation,context(d.getUserId(),ProviderBindingStore.number(binding,"domain_id"),d.getDomainName(),d.getDomainId(),ProviderBindingStore.number(binding,"account_id")),ProviderBindingStore.text(account,"credential_ref"),params);
        policy.current(route,operation);Map<String,Object> current=bound(d,route.routeId);if(ProviderBindingStore.number(binding,"account_id")!=ProviderBindingStore.number(current,"account_id"))throw new IllegalArgumentException("Provider binding changed after operation; reconciliation required");return result;
    }
    private JSONObject context(Long user,Long id,String domain,String resource,Long account){JSONObject out=new JSONObject();out.put("principal","native-cdn-service");out.put("userId",String.valueOf(user));out.put("domainId",id==null?null:String.valueOf(id));out.put("domain",domain);out.put("providerResourceId",resource);out.put("accountId",String.valueOf(account));return out;}
    public JSONObject call(ResolvedRoute route,String operation,JSONObject context,String credentialRef,JSONObject params){
        policy.current(route,operation);
        validateCurrentBinding(route,context);
        boolean mutating=!(operation.startsWith("usage.")||Arrays.asList("domain.get","domain.config.get","cache.task").contains(operation));
        JSONObject reserved=mutating?journal.reserve(route,operation,context,params):new JSONObject();
        if(reserved.getJSONObject("result")!=null)return reserved.getJSONObject("result");
        String requestId=mutating?reserved.getString("requestId"):UUID.randomUUID().toString();
        JSONObject request=new JSONObject();request.put("schemaVersion","1.1");request.put("requestId",requestId);request.put("routeId",route.routeId);request.put("revision",route.revision);request.put("operation",operation);request.put("context",context);request.put("credentialRef",credentialRef);request.put("params",params);
        try{
            if("config.httpsConfiguration".equals(operation))cn.hutool.extra.spring.SpringUtil.getBean(ProviderCertificateOwner.class).grant(requestId,route,context,params);
            if("domain.create".equals(operation)&&generations!=null)generations.reserveProviderCreation(requestId,Long.valueOf(context.getString("userId")),route.routeId,Long.valueOf(context.getString("accountId")));
            JSONObject response=agent.invoke(request);
            if(!"1.1".equals(response.getString("schemaVersion"))||!requestId.equals(response.getString("requestId"))||!route.routeId.equals(response.getString("routeId"))||!route.revision.equals(response.getString("revision"))||response.getJSONObject("result")==null)throw new IllegalArgumentException("Provider response fence mismatch");
            JSONObject result=response.getJSONObject("result");
            if(mutating&&!Boolean.TRUE.equals(result.get("completed")))throw new IllegalArgumentException("Remote mutation completion unknown; reconciliation required");
            if("domain.create".equals(operation)&&(result.getString("providerResourceId")==null||result.getString("providerResourceId").isEmpty()||result.getString("providerResourceId").length()>256||result.getString("cname")==null||!result.getString("cname").matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")||!Arrays.asList("online","offline","configuring","configure_failed","checking").contains(result.getString("status"))))throw new IllegalArgumentException("Invalid remote create DTO; reconciliation required");
            if(Arrays.asList("cache.refresh","cache.preheat").contains(operation)&&(result.getString("taskId")==null||!result.getString("taskId").matches("[A-Za-z0-9._:-]{1,256}")))throw new IllegalArgumentException("Invalid cache task DTO; reconciliation required");
            policy.current(route,operation);
            validateCurrentBinding(route,context);
            if(mutating)journal.completed(requestId,result);return result;
        }catch(RuntimeException e){if(mutating)journal.unknown(requestId);throw e;}finally{if("config.httpsConfiguration".equals(operation))cn.hutool.extra.spring.SpringUtil.getBean(ProviderCertificateOwner.class).closeGrant(requestId);}
    }
    private void validateCurrentBinding(ResolvedRoute route,JSONObject context){
        currentRead.execute(s->{validateBindingRead(route,context);return null;});
    }
    private void validateBindingRead(ResolvedRoute route,JSONObject context){
        long account=Long.parseLong(context.getString("accountId"));store.account(account,route.routeId);
        if(context.getString("domainId")==null){if(ProviderBindingStore.number(store.userAccount(Long.valueOf(context.getString("userId")),route.routeId),"id")!=account)throw new IllegalArgumentException("Provider account changed during remote operation");return;}
        CdnDomain submitted=CdnDomain.builder().id(Long.valueOf(context.getString("domainId"))).userId(Long.valueOf(context.getString("userId"))).domainName(context.getString("domain")).domainId(context.getString("providerResourceId")).route(route.routeId).build();
        if(ProviderBindingStore.number(bound(submitted,route.routeId),"account_id")!=account)throw new IllegalArgumentException("Provider resource changed during remote operation");
    }
    public void deleted(ResolvedRoute route,CdnDomain domain){Map<String,Object> binding=bound(domain,route.routeId);store.deleted(ProviderBindingStore.number(binding,"domain_id"),route.routeId);}
    public void cacheAnchor(ResolvedRoute route,String task,CdnDomain domain,String[] urls){List<Map<String,Object>> prior=store.jdbc().queryForList("SELECT * FROM kc_plugin_provider_cache_anchor WHERE route_id=? AND task_id=?",route.routeId,task);if(!prior.isEmpty()){if(ProviderBindingStore.number(prior.get(0),"domain_id")!=domain.getId()||!JSON.toJSONString(urls).equals(ProviderBindingStore.text(prior.get(0),"urls_json")))throw new IllegalArgumentException("Cache task replay binding conflict");return;}store.jdbc().update("INSERT INTO kc_plugin_provider_cache_anchor(route_id,task_id,domain_id,user_id,urls_json) VALUES(?,?,?,?,?)",route.routeId,task,domain.getId(),domain.getUserId(),JSON.toJSONString(urls));}
    public JSONObject cacheTask(ResolvedRoute route,com.kuocai.cdn.entity.CacheTask task){List<Map<String,Object>> rows=store.jdbc().queryForList("SELECT * FROM kc_plugin_provider_cache_anchor WHERE route_id=? AND task_id=?",route.routeId,task.getTaskId());if(rows.size()!=1||ProviderBindingStore.number(rows.get(0),"user_id")!=task.getUserId()||!route.routeId.equals(task.getCdnSupplier()))throw new IllegalArgumentException("Cache task resource binding denied");Map<String,Object> anchor=rows.get(0);CdnDomain persisted=dao.selectById(ProviderBindingStore.number(anchor,"domain_id"));if(persisted==null)throw new IllegalArgumentException("Native cache resource unavailable");CdnDomain domain=find(route.routeId,persisted.getDomainName());JSONObject params=new JSONObject();params.put("taskId",task.getTaskId());params.put("taskType",task.getTaskType());JSONObject result=invoke(route,"cache.task",domain,params);JSONArray items=result.getJSONArray("tasks");List<String> allowed=JSON.parseArray(ProviderBindingStore.text(anchor,"urls_json"),String.class);if(items==null||items.size()>allowed.size())throw new IllegalArgumentException("Cache task DTO limit");for(Object item:items){JSONObject row=(JSONObject)item;if(!allowed.contains(row.getString("url"))||!Arrays.asList("processing","completed","failed","pending").contains(row.getString("status"))||row.getIntValue("progress")<0||row.getIntValue("progress")>100)throw new IllegalArgumentException("Invalid cache task DTO");}return result;}
    public void remapMulti(CdnDomain parent){if(parent.getRouteBindings()==null)return;tx.execute(status->{for(com.kuocai.cdn.entity.CdnDomainRouteBinding binding:parent.getRouteBindings())if(ResolvedRoute.isPlugin(binding.getRoute())){List<Map<String,Object>> rows=store.jdbc().queryForList("SELECT * FROM kc_plugin_provider_resource WHERE route_id=? AND user_id=? AND provider_resource_id=? AND state='active' FOR UPDATE",binding.getRoute(),parent.getUserId(),binding.getUpstreamDomainId());if(rows.size()!=1)throw new IllegalArgumentException("Provider multi-route binding ambiguous");Long previous=ProviderBindingStore.number(rows.get(0),"domain_id");store.jdbc().update("UPDATE kc_plugin_provider_resource SET domain_id=? WHERE domain_id=? AND route_id=?",parent.getId(),previous,binding.getRoute());if(generations!=null)generations.remapProviderAlias(previous,parent.getId(),binding.getRoute());}return null;});}
}
