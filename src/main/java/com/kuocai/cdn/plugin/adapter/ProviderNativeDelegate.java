package com.kuocai.cdn.plugin.adapter;

import cn.hutool.extra.spring.SpringUtil;
import com.alibaba.fastjson.*;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.kuocai.cdn.dao.CdnDomainDao;
import com.kuocai.cdn.entity.*;
import com.kuocai.cdn.enumeration.domainmerage.CdnRoute;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.service.SysUserService;
import com.kuocai.cdn.service.domain.operation.*;
import com.kuocai.cdn.service.domain.statistics.ICdnStatisticsPlatformService;
import com.kuocai.cdn.service.domain.cacheset.ICdnCacheSettingPlatformService;
import com.kuocai.cdn.service.factory.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.lang.reflect.*;
import java.net.URI;
import java.util.*;

/** Host-only alias to an existing native owner. Neither the package nor its connector executes here. */
@Service
public class ProviderNativeDelegate {
    private final ProviderBindingStore store;
    private final ProviderNativePolicy policy;
    private final Environment env;
    private final CdnDomainDao domains;
    private final SysUserService users;
    private final ProviderOperationJournal journal;
    private final ProviderCacheArchive archive;
    private final TransactionTemplate currentRead, tx;

    private com.kuocai.cdn.service.NativeResourceGenerationService generations;
    @org.springframework.beans.factory.annotation.Autowired(required=false) public void setGenerations(com.kuocai.cdn.service.NativeResourceGenerationService value){this.generations=value;}

    public ProviderNativeDelegate(ProviderBindingStore store,ProviderNativePolicy policy,Environment env,
                                  CdnDomainDao domains,SysUserService users,ProviderOperationJournal journal,
                                  PlatformTransactionManager manager){
        this.store=store;this.policy=policy;this.env=env;this.domains=domains;this.users=users;this.journal=journal;
        archive=new ProviderCacheArchive(store,manager);
        tx=new TransactionTemplate(manager);
        currentRead=new TransactionTemplate(manager);currentRead.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);currentRead.setReadOnly(true);
    }

    public JSONObject configure(Long actor,ResolvedRoute route,String reference){
        String target=target(reference);requireKind(route,target);requireOwner(target,"operation:create",null);
        return store.configureDelegate(actor,route.routeId,reference,route.connectorKind,target);
    }

    public void validateAccount(ResolvedRoute route,Long user,Long id){account(route,user,id,"operation:create");}

    private String target(String reference){
        if(reference==null||!reference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))throw new IllegalArgumentException("Invalid native delegate reference");
        String target=env.getProperty("plugin-platform.native-delegates."+reference+".route");
        if(target==null)throw new IllegalArgumentException("NATIVE_DELEGATE_HOST_MAPPING_REQUIRED");
        return target;
    }

    private void requireKind(ResolvedRoute route,String target){
        policy.require(route);
        if("self-hosted".equals(route.connectorKind)&&CdnRoute.isSelfHosted(target))return;
        if("upstream".equals(route.connectorKind)&&target.matches("upstream_[1-9][0-9]{0,17}")){
            try{Class.forName("com.kuocai.cdn.channel.UpstreamService");return;}catch(ClassNotFoundException ignored){throw new IllegalArgumentException("PROVIDER_NATIVE_UPSTREAM_OWNER_UNAVAILABLE");}
        }
        throw new IllegalArgumentException("NATIVE_DELEGATE_KIND_MISMATCH");
    }

    private Map<String,Object> account(ResolvedRoute route,Long user,Long id,String capability){
        return currentRead.execute(s->{
            Map<String,Object> account=id==null?store.userAccount(user,route.routeId):store.account(id,route.routeId);
            String nativeRoute=ProviderBindingStore.text(account,"native_route");
            if(!route.connectorKind.equals(ProviderBindingStore.text(account,"connector_kind"))||!Objects.equals(nativeRoute,target(ProviderBindingStore.text(account,"credential_ref"))))throw new IllegalArgumentException("NATIVE_DELEGATE_MAPPING_CHANGED_RECONCILIATION_REQUIRED");
            requireKind(route,nativeRoute);
            if(user!=null){SysUser actual=users.queryById(user);if(actual==null||Arrays.asList("banned","cancellation").contains(actual.getStatus()))throw new IllegalArgumentException("Native delegate owner unavailable");}
            requireOwner(nativeRoute,capability,user);return account;
        });
    }

    private void requireOwner(String nativeRoute,String capability,Long user){
        // The original factory performs current edition and signed native-vendor licensing.
        CdnPlatformFactory.getCdnPlatform(nativeRoute);
        if(nativeRoute.startsWith("upstream_")){
            Object owner=upstream();
            @SuppressWarnings("unchecked") Map<String,Object> metadata=(Map<String,Object>)invokeOwner(owner,"route",new Class<?>[]{String.class,boolean.class},nativeRoute,true);
            if(!JSON.parseArray(ProviderBindingStore.text(metadata,"capabilities_json")).contains(capability))throw new IllegalArgumentException("Native upstream capability unavailable: "+capability);
            if(user!=null)invokeOwner(owner,"requireCapability",new Class<?>[]{String.class,String.class,Long.class},nativeRoute,capability,user);
        }
    }

    private static Object upstream(){try{return SpringUtil.getBean(Class.forName("com.kuocai.cdn.channel.UpstreamService"));}catch(ClassNotFoundException e){throw new IllegalArgumentException("PROVIDER_NATIVE_UPSTREAM_OWNER_UNAVAILABLE");}}
    private static Object invokeOwner(Object owner,String name,Class<?>[] types,Object...args){try{return owner.getClass().getMethod(name,types).invoke(owner,args);}catch(InvocationTargetException e){throw failure(e.getCause());}catch(ReflectiveOperationException e){throw new IllegalArgumentException("Native owner contract unavailable",e);}}
    private static RuntimeException failure(Throwable error){return error instanceof RuntimeException?(RuntimeException)error:new IllegalArgumentException(error.getMessage(),error);}
    private static Object invoke(Method method,Object owner,Object[] args)throws Throwable{try{return method.invoke(owner,args);}catch(InvocationTargetException e){throw e.getCause();}}
    private static String operation(Method method){String name=method.getName();if("configDNS".equals(name)||"getDomainConfig".equals(name))return "domain.config.get";if(Arrays.asList("create","delete","enable","disable").contains(name))return "domain."+name;return "config."+name;}

    public Object operation(ResolvedRoute route,Method method,Object[] args)throws Throwable{
        String action=operation(method);policy.current(route,action);
        if("create".equals(method.getName()))return create(route,args);
        CdnDomain domain="getDomainConfig".equals(method.getName())?find(route,(String)args[0]):(CdnDomain)args[0];
        if("delete".equals(method.getName()))ProviderRetirement.prepare(domain.getId());else if(!"getDomainConfig".equals(method.getName()))ProviderRetirement.requireMutable(domain.getId());
        Map<String,Object> proof=bound(route,domain,"operation:"+method.getName());
        String target=ProviderBindingStore.text(proof,"native_route");
        Object result=invoke(method,CdnPlatformFactory.getCdnPlatform(target),args);
        policy.current(route,action);if(!"delete".equals(method.getName()))bound(route,domain,"operation:"+method.getName());return result;
    }

    private CdnDomain create(ResolvedRoute route,Object[] args)throws Throwable{
        if(!route.operations.containsAll(Arrays.asList("domain.create","domain.config.get","domain.enable","domain.disable","domain.delete","usage.query")))throw new IllegalArgumentException("PROVIDER_NATIVE_LIFECYCLE_AND_METERING_REQUIRED");
        Long user=(Long)args[0];String name=(String)args[1];
        Map<String,Object> account=account(route,user,null,"operation:create");long id=ProviderBindingStore.number(account,"id");String target=ProviderBindingStore.text(account,"native_route");
        CdnDomain existing=domains.selectOne(new QueryWrapper<CdnDomain>().eq("domain_name",name).last("LIMIT 1"));
        if(existing!=null)throw new IllegalArgumentException("Native domain already exists; use its original management route");
        JSONObject context=new JSONObject();context.put("accountId",String.valueOf(id));context.put("userId",String.valueOf(user));context.put("domain",name);
        JSONObject params=new JSONObject();params.put("nativeRoute",target);params.put("arguments",JSON.toJSON(args));
        JSONObject intent=journal.reserve(route,"domain.create",context,params);String request=intent.getString("requestId");
        if(intent.getJSONObject("result")!=null)throw new IllegalArgumentException("NATIVE_DELEGATE_CREATE_RECONCILIATION_REQUIRED");
        try{
            CdnDomain created;
            if(CdnRoute.isSelfHosted(target)){
                SelfHostedDomainServiceImpl owner=SpringUtil.getBean(SelfHostedDomainServiceImpl.class);
                created=owner.createForRoute(target,user,name,(String)args[2],(String)args[3],(String)args[4],(String)args[5],args.length>6?(String)args[6]:"http",args.length>7?(Integer)args[7]:80,args.length>8?(Integer)args[8]:443,args.length>9?(String)args[9]:name,args.length>10?(Integer)args[10]:100);
            }else{
                ICdnPlatformService owner=CdnPlatformFactory.getCdnPlatform(target);
                created=args.length>6?owner.create(user,name,(String)args[2],(String)args[3],(String)args[4],(String)args[5],(String)args[6],(Integer)args[7],(Integer)args[8],(String)args[9],(Integer)args[10]):owner.create(user,name,(String)args[2],(String)args[3],(String)args[4],(String)args[5]);
            }
            if(created==null||created.getId()==null||!target.equals(created.getRoute())||!user.equals(created.getUserId())||!name.equals(created.getDomainName()))throw new IllegalArgumentException("Native owner returned invalid resource; reconciliation required");
            JSONObject result=new JSONObject();result.put("completed",true);result.put("nativeDomainId",String.valueOf(created.getId()));journal.completed(request,result);
            return tx.execute(s->{
                policy.current(route,"domain.create");Map<String,Object> now=account(route,user,null,"operation:create");
                if(ProviderBindingStore.number(now,"id")!=id)throw new IllegalArgumentException("Native delegate account changed after create; reconciliation required");
                CdnDomain actual=domains.selectById(created.getId());if(actual==null||!target.equals(actual.getRoute())||!user.equals(actual.getUserId())||!name.equals(actual.getDomainName()))throw new IllegalArgumentException("Native resource changed after create; reconciliation required");
                store.addResource(actual.getId(),user,route.routeId,id,actual.getDomainId(),route.revision);
                if(generations!=null){com.kuocai.cdn.service.usage.NativeResourceIdentity identity=generations.requireNativeIdentity(actual.getId());if(identity.proven())generations.attachProviderAlias(identity.generationId,actual.getId(),route.routeId);}

                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization(){@Override public void afterCommit(){journal.finalizeCreate(route.routeId,name);}});
                return actual;
            });
        }catch(Throwable error){journal.unknown(request);throw error;}
    }

    private CdnDomain find(ResolvedRoute route,String name){
        if(name==null||name.contains(",")||name.contains(";"))throw new IllegalArgumentException("Exactly one native delegate domain required");
        CdnDomain domain=domains.selectOne(new QueryWrapper<CdnDomain>().eq("domain_name",name).last("LIMIT 1"));
        if(domain==null)throw new IllegalArgumentException("Native delegate domain unavailable");bound(route,domain,"operation:getDomainConfig");return domain;
    }

    private Map<String,Object> bound(ResolvedRoute route,CdnDomain submitted,String capability){
        return currentRead.execute(s->{
            CdnDomain actual=submitted==null||submitted.getId()==null?null:domains.selectById(submitted.getId());
            if(actual==null||!Objects.equals(actual.getUserId(),submitted.getUserId())||!Objects.equals(actual.getDomainName(),submitted.getDomainName())||!Objects.equals(actual.getRoute(),submitted.getRoute())||!Objects.equals(actual.getDomainId(),submitted.getDomainId()))throw new IllegalArgumentException("NATIVE_DELEGATE_RESOURCE_BINDING_DENIED");
            Map<String,Object> resource=store.resource(actual.getId(),route.routeId);
            if((!"active".equals(ProviderBindingStore.text(resource,"state"))&&!"operation:delete".equals(capability)&&!capability.startsWith("statistics:"))||ProviderBindingStore.number(resource,"user_id")!=actual.getUserId()||!Objects.equals(ProviderBindingStore.text(resource,"provider_resource_id"),actual.getDomainId()))throw new IllegalArgumentException("NATIVE_DELEGATE_RESOURCE_BINDING_DENIED");
            Map<String,Object> account=account(route,actual.getUserId(),ProviderBindingStore.number(resource,"account_id"),capability);
            if(!actual.getRoute().equals(ProviderBindingStore.text(account,"native_route")))throw new IllegalArgumentException("NATIVE_DELEGATE_NATIVE_ROUTE_CHANGED");return account;
        });
    }

    public Object statistics(ResolvedRoute route,Method method,Object[] args)throws Throwable{
        if(!Arrays.asList("queryResourceStatistics","queryVisitsStatistics","queryHttpCodeStatusStatistics","queryTopUri").contains(method.getName()))throw new IllegalArgumentException("PROVIDER_OPERATION_UNSUPPORTED: native statistics profile");
        String action="queryTopUri".equals(method.getName())?"usage.top":"queryHttpCodeStatusStatistics".equals(method.getName())&&route.operations.contains("usage.status")?"usage.status":"usage.query";
        policy.current(route,action);CdnDomain domain=find(route,(String)args[0]);Map<String,Object> account=bound(route,domain,"statistics:"+method.getName());
        Object result=invoke(method,CdnStatisticsPlatformFactory.getCdnPlatform(ProviderBindingStore.text(account,"native_route")),args);
        policy.current(route,action);bound(route,domain,"statistics:"+method.getName());return result;
    }

    public Object cache(ResolvedRoute route,Method method,Object[] args)throws Throwable{
        String action="queryTaskInfo".equals(method.getName())?"cache.task":"submitCacheRefresh".equals(method.getName())?"cache.refresh":"cache.preheat";
        policy.current(route,action);
        if("queryTaskInfo".equals(method.getName())){CacheTask task=(CacheTask)args[3];List<Map<String,Object>> anchors=store.jdbc().queryForList("SELECT native_route FROM kc_plugin_provider_cache_anchor WHERE route_id=? AND task_id=?",route.routeId,task.getTaskId());if(anchors.size()!=1||!Objects.equals(task.getCdnSupplier(),ProviderBindingStore.text(anchors.get(0),"native_route")))throw new IllegalArgumentException("Native delegate cache binding required");return invoke(method,CdnCacheSettingPlatformFactory.getCdnPlatform(task.getCdnSupplier()),args);}
        String[] urls=(String[])args[0];if(urls==null||urls.length==0||urls.length>100)throw new IllegalArgumentException("Invalid native cache batch");
        CdnDomain domain=null;Map<String,Object> account=null;
        for(String url:urls){URI uri=URI.create(url);if(!Arrays.asList("http","https").contains(uri.getScheme())||uri.getUserInfo()!=null||uri.getHost()==null)throw new IllegalArgumentException("Invalid native cache URL");CdnDomain found=find(route,uri.getHost());if(domain!=null&&!domain.getId().equals(found.getId()))throw new IllegalArgumentException("Native cache batch must use one owned resource");domain=found;account=bound(route,domain,"cache:"+method.getName());}
        Object result=invoke(method,CdnCacheSettingPlatformFactory.getCdnPlatform(ProviderBindingStore.text(account,"native_route")),args);policy.current(route,action);bound(route,domain,"cache:"+method.getName());return result;
    }

    private ResolvedRoute linked(CdnDomain domain,String nativeRoute){
        List<Map<String,Object>> links=store.jdbc().queryForList("SELECT r.route_id FROM kc_plugin_provider_resource r JOIN kc_plugin_provider_account a ON a.id=r.account_id WHERE r.domain_id=? AND r.state='active' AND a.native_route=?",domain.getId(),nativeRoute);
        if(links.isEmpty())return null;if(links.size()!=1)throw new IllegalArgumentException("Ambiguous native delegate resource");return ProviderRegistry.current().resolve(ProviderBindingStore.text(links.get(0),"route_id"));
    }
    private boolean guardRequired(String nativeRoute){
        if(!(CdnRoute.isSelfHosted(nativeRoute)||nativeRoute.matches("upstream_[1-9][0-9]{0,17}")))return false;
        if(env.getProperty("plugin-platform.dynamic-providers-enabled",Boolean.class,false)||env.getProperty("plugin-platform.native-delegates-enabled",Boolean.class,false))return true;
        try{return store.jdbc().queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_account WHERE native_route=?",Long.class,nativeRoute)>0;}catch(org.springframework.jdbc.BadSqlGrammarException absent){return false;}
    }

    /** Cache jobs retain their original native supplier; the alias keeps only its own durable reference and archive. */
    @SuppressWarnings("unchecked") public ICdnCacheSettingPlatformService guardCache(String nativeRoute,ICdnCacheSettingPlatformService owner){
        if(!guardRequired(nativeRoute))return owner;
        return (ICdnCacheSettingPlatformService)Proxy.newProxyInstance(ICdnCacheSettingPlatformService.class.getClassLoader(),new Class<?>[]{ICdnCacheSettingPlatformService.class},(proxy,method,args)->{
            if(method.getDeclaringClass()==Object.class)return invoke(method,owner,args);
            if("queryTaskInfo".equals(method.getName())){
                CacheTask task=(CacheTask)args[3];List<Map<String,Object>> anchors=store.jdbc().queryForList("SELECT * FROM kc_plugin_provider_cache_anchor WHERE task_id=? AND native_route=?",task.getTaskId(),nativeRoute);
                if(anchors.isEmpty())return invoke(method,owner,args);if(anchors.size()!=1)throw new IllegalArgumentException("Ambiguous native cache history");Map<String,Object> anchor=anchors.get(0);String alias=ProviderBindingStore.text(anchor,"route_id");
                JSONObject history=archive.read(alias,task);if(history!=null){ProviderRegistry.cacheViews(history,args);return null;}
                ResolvedRoute route=ProviderRegistry.current().resolve(alias);policy.current(route,"cache.task");Map<String,Object> resource=store.resource(ProviderBindingStore.number(anchor,"domain_id"),alias);account(route,task.getUserId(),ProviderBindingStore.number(resource,"account_id"),"cache:queryTaskInfo");
                List<com.kuocai.cdn.vo.cacheset.CacheTaskVo> observed=new ArrayList<>();Object[] nativeArgs=args.clone();nativeArgs[1]=observed;invoke(method,owner,nativeArgs);
                policy.current(route,"cache.task");account(route,task.getUserId(),ProviderBindingStore.number(resource,"account_id"),"cache:queryTaskInfo");
                JSONObject dto=normalizeCache(observed);if(dto!=null)archive.record(alias,task,dto);((List<com.kuocai.cdn.vo.cacheset.CacheTaskVo>)args[1]).addAll(observed);return null;
            }
            String action="submitCacheRefresh".equals(method.getName())?"cache.refresh":"cache.preheat";String[] urls=(String[])args[0];CdnDomain domain=null;ResolvedRoute route=null;
            if(urls==null||urls.length==0||urls.length>100)throw new IllegalArgumentException("Invalid native cache batch");
            for(String url:urls){URI uri=URI.create(url);if(!Arrays.asList("http","https").contains(uri.getScheme())||uri.getUserInfo()!=null||uri.getHost()==null)throw new IllegalArgumentException("Invalid native cache URL");CdnDomain found=domains.selectOne(new QueryWrapper<CdnDomain>().eq("domain_name",uri.getHost()).eq("route",nativeRoute).last("LIMIT 1"));ResolvedRoute link=found==null?null:linked(found,nativeRoute);if(link!=null){if(domain!=null&&!domain.getId().equals(found.getId()))throw new IllegalArgumentException("Native delegated cache requires one resource");domain=found;route=link;}}
            if(route==null)return invoke(method,owner,args);
            for(String url:urls)if(!domain.getDomainName().equalsIgnoreCase(URI.create(url).getHost()))throw new IllegalArgumentException("Cannot mix delegated and other cache resources");
            policy.current(route,action);Map<String,Object> proof=bound(route,domain,"cache:"+method.getName());long id=ProviderBindingStore.number(proof,"id");
            JSONObject context=new JSONObject();context.put("accountId",String.valueOf(id));context.put("userId",String.valueOf(domain.getUserId()));context.put("domain",domain.getDomainName());JSONObject params=new JSONObject();params.put("arguments",JSON.toJSON(args));JSONObject intent=journal.reserve(route,action,context,params);String task;
            if(intent.getJSONObject("result")!=null)task=intent.getJSONObject("result").getString("taskId");else try{task=(String)invoke(method,owner,args);if(task==null||!task.matches("[A-Za-z0-9._:-]{1,256}"))throw new IllegalArgumentException("Native cache task identity invalid; reconciliation required");policy.current(route,action);bound(route,domain,"cache:"+method.getName());JSONObject completed=new JSONObject();completed.put("completed",true);completed.put("taskId",task);journal.completed(intent.getString("requestId"),completed);}catch(Throwable error){journal.unknown(intent.getString("requestId"));throw error;}
            List<Map<String,Object>> prior=store.jdbc().queryForList("SELECT * FROM kc_plugin_provider_cache_anchor WHERE route_id=? AND task_id=?",route.routeId,task);
            String json=JSON.toJSONString(urls);if(prior.isEmpty())store.jdbc().update("INSERT INTO kc_plugin_provider_cache_anchor(route_id,task_id,domain_id,user_id,urls_json,native_route) VALUES(?,?,?,?,?,?)",route.routeId,task,domain.getId(),domain.getUserId(),json,nativeRoute);else if(ProviderBindingStore.number(prior.get(0),"domain_id")!=domain.getId()||!json.equals(ProviderBindingStore.text(prior.get(0),"urls_json")))throw new IllegalArgumentException("Native cache replay binding conflict");return task;
        });
    }

    private JSONObject normalizeCache(List<com.kuocai.cdn.vo.cacheset.CacheTaskVo> views){
        JSONArray tasks=new JSONArray();for(com.kuocai.cdn.vo.cacheset.CacheTaskVo view:views){String state=view.getStatus(),progress=view.getProgress();String normalized="完成".equals(state)?"completed":"失败".equals(state)?"failed":Arrays.asList("处理中","刷新中","预热中").contains(state)?"processing":"等待".equals(state)?"pending":null;if(normalized==null)return null;int value;if(progress==null||progress.isEmpty()){if("completed".equals(normalized))value=100;else if("failed".equals(normalized))value=0;else return null;}else{if(!progress.matches("[0-9]{1,3}%?"))return null;value=Integer.parseInt(progress.replace("%",""));}JSONObject task=new JSONObject();task.put("url",view.getUrl());task.put("status",normalized);task.put("progress",value);tasks.add(task);}JSONObject out=new JSONObject();out.put("tasks",tasks);return out;
    }

    /** Original-route management cannot shed the alias's active/draining/revoked state. Native metering is untouched. */
    public ICdnPlatformService guard(String nativeRoute,ICdnPlatformService owner){
        if(!guardRequired(nativeRoute))return owner;
        org.springframework.aop.framework.ProxyFactory factory=new org.springframework.aop.framework.ProxyFactory(owner);
        // Original multi-CDN code legitimately checks instanceof SelfHostedDomainServiceImpl.
        factory.setProxyTargetClass(owner instanceof SelfHostedDomainServiceImpl);
        factory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation->{
            Method method=invocation.getMethod();Object[] args=invocation.getArguments();
            if(method.getDeclaringClass()==Object.class)return invoke(method,owner,args);
            CdnDomain domain=null;
            if(args!=null&&args.length>0&&args[0] instanceof CdnDomain)domain=(CdnDomain)args[0];
            else if("getDomainConfig".equals(method.getName()))domain=domains.selectOne(new QueryWrapper<CdnDomain>().eq("domain_name",args[0]).eq("route",nativeRoute).last("LIMIT 1"));
            if(domain==null)return invoke(method,owner,args);
            List<Map<String,Object>> links=store.jdbc().queryForList("SELECT r.route_id FROM kc_plugin_provider_resource r JOIN kc_plugin_provider_account a ON a.id=r.account_id WHERE r.domain_id=? AND r.state IN ('active','deleted') AND a.native_route=?",domain.getId(),nativeRoute);
            if(links.isEmpty())return invoke(method,owner,args);
            if(links.size()!=1)throw new IllegalArgumentException("Ambiguous native delegate resource");
            String alias=ProviderBindingStore.text(links.get(0),"route_id");ResolvedRoute route=ProviderRegistry.current().resolve(alias);String action=operation(method);policy.current(route,action);if("delete".equals(method.getName()))ProviderRetirement.prepare(domain.getId());else if(!"getDomainConfig".equals(method.getName()))ProviderRetirement.requireMutable(domain.getId());Map<String,Object> proof=bound(route,domain,"operation:"+method.getName());
            Object result;
            if("delete".equals(method.getName())){JSONObject context=new JSONObject();context.put("accountId",String.valueOf(ProviderBindingStore.number(proof,"id")));context.put("userId",String.valueOf(domain.getUserId()));context.put("domain",domain.getDomainName());JSONObject intent=journal.reserve(route,action,context,new JSONObject());if(intent.getJSONObject("result")!=null)result=null;else try{result=invoke(method,owner,args);policy.current(route,action);bound(route,domain,"operation:"+method.getName());JSONObject completed=new JSONObject();completed.put("completed",true);journal.completed(intent.getString("requestId"),completed);}catch(Throwable failure){journal.unknown(intent.getString("requestId"));throw failure;}}
            else if(Arrays.asList("httpsConfiguration","httpsConfigurationOther","forcedToJump").contains(method.getName())){
                JSONObject safe=ProviderHttpsRequest.safeParams(method.getName(),(com.kuocai.cdn.vo.DomainHttpsSettingVo)args[1],args.length>2?(String)args[2]:null);
                JSONObject context=new JSONObject();context.put("accountId",String.valueOf(ProviderBindingStore.number(proof,"id")));context.put("userId",String.valueOf(domain.getUserId()));context.put("domain",domain.getDomainName());JSONObject intent=journal.reserve(route,action,context,safe);
                if(intent.getJSONObject("result")!=null)result=null;else try{
                    Object[] nativeArgs=args.clone();if(!"forcedToJump".equals(method.getName())){JSONObject material="on".equals(safe.getString("httpsStatus"))?SpringUtil.getBean(ProviderCertificateOwner.class).nativeMaterial(route,domain,safe.getString("certificateRef")):null;nativeArgs[1]=ProviderHttpsRequest.nativeSettings(safe,material,domain.getId());}else{com.kuocai.cdn.vo.DomainHttpsSettingVo clean=new com.kuocai.cdn.vo.DomainHttpsSettingVo();clean.setDoMainId(domain.getId());clean.setForceRedirect(com.kuocai.cdn.api.huawei.cdn.dto.ForceRedirectConfigDTO.builder().status(safe.getString("status")).type(safe.getString("type")).redirect_code(safe.getInteger("redirectCode")).build());nativeArgs[1]=clean;}
                    result=invoke(method,owner,nativeArgs);policy.current(route,action);bound(route,domain,"operation:"+method.getName());JSONObject completed=new JSONObject();completed.put("completed",true);journal.completed(intent.getString("requestId"),completed);
                }catch(Throwable failure){journal.unknown(intent.getString("requestId"));throw new IllegalArgumentException("Native HTTPS outcome requires reconciliation");}
            }
            else result=invoke(method,owner,args);
            policy.current(route,action);bound(route,domain,"operation:"+method.getName());
            if("delete".equals(method.getName()))store.deleted(domain.getId(),alias);
            return result;
        });
        return (ICdnPlatformService)factory.getProxy();
    }
}
