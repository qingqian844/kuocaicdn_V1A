package com.kuocai.cdn.plugin.events;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.service.CdnDomainService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Map;

/** Finite trusted read-only poller, independent of user UI polling. It never edits original resource state. */
@Component
@ConditionalOnProperty(name="plugin-platform.native-events-enabled",havingValue="true")
public class NativeEventReadinessScanner {
    private final NativeEventStore store;private final CdnDomainService domains;private final NativeEventAccess access;private final TransactionTemplate tx;
    public NativeEventReadinessScanner(NativeEventStore store,CdnDomainService domains,NativeEventAccess access,PlatformTransactionManager manager){this.store=store;this.domains=domains;this.access=access;this.tx=new TransactionTemplate(manager);}
    @Scheduled(fixedDelayString="${plugin-platform.native-events-readiness-delay-ms:30000}")
    public void tick(){for(int i=0;i<10;i++){Map<String,Object> row=tx.execute(status->store.claimPending());if(row==null)return;inspect(row);}}
    void inspect(Map<String,Object> row){
        try{
            long id=((Number)row.get("domain_id")).longValue();CdnDomain source=domains.queryById(id);
            if(source==null||!String.valueOf(source.getUserId()).equals(row.get("owner_id"))||!access.fingerprint(source).equals(row.get("binding_key"))){store.deferPending(row,"RESOURCE_BINDING_CHANGED");return;}
            // Current license/provider status is checked before any adapter may execute.
            access.require(source);NativeEventAccess.Observation observed=access.probe(source);
            if(!observed.ready){store.deferPending(row,"NATIVE_NOT_READY");return;}
            if(NativeEventStore.CHANGED.equals(row.get("topic"))&&!JSONObject.parseObject((String)row.get("detail_json")).getString("status").equals(observed.range)){store.deferPending(row,"RANGE_READBACK_MISMATCH");return;}
            tx.execute(status->{store.lockDomain(id);if(!store.ownsPending(row))return null;CdnDomain current=domains.queryById(id);
                if(current==null||!String.valueOf(current.getUserId()).equals(row.get("owner_id"))||!access.fingerprint(current).equals(row.get("binding_key"))){store.deferPending(row,"RESOURCE_BINDING_CHANGED");return null;}
                access.require(current);store.ready(row);return null;});
        }catch(Exception unavailable){store.deferPending(row,"NATIVE_READINESS_UNAVAILABLE");}
    }
}
