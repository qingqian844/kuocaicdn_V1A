package com.kuocai.cdn.service;
import com.kuocai.cdn.service.usage.*;
import com.kuocai.cdn.service.usage.NativeUsageCaptureRequest.*;
import com.kuocai.cdn.service.usage.CapturedUsageMember.FactReadRef;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
/** One physical self-hosted source read produces Resource and Visits. No OCI, new HTTP call, or second Visits query. */
@Service public class SelfHostedBodyIoCaptureSource implements NativeUsageCaptureSource {
 private final SelfHostedBodyIoReadService reads;private final NativeResourceGenerationService generations;private final NativeUsageCaptureService captures;private final ObjectProvider<NativeLegacyUsageCaptureOwner> originalOwner;private final TransactionTemplate tx,validation;
 public SelfHostedBodyIoCaptureSource(SelfHostedBodyIoReadService reads,NativeResourceGenerationService generations,NativeUsageCaptureService captures,ObjectProvider<NativeLegacyUsageCaptureOwner> originalOwner,PlatformTransactionManager manager){this.reads=reads;this.generations=generations;this.captures=captures;this.originalOwner=originalOwner;validation=new TransactionTemplate(manager);tx=new TransactionTemplate(manager);tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);}
 @Override public boolean supports(Target t){return t!=null&&t.measurementMode==MeasurementMode.EXACT_GENERATION&&t.identity.sourceKind==NativeResourceIdentity.SourceKind.SELF_HOSTED;}
 @Override public void requireCurrent(Target t){validation.execute(s->{generations.requireCurrent(t);reads.requireEnabled();NativeLegacyUsageCaptureOwner host=originalOwner.getIfUnique();if(host==null)throw new IllegalStateException("BODY_IO_ORIGINAL_AUTHORIZATION_OWNER_REQUIRED");try{host.requireLegacyCurrent(new Target(t.memberKey,t.parentDomainId,t.childBindingId,t.aliasRoute,t.aliasAccountId,t.domainName,t.identity,t.bindingFingerprint,t.domain(),MeasurementMode.LEGACY_UNPROVEN));}catch(com.kuocai.cdn.exception.BusinessException denied){throw new IllegalStateException("BODY_IO_ORIGINAL_AUTHORIZATION_CHANGED",denied);}return null;});}
 @Override public CapturedUsageMember capture(NativeUsageCaptureRequest request,Target t){if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("BODY_IO_CAPTURE_OUTSIDE_ORIGINAL_OWNER_TRANSACTION_REQUIRED");if(!supports(t))throw new IllegalStateException("BODY_IO_SOURCE_KIND_UNSUPPORTED");requireCurrent(t);FactReadRef ref=tx.execute(s->{generations.requireCurrent(t);SelfHostedBodyIoReadService.Read read=reads.readForCapture(request,t);return captures.recordRead(request,t,read.raw,read.snapshot);});requireCurrent(t);return captures.publishMember(request,t,ref);}
}
