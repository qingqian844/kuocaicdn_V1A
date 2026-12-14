package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.*;
import cn.hutool.core.date.DateTime;
import cn.hutool.extra.spring.SpringUtil;
import com.kuocai.cdn.api.DomainConfig;
import com.kuocai.cdn.entity.*;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.exception.CdnHuaweiException;
import com.kuocai.cdn.service.domain.operation.ICdnPlatformService;
import com.kuocai.cdn.service.domain.statistics.ICdnStatisticsPlatformService;
import com.kuocai.cdn.service.domain.cacheset.ICdnCacheSettingPlatformService;
import com.kuocai.cdn.vo.cacheset.CacheTaskVo;
import org.springframework.stereotype.Service;
import java.lang.reflect.*;
import java.net.URI;
import java.util.*;

/** Compatibility facade: legacy factories fall back unchanged for non-plugin route IDs. */
@Service
public class ProviderRegistry {
    private final ProviderAgentClient agent;private final ProviderNativePolicy policy;private final ProviderNativeService nativeService;private final ProviderStatisticsAdapter statistics;private final ProviderDnsOwner dns;private final ProviderCacheArchive archive;
    public ProviderRegistry(ProviderAgentClient agent,ProviderNativePolicy policy,ProviderNativeService nativeService,ProviderStatisticsAdapter statistics,ProviderDnsOwner dns,ProviderCacheArchive archive){this.agent=agent;this.policy=policy;this.nativeService=nativeService;this.statistics=statistics;this.dns=dns;this.archive=archive;}
    public static ProviderRegistry current(){return SpringUtil.getBean(ProviderRegistry.class);}
    private static ProviderNativeDelegate delegate(){return SpringUtil.getBean(ProviderNativeDelegate.class);}
    public static ICdnPlatformService guardNativeOperation(String route,ICdnPlatformService owner){try{return delegate().guard(route,owner);}catch(org.springframework.beans.factory.NoSuchBeanDefinitionException e){return owner;}}
    public static ICdnCacheSettingPlatformService guardNativeCache(String route,ICdnCacheSettingPlatformService owner){try{return delegate().guardCache(route,owner);}catch(org.springframework.beans.factory.NoSuchBeanDefinitionException e){return owner;}}
    public static boolean isPlugin(String route){return ResolvedRoute.isPlugin(route);}
    public ResolvedRoute resolve(String route){
        if(!ResolvedRoute.validId(route))throw new IllegalArgumentException("Invalid provider route ID");
        for(ResolvedRoute r:agent.registrations())if(route.equals(r.routeId)){policy.require(r);return r;}
        throw new IllegalArgumentException("APPROVED_PROVIDER_NOT_INSTALLED: "+route);
    }
    public void requireAuthorized(String route){resolve(route);}
    public boolean authorized(String route){try{requireAuthorized(route);return true;}catch(RuntimeException e){return false;}}
    public JSONObject configureAccount(Long actor,ResolvedRoute route,String reference){return delegate().configure(actor,route,reference);}
    public void requireAccount(ResolvedRoute route,Long user,Long account){if(!"direct".equals(route.connectorKind))delegate().validateAccount(route,user,account);}
    public ICdnPlatformService operation(String route){return proxy(ICdnPlatformService.class,resolve(route));}
    public ICdnCacheSettingPlatformService cache(String route){
        if(!ResolvedRoute.validId(route))throw new IllegalArgumentException("Invalid provider route ID");
        return (ICdnCacheSettingPlatformService)Proxy.newProxyInstance(ICdnCacheSettingPlatformService.class.getClassLoader(),new Class<?>[]{ICdnCacheSettingPlatformService.class},(p,method,args)->{
            if(method.getDeclaringClass()==Object.class){if("toString".equals(method.getName()))return "NativeCacheHistory["+route+"]";if("hashCode".equals(method.getName()))return System.identityHashCode(p);return p==args[0];}
            try{if("queryTaskInfo".equals(method.getName())){JSONObject history=archive.read(route,(CacheTask)args[3]);if(history!=null){cacheViews(history,args);return null;}}ResolvedRoute resolved=resolve(route);return "direct".equals(resolved.connectorKind)?cache(resolved,method,args):delegate().cache(resolved,method,args);}
            catch(RuntimeException e){if("queryTaskInfo".equals(method.getName()))throw new CdnHuaweiException(e.getMessage());throw new BusinessException(e.getMessage());}
        });
    }
    public ICdnStatisticsPlatformService statistics(String route){return proxy(ICdnStatisticsPlatformService.class,resolve(route));}
    @SuppressWarnings("unchecked") private <T> T proxy(Class<T> type,ResolvedRoute route){return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(p,method,args)->{
        if(method.getDeclaringClass()==Object.class){if("toString".equals(method.getName()))return "ReviewedProvider["+route.routeId+"]";if("hashCode".equals(method.getName()))return System.identityHashCode(p);return p==args[0];}
        try {if(!"direct".equals(route.connectorKind)){if(type==ICdnPlatformService.class)return delegate().operation(route,method,args);if(type==ICdnStatisticsPlatformService.class)return delegate().statistics(route,method,args);return delegate().cache(route,method,args);}if(type==ICdnPlatformService.class)return operation(route,method,args);if(type==ICdnStatisticsPlatformService.class)return statistics.query(route,method.getName(),(String)args[0],(DateTime)args[1],(DateTime)args[2]);return cache(route,method,args);}
        catch(RuntimeException e){if("queryTaskInfo".equals(method.getName()))throw new CdnHuaweiException(e.getMessage());throw new BusinessException(e.getMessage());}
    });}
    private Object operation(ResolvedRoute route,Method method,Object[] args){
        String name=method.getName();
        if("create".equals(name)){
            JSONObject params=new JSONObject();String[] fields={"userId","domain","businessType","serviceArea","originType","originAddress","originProtocol","httpPort","httpsPort","originHost","originWeight"};
            for(int i=1;i<args.length;i++)params.put(fields[i],args[i]);return nativeService.create(route,(Long)args[0],(String)args[1],(String)args[2],(String)args[3],params);
        }
        if("configDNS".equals(name))return dns.configure(route,(CdnDomain)args[0]);
        if("getDomainConfig".equals(name)){
            CdnDomain d=nativeService.find(route.routeId,(String)args[0]);JSONObject result=nativeService.invoke(route,"domain.config.get",d,new JSONObject());JSONObject config=result.getJSONObject("domainConfig");
            if(config==null||config.getJSONObject("domainBasicInfo")==null||!d.getDomainName().equals(config.getJSONObject("domainBasicInfo").getString("domainName")))throw new IllegalArgumentException("Invalid provider domain configuration DTO");return dns.project(route,d,config).toJavaObject(DomainConfig.class);
        }
        if(Arrays.asList("httpsConfiguration","httpsConfigurationOther","forcedToJump").contains(name)){CdnDomain d=(CdnDomain)args[0];JSONObject safe=ProviderHttpsRequest.safeParams(name,(com.kuocai.cdn.vo.DomainHttpsSettingVo)args[1],args.length>2?(String)args[2]:null);nativeService.invoke(route,"config."+name,d,safe);return null;}
        CdnDomain d=(CdnDomain)args[0];JSONObject params=new JSONObject();JSONArray rest=new JSONArray();for(int i=1;i<args.length;i++)rest.add(JSON.toJSON(args[i]));params.put("arguments",rest);
        String operation=Arrays.asList("enable","disable","delete").contains(name)?"domain."+name:"config."+name;
        nativeService.invoke(route,operation,d,params);if("domain.delete".equals(operation)){dns.remove(route,d);nativeService.deleted(route,d);}return null;
    }
    @SuppressWarnings("unchecked") static void cacheViews(JSONObject result,Object[] args){CacheTask task=(CacheTask)args[3];List<CacheTaskVo> target=(List<CacheTaskVo>)args[1];Map<String,String> statuses=new HashMap<>();statuses.put("completed","完成");statuses.put("failed","失败");statuses.put("pending","等待");statuses.put("processing","处理中");for(Object item:result.getJSONArray("tasks")){JSONObject row=(JSONObject)item;CacheTaskVo view=new CacheTaskVo();view.setId(task.getId());view.setTaskType(((com.kuocai.cdn.enumeration.CacheTaskType)args[0]).getName());view.setUrl(row.getString("url"));view.setStatus(statuses.get(row.getString("status")));view.setProgress(row.getString("progress")+"%");view.setUserId(task.getUserId());if(task.getCreateTime()!=null)view.setCreateTime(cn.hutool.core.date.DateUtil.formatDateTime(task.getCreateTime()));Map<Long,SysUser> users=(Map<Long,SysUser>)args[2];if(users!=null&&users.get(task.getUserId())!=null)view.setUserName(users.get(task.getUserId()).getUserName());target.add(view);}}
    private Object cache(ResolvedRoute route,Method method,Object[] args){
        if("queryTaskInfo".equals(method.getName())){CacheTask task=(CacheTask)args[3];JSONObject result=nativeService.cacheTask(route,task);archive.record(route.routeId,task,result);cacheViews(result,args);return null;}
        String[] urls=(String[])args[0];if(urls==null||urls.length==0||urls.length>100)throw new IllegalArgumentException("Invalid cache batch");
        CdnDomain domain=null;
        for(String url:urls){URI u=URI.create(url);if(!Arrays.asList("http","https").contains(u.getScheme())||u.getUserInfo()!=null||u.getHost()==null)throw new IllegalArgumentException("Invalid cache URL");CdnDomain next=nativeService.find(route.routeId,u.getHost());if(domain!=null&&!domain.getId().equals(next.getId()))throw new IllegalArgumentException("Cache batch must use one persisted provider resource");domain=next;}
        JSONObject params=new JSONObject();params.put("urls",urls);if(args.length>1)params.put("type",args[1]);
        JSONObject result=nativeService.invoke(route,"submitCacheRefresh".equals(method.getName())?"cache.refresh":"cache.preheat",domain,params);
        String task=result.getString("taskId");if(task==null||task.isEmpty()||task.length()>256)throw new IllegalArgumentException("Invalid provider cache task DTO");nativeService.cacheAnchor(route,task,domain,urls);return task;
    }
}
