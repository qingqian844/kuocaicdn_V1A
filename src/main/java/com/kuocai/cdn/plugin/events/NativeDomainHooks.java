package com.kuocai.cdn.plugin.events;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.controller.base.BaseController;
import com.kuocai.cdn.dto.resp.RespResult;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.service.CdnDomainService;
import com.kuocai.cdn.util.JwtUtil;
import com.kuocai.cdn.vo.DomainOriginSettingVo;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.util.*;

/** No authorization shortcut: original controller/filter/route/license checks run inside proceed(). */
@Aspect @Component @Order(100)
@ConditionalOnProperty(name="plugin-platform.native-events-enabled",havingValue="true")
public class NativeDomainHooks {
    private final NativeEventStore store;private final CdnDomainService domains;private final TransactionTemplate tx;private final NativeEventAccess access;
    @Autowired public NativeDomainHooks(NativeEventStore store,CdnDomainService domains,PlatformTransactionManager manager,NativeEventAccess access){this.store=store;this.domains=domains;this.tx=new TransactionTemplate(manager);this.access=access;}
    @Around("execution(* com.kuocai.cdn.controller.rest.CdnDomainController.create(..))")
    public Object create(ProceedingJoinPoint call) throws Throwable {
        return inTransaction(()->{
            Object result=call.proceed();if(!success(result))return result;
            Object value=((RespResult)result).getData();if(!(value instanceof CdnDomain))throw new IllegalStateException("Native create did not return persisted domain");
            CdnDomain domain=(CdnDomain)value;store.lockDomain(domain.getId());
            store.pending(domain.getId(),NativeEventStore.CREATED,actor(call),String.valueOf(domain.getUserId()),new JSONObject(),access.fingerprint(domain));
            confirm(domain);return result;
        });
    }
    @Around("execution(* com.kuocai.cdn.controller.rest.CdnDomainOriginHostController.saveRangeSwitch(..))")
    public Object range(ProceedingJoinPoint call) throws Throwable {
        Object[] args=call.getArgs();if(args.length!=1||!(args[0] instanceof DomainOriginSettingVo))return call.proceed();DomainOriginSettingVo input=(DomainOriginSettingVo)args[0];
        if(input.getDoMainId()==null||!Arrays.asList("on","off").contains(input.getStatus()))return call.proceed();
        return inTransaction(()->{
            // Only serialize when original record exists; original controller still decides visibility.
            CdnDomain before=domains.queryById(input.getDoMainId());if(before!=null){store.lockDomain(before.getId());if(store.hasPending(before.getId(),NativeEventStore.CHANGED))return RespResult.fail("上一条Range配置尚待原生确认，请稍后重试");}
            Object result=call.proceed();if(!success(result))return result;
            CdnDomain domain=domains.queryById(input.getDoMainId());if(domain==null||domain.getUserId()==null)throw new IllegalStateException("Native Range did not persist domain");
            JSONObject detail=new JSONObject();detail.put("action","origin.range.set");detail.put("status",input.getStatus());store.pending(domain.getId(),NativeEventStore.CHANGED,actor(call),String.valueOf(domain.getUserId()),detail,access.fingerprint(domain));confirm(domain);return result;
        });
    }
    @Around("execution(* com.kuocai.cdn.service.CdnDomainService.save(com.kuocai.cdn.entity.CdnDomain))")
    public Object saved(ProceedingJoinPoint call) throws Throwable {return inTransaction(()->{Object value=call.proceed();if(value instanceof CdnDomain)confirm((CdnDomain)value);return value;});}
    @Around("execution(* com.kuocai.cdn.controller.rest.CdnDomainController.configReady(..))")
    public Object ready(ProceedingJoinPoint call) throws Throwable {return inTransaction(()->{Object result=call.proceed();if(success(result)&&call.getArgs().length==1&&call.getArgs()[0] instanceof Long){CdnDomain domain=domains.queryById((Long)call.getArgs()[0]);if(domain!=null)confirm(domain);}return result;});}
    void confirm(CdnDomain domain){
        if(domain.getId()==null||!Arrays.asList("online","offline").contains(domain.getDomainStatus()))return;
        store.lockDomain(domain.getId());
        try{access.require(domain);}catch(RuntimeException denied){return;}
        for(Map<String,Object> pending:store.pending(domain.getId())){
            if(!String.valueOf(domain.getUserId()).equals(pending.get("owner_id"))||!access.fingerprint(domain).equals(pending.get("binding_key")))continue;
            if(NativeEventStore.CHANGED.equals(pending.get("topic"))){
                // Status alone does not prove requested Range applied. Missing/readback failure remains pending.
                try{
                    JSONObject detail=JSONObject.parseObject((String)pending.get("detail_json"));
                    if(!detail.getString("status").equals(access.range(domain)))continue;
                }catch(Exception unavailable){continue;}
            }
            store.ready(pending);
        }
    }
    private static boolean success(Object result){return result instanceof RespResult&&"SUCCESS".equals(((RespResult)result).getCode());}
    private static String actor(ProceedingJoinPoint call){
        if(!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes))throw new IllegalStateException("Native event requires current original request");
        Map<String,String> claims=JwtUtil.claimsFormRequest(((ServletRequestAttributes)RequestContextHolder.getRequestAttributes()).getRequest());
        String actor=claims==null?null:claims.get("userId");if(actor==null||!actor.matches("[1-9][0-9]{0,17}")||!(call.getTarget() instanceof BaseController)||!Long.valueOf(actor).equals(((BaseController)call.getTarget()).getLoginUserId()))throw new IllegalStateException("Native event requires original authenticated actor");return actor;
    }
    private interface Work{Object run() throws Throwable;}
    private Object inTransaction(Work work) throws Throwable {
        final Throwable[] error={null};Object value=tx.execute(status->{try{Object result=work.run();if(result instanceof RespResult&&!success(result))status.setRollbackOnly();return result;}catch(Throwable failure){status.setRollbackOnly();error[0]=failure;return null;}});if(error[0]!=null)throw error[0];return value;
    }
}
