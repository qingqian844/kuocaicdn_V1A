package com.kuocai.cdn.plugin.adapter;
import com.alibaba.fastjson.*;
import com.kuocai.cdn.service.*;
import com.kuocai.cdn.service.usage.*;
import com.kuocai.cdn.service.usage.CapturedUsageMember.*;
import com.kuocai.cdn.service.NativeUsageCaptureService.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

/** One generation warehouse read creates both raw DTOs and refs before that SQL transaction commits. */
@Service public class ProviderGenerationCaptureSource implements NativeUsageCaptureSource {
    private final ProviderGenerationFactStore facts;private final ProviderGenerationReadResolver resolver;private final ProviderNativeService nativeService;private final ProviderStatisticsAdapter statistics;private final NativeUsageCaptureService captures;private final NativeResourceGenerationService generations;private final TransactionTemplate readTransaction,currentValidation;
    public ProviderGenerationCaptureSource(ProviderGenerationFactStore facts,ProviderGenerationReadResolver resolver,ProviderNativeService nativeService,ProviderStatisticsAdapter statistics,NativeUsageCaptureService captures,NativeResourceGenerationService generations,PlatformTransactionManager manager){this.facts=facts;this.resolver=resolver;this.nativeService=nativeService;this.statistics=statistics;this.captures=captures;this.generations=generations;readTransaction=new TransactionTemplate(manager);readTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);currentValidation=new TransactionTemplate(manager);currentValidation.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);}
    @Override public boolean supports(NativeUsageCaptureRequest.Target target){return target!=null&&target.identity.sourceKind==NativeResourceIdentity.SourceKind.DIRECT_PROVIDER;}
    private ResolvedRoute route(NativeUsageCaptureRequest.Target target){if(!supports(target)||!target.identity.proven()||!ResolvedRoute.isPlugin(target.aliasRoute)||!target.aliasRoute.equals(target.identity.nativeRoute))throw new IllegalStateException("PROVIDER_CAPTURE_IDENTITY_UNPROVEN");ResolvedRoute route=ProviderRegistry.current().resolve(target.aliasRoute);if(!"direct".equals(route.connectorKind))throw new IllegalStateException("PROVIDER_CAPTURE_PHYSICAL_OWNER_REQUIRED");return route;}
    @Override public void requireCurrent(NativeUsageCaptureRequest.Target target){currentValidation.execute(status->{generations.requireCurrent(target);ResolvedRoute route=route(target);route.require("usage.query");Map<String,Object> binding=nativeService.bound(target.domain(),route.routeId);if(!Objects.equals(target.identity.ownerAccountId,ProviderBindingStore.number(binding,"account_id"))||!target.identity.providerResourceId.equals(ProviderBindingStore.text(binding,"provider_resource_id")))throw new IllegalStateException("PROVIDER_CAPTURE_CURRENT_BINDING_CHANGED");nativeService.requireCurrentUsage(route,target.domain());return null;});}
    @Override public CapturedUsageMember capture(NativeUsageCaptureRequest request,NativeUsageCaptureRequest.Target target){
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("PROVIDER_CAPTURE_REQUIRES_NO_OWNER_LOCK_TRANSACTION");
        requireCurrent(target);if(request.periodStart<target.identity.observedFrom)throw new IllegalStateException("PROVIDER_CAPTURE_BEFORE_BIRTH");ResolvedRoute route=route(target);
        boolean available=readTransaction.execute(status->{generations.requireCurrent(target);try{facts.readForCapture(target.identity.generationId,request.periodStart,request.periodEnd);return true;}catch(IllegalArgumentException absent){return false;}});
        if(!available){JSONObject params=new JSONObject();params.put("periodStart",request.periodStart);params.put("periodEnd",request.periodEnd);JSONObject response=nativeService.invoke(route,"usage.query",target.domain(),params);requireCurrent(target);facts.ingest(target.identity.generationId,target.identity.observedFrom,route,nativeService.bound(target.domain(),route.routeId),response,request.periodStart,request.periodEnd);}
        FactReadRef ref=readTransaction.execute(status->{generations.requireCurrent(target);nativeService.requireCurrentUsage(route,target.domain());List<JSONObject> rows=facts.readForCapture(target.identity.generationId,request.periodStart,request.periodEnd);RawDtos raw=statistics.capturedRawDtos(rows,request.periodStart,request.periodEnd);List<FactValue> exact=new ArrayList<>();List<String> ids=new ArrayList<>();for(JSONObject row:rows){FactValue value=resolver.value(row);exact.add(value);ids.add(value.sourceFactId+":"+value.payloadHash);}Collections.sort(ids);String readKey=ProviderUsageStore.hash(JSON.toJSONString(ids));ReadSnapshot snapshot=new ReadSnapshot(ProviderGenerationFactStore.NAMESPACE,readKey,"provider-asserted-facts-v1",exact,null);return captures.recordRead(request,target,raw,snapshot);});
        requireCurrent(target);return captures.publishMember(request,target,ref);
    }
}
