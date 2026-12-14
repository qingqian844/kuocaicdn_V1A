package com.kuocai.cdn.service;

import com.alibaba.fastjson.*;
import com.kuocai.cdn.plugin.adapter.ProviderBindingStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import javax.annotation.PostConstruct;
import java.util.*;

/** Consumes original-owner receipts. No finality/cleanup owner is installed by this slice. */
@Service
public class NativeRetirementCoordinator {
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;
    private final ObjectProvider<TrustedFinalityOwner> finality;private final ObjectProvider<TrustedCleanupOwner> cleanup;
    private final ObjectProvider<CdnDomainService> domains;
    private static final ThreadLocal<Long> FINALIZING=new ThreadLocal<>();
    static final long HOUR=3600000L,MAX_PAGE=7L*86400000L;
    public NativeRetirementCoordinator(JdbcTemplate jdbc,PlatformTransactionManager manager,ObjectProvider<TrustedFinalityOwner> finality,ObjectProvider<TrustedCleanupOwner> cleanup,ObjectProvider<CdnDomainService> domains){this.jdbc=jdbc;tx=new TransactionTemplate(manager);tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);this.finality=finality;this.cleanup=cleanup;this.domains=domains;}
    @PostConstruct public void initialize(){jdbc.execute("CREATE TABLE IF NOT EXISTS kc_native_retirement_ack (retirement_id VARCHAR(64) NOT NULL, period_start BIGINT NOT NULL, period_end BIGINT NOT NULL, receipt_id VARCHAR(64) NOT NULL, fact_digest VARCHAR(64) NOT NULL, source_proof_id VARCHAR(128) NOT NULL, source_owner VARCHAR(128) NOT NULL, source_epoch VARCHAR(128) NOT NULL, PRIMARY KEY(retirement_id,period_start,period_end))");}
    @org.springframework.beans.factory.annotation.Autowired(required=false) private ObjectProvider<SelfHostedBodyIoCleanupService> bodyCleanup;
    public void scan(){
        List<Map<String,Object>> pending;try{pending=jdbc.queryForList("SELECT * FROM kc_plugin_provider_retirement WHERE state IN ('pending','releasable') ORDER BY requested_at,domain_id,route_id LIMIT 50");}catch(org.springframework.jdbc.BadSqlGrammarException legacy){return;}
        for(Map<String,Object> row:pending)try{reconcile(row);}catch(RuntimeException failure){reason(row,"NATIVE_OWNER_RECONCILIATION_REQUIRED");}
        if(bodyCleanup!=null&&bodyCleanup.getIfUnique()!=null)bodyCleanup.getIfUnique().scan();
    }
    private void reconcile(Map<String,Object> row){
        if(!"prepared".equals(ProviderBindingStore.text(row,"snapshot_state"))){reason(row,"LEGACY_BASELINE_RECONCILIATION_REQUIRED");return;}
        TrustedFinalityOwner source=finality.getIfUnique();if(source==null){reason(row,"SOURCE_FINALITY_UNAVAILABLE");return;}
        FinalityRequest request=inspectFinalityRequest(row);
        NativeFinalUsageProof proof=source.verify(request);
        String fingerprint=ProviderBindingStore.text(row,"binding_fingerprint");
        if(!validProof(request,proof,System.currentTimeMillis())){reason(row,"SOURCE_FINALITY_UNPROVEN");return;}
        PageResult progress=tx.execute(s->{Map<String,Object> current=jdbc.queryForMap("SELECT * FROM kc_plugin_provider_retirement WHERE domain_id=? AND route_id=? FOR UPDATE",ProviderBindingStore.number(row,"domain_id"),ProviderBindingStore.text(row,"route_id"));
            if(!fingerprint.equals(ProviderBindingStore.text(current,"binding_fingerprint"))||!request.retirementId.equals(ProviderBindingStore.text(current,"retirement_id"))||!Arrays.asList("pending","releasable").contains(ProviderBindingStore.text(current,"state")))throw new IllegalStateException("NATIVE_ACK_SNAPSHOT_CHANGED");
            JSONObject snapshot=JSON.parseObject(ProviderBindingStore.text(current,"snapshot_json"));
            PageRange page=pageRange(snapshot.getLongValue("meteringStart"),optionalNumber(current,"settled_through"),optionalNumber(current,"source_final_through"));
            if(page.start!=request.pageStart)throw new IllegalStateException("NATIVE_ACK_PAGE_CHANGED");
            Long fixed=optionalNumber(current,"source_final_through");String owner=ProviderBindingStore.text(current,"finality_owner"),epoch=ProviderBindingStore.text(current,"finality_epoch");
            if(fixed==null&&owner==null&&epoch==null){jdbc.update("UPDATE kc_plugin_provider_retirement SET source_final_through=?,finality_owner=?,finality_epoch=?,version=version+1 WHERE domain_id=? AND route_id=?",proof.finalThrough,proof.sourceOwnerId,proof.sourceEpoch,ProviderBindingStore.number(row,"domain_id"),ProviderBindingStore.text(row,"route_id"));}
            else if(fixed==null||fixed!=proof.finalThrough||!proof.sourceOwnerId.equals(owner)||!proof.sourceEpoch.equals(epoch))throw new IllegalStateException("NATIVE_ACK_FINALITY_CHANGED");
            String id=ProviderBindingStore.text(current,"retirement_id");long through=page.start;
            while(through<proof.end){long end=through+HOUR;String expected=proof.windowFactDigests.get(through+":"+end);
                List<Map<String,Object>> receipts=jdbc.queryForList("SELECT m.* FROM kc_native_billing_member m JOIN kc_native_billing_execution e ON e.receipt_id=m.receipt_id WHERE m.retirement_id=? AND m.period_start=? AND m.period_end=? AND m.binding_fingerprint=? AND m.coverage_state IN ('verified','captured') AND m.baseline_state='verified' AND m.fact_digest=? AND e.state='owner_applied' ORDER BY e.created_at DESC",id,through,end,fingerprint,expected);
                if(receipts.isEmpty())return new PageResult(through,false,false);Map<String,Object> selected=null;for(Map<String,Object> candidate:receipts)if(captureCommitted(candidate,request,proof)){selected=candidate;break;}if(selected==null)return new PageResult(through,false,false);String receipt=ProviderBindingStore.text(selected,"receipt_id");
                List<Map<String,Object>> prior=jdbc.queryForList("SELECT * FROM kc_native_retirement_ack WHERE retirement_id=? AND period_start=? AND period_end=?",id,through,end);
                if(prior.isEmpty())jdbc.update("INSERT INTO kc_native_retirement_ack(retirement_id,period_start,period_end,receipt_id,fact_digest,source_proof_id,source_owner,source_epoch) VALUES(?,?,?,?,?,?,?,?)",id,through,end,receipt,expected,proof.sourceProofId,proof.sourceOwnerId,proof.sourceEpoch);
                else if(!expected.equals(ProviderBindingStore.text(prior.get(0),"fact_digest"))||!proof.sourceOwnerId.equals(ProviderBindingStore.text(prior.get(0),"source_owner"))||!proof.sourceEpoch.equals(ProviderBindingStore.text(prior.get(0),"source_epoch")))throw new IllegalStateException("NATIVE_ACK_REPLAY_CONFLICT");
                through=end;jdbc.update("UPDATE kc_plugin_provider_retirement SET settled_through=?,version=version+1 WHERE domain_id=? AND route_id=?",through,ProviderBindingStore.number(row,"domain_id"),ProviderBindingStore.text(row,"route_id"));
            }return new PageResult(through,true,through==proof.finalThrough);
        });
        // A durable prefix is never a release; re-read the same trusted epoch/endpoint after the SQL commit.
        NativeFinalUsageProof after=source.verify(request);
        if(!validProof(request,after,System.currentTimeMillis())||!sameProof(proof,after)){reason(row,"SOURCE_FINALITY_CHANGED");return;}
        if(progress==null||!progress.pageComplete){reason(row,"NATIVE_OWNER_CONTINUOUS_RECEIPTS_REQUIRED");return;}
        if(!progress.finalComplete){reason(row,"NATIVE_OWNER_BACKLOG_PAGE_PENDING");return;}
        TrustedCleanupOwner host=cleanup.getIfUnique();if(host==null){reason(row,"TRUSTED_NATIVE_CLEANUP_OWNER_UNAVAILABLE");return;}
        if(!clearReferences(row)||!host.cleanAndVerify(request,proof)){reason(row,"TRUSTED_NATIVE_CLEANUP_PENDING");return;}
        tx.execute(s->{jdbc.update("UPDATE kc_plugin_provider_retirement SET state='releasable',reason='SOURCE_AND_NATIVE_OWNER_ACK_VERIFIED',version=version+1 WHERE domain_id=? AND route_id=? AND state='pending' AND settled_through=source_final_through AND source_final_through=? AND finality_owner=? AND finality_epoch=?",ProviderBindingStore.number(row,"domain_id"),ProviderBindingStore.text(row,"route_id"),proof.finalThrough,proof.sourceOwnerId,proof.sourceEpoch);return null;});
        domains.getObject().finalizeProviderRetirement(ProviderBindingStore.number(row,"domain_id"));
    }
    /** A source proof cannot promote a read-only or reserved capture into a committed financial effect. */
    private boolean captureCommitted(Map<String,Object> member,FinalityRequest request,NativeFinalUsageProof proof){
        if(!"captured".equals(ProviderBindingStore.text(member,"coverage_state")))return request.generationId==null;
        JSONObject evidence=JSON.parseObject(ProviderBindingStore.text(member,"evidence_json"));
        if(request.generationId==null||!request.generationId.equals(proof.generationId)||!request.generationId.equals(evidence.getString("generationId"))||!"HOST_OBSERVED".equals(evidence.getString("sourceState")))return false;
        List<Map<String,Object>> consumed=jdbc.queryForList("SELECT * FROM kc_native_billing_capture_consumption WHERE generation_id=? AND period_start=? AND period_end=? AND receipt_id=? AND state='consumed' FOR UPDATE",request.generationId,ProviderBindingStore.number(member,"period_start"),ProviderBindingStore.number(member,"period_end"),ProviderBindingStore.text(member,"receipt_id"));
        if(consumed.size()!=1)return false;Map<String,Object> c=consumed.get(0);
        return Objects.equals(evidence.getString("batchCaptureId"),ProviderBindingStore.text(c,"batch_capture_id"))&&Objects.equals(evidence.getString("memberCaptureId"),ProviderBindingStore.text(c,"member_capture_id"))&&Objects.equals(evidence.getString("readId"),ProviderBindingStore.text(c,"read_id"))&&Objects.equals(evidence.getString("readDigest"),ProviderBindingStore.text(c,"read_digest"))&&Objects.equals(evidence.getString("finalProjectionDigest"),ProviderBindingStore.text(c,"projection_digest"));
    }
    private boolean clearReferences(Map<String,Object> row){long domain=ProviderBindingStore.number(row,"domain_id");String route=ProviderBindingStore.text(row,"route_id");
        JSONObject snapshot=JSON.parseObject(ProviderBindingStore.text(row,"snapshot_json"));JSONObject identity=snapshot.getJSONObject("identity");
        List<Map<String,Object>> actual=jdbc.queryForList("SELECT user_id,domain_name,route,domain_id FROM cdn_domain WHERE id=?",domain);
        if(actual.size()!=1||ProviderBindingStore.number(actual.get(0),"user_id")!=identity.getLongValue("userId")||!Objects.equals(ProviderBindingStore.text(actual.get(0),"domain_name"),identity.getString("domainName"))||!Objects.equals(ProviderBindingStore.text(actual.get(0),"route"),identity.getString("nativeRoute"))||!Objects.equals(ProviderBindingStore.text(actual.get(0),"domain_id"),identity.getString("providerResourceId")))return false;
        if(count("SELECT COUNT(*) FROM kc_native_billing_guard WHERE user_id=? AND (active_receipt<>'' OR admission_token<>'' OR admission_state<>'idle')",identity.getLongValue("userId"))>0)return false;
        if(count("SELECT COUNT(*) FROM kc_plugin_provider_resource WHERE domain_id=? AND route_id=? AND state<>'deleted'",domain,route)>0)return false;
        if(count("SELECT COUNT(*) FROM kc_plugin_provider_meter_pending WHERE domain_id=? AND route_id=? AND state='pending'",domain,route)>0)return false;
        if(count("SELECT COUNT(*) FROM kc_plugin_provider_cache_anchor WHERE domain_id=? AND route_id=? AND (archive_state NOT IN ('completed','failed') OR archive_digest IS NULL)",domain,route)>0)return false;
        JSONObject saved=JSON.parseObject(ProviderBindingStore.text(row,"snapshot_json"));JSONObject domainJson=saved.getJSONObject("domain");String name=domainJson.getString("domainName");
        if(count("SELECT COUNT(*) FROM kc_plugin_provider_operation WHERE route_id=? AND domain_name=? AND state IN ('started','unknown','remote-completed')",route,name)>0)return false;
        return count("SELECT COUNT(*) FROM kc_plugin_provider_operation WHERE route_id=? AND domain_name=? AND operation_name='domain.delete' AND state='completed'",route,name)>0;
    }
    private long count(String sql,Object...args){Long n=jdbc.queryForObject(sql,Long.class,args);return n==null?0:n;}
    private void reason(Map<String,Object> row,String reason){jdbc.update("UPDATE kc_plugin_provider_retirement SET reason=? WHERE domain_id=? AND route_id=? AND state='pending'",reason,ProviderBindingStore.number(row,"domain_id"),ProviderBindingStore.text(row,"route_id"));}
    private static boolean hourAligned(long instant,String zone){if(zone==null)return false;Calendar calendar=Calendar.getInstance(TimeZone.getTimeZone(zone));calendar.setTimeInMillis(instant);return calendar.get(Calendar.MINUTE)==0&&calendar.get(Calendar.SECOND)==0&&calendar.get(Calendar.MILLISECOND)==0;}
    private static boolean valid(String value){return value!=null&&value.matches("[A-Za-z0-9._:-]{1,128}");}
    private static Long optionalNumber(Map<String,Object> row,String key){Object value=row.get(key);if(value==null)value=row.get(key.toUpperCase(Locale.ROOT));return value==null?null:((Number)value).longValue();}
    /** Pure page planning; a seven-day page does not cap the resource lifetime. */
    static PageRange pageRange(long required,Long settled,Long finalThrough){
        if(required<0)throw new IllegalStateException("NATIVE_ACK_REQUIRED_START_UNPROVEN");
        long start=settled==null?required:Math.max(required,settled);
        if(finalThrough!=null&&(finalThrough<required||start>finalThrough))throw new IllegalStateException("NATIVE_ACK_WATERMARK_CONFLICT");
        long limit=Math.addExact(start,MAX_PAGE);if(finalThrough!=null)limit=Math.min(limit,finalThrough);
        return new PageRange(start,limit);
    }
    static boolean validProof(FinalityRequest request,NativeFinalUsageProof proof,long now){
        if(proof==null||!Objects.equals(request.generationId,proof.generationId)||!request.retirementId.equals(proof.retirementId)||!request.bindingFingerprint.equals(proof.bindingFingerprint)||!valid(proof.sourceOwnerId)||!valid(proof.sourceProofId)||!valid(proof.sourceEpoch)||request.requiredStart<0||proof.finalThrough<=request.preparedAt||proof.finalThrough>now||proof.start!=request.pageStart||proof.end<proof.start||proof.end>request.pageEndLimit||proof.end>proof.finalThrough||!hourAligned(proof.start,request.billingZone)||!hourAligned(proof.end,request.billingZone)||!hourAligned(proof.finalThrough,request.billingZone))return false;
        if(request.sourceFinalThrough>=0&&(proof.finalThrough!=request.sourceFinalThrough||!proof.sourceOwnerId.equals(request.sourceOwnerId)||!proof.sourceEpoch.equals(request.sourceEpoch)))return false;
        if(proof.start==proof.end&&(request.sourceFinalThrough<0||proof.end!=request.sourceFinalThrough))return false;
        if(proof.windowFactDigests.size()!=(proof.end-proof.start)/HOUR)return false;
        for(long start=proof.start;start<proof.end;start+=HOUR){String digest=proof.windowFactDigests.get(start+":"+(start+HOUR));if(digest==null||!digest.matches("[a-f0-9]{64}"))return false;}
        return true;
    }
    private static boolean sameProof(NativeFinalUsageProof first,NativeFinalUsageProof after){return Objects.equals(first.generationId,after.generationId)&&first.retirementId.equals(after.retirementId)&&first.bindingFingerprint.equals(after.bindingFingerprint)&&first.sourceOwnerId.equals(after.sourceOwnerId)&&first.sourceEpoch.equals(after.sourceEpoch)&&first.sourceProofId.equals(after.sourceProofId)&&first.finalThrough==after.finalThrough&&first.start==after.start&&first.end==after.end&&first.windowFactDigests.equals(after.windowFactDigests);}
    static final class PageRange{final long start,endLimit;PageRange(long start,long limit){this.start=start;endLimit=limit;}}
    private static final class PageResult{final long through;final boolean pageComplete,finalComplete;PageResult(long through,boolean pageComplete,boolean finalComplete){this.through=through;this.pageComplete=pageComplete;this.finalComplete=finalComplete;}}
    /** Called only by the original domain persistence owner; callback executes in this checked SQL transaction. */
    public int finalizeOwned(Long id,OwnedDeletion deletion){return tx.execute(s->{
        List<Long> users=jdbc.queryForList("SELECT user_id FROM cdn_domain WHERE id=?",Long.class,id);
        if(users.size()!=1)throw new IllegalStateException("NATIVE_RETIREMENT_DOMAIN_CHANGED");
        // Use the same admission-row lock order as prepare, before testing or deleting native references.
        NativeBillingExecutionReceiptService.lockRetirementAdmission(jdbc,users.get(0));
        Map<String,Object> parent=jdbc.queryForMap("SELECT * FROM cdn_domain WHERE id=? FOR UPDATE",id);
        if(!users.get(0).equals(ProviderBindingStore.number(parent,"user_id")))throw new IllegalStateException("NATIVE_RETIREMENT_DOMAIN_CHANGED");
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM kc_plugin_provider_retirement WHERE domain_id=? FOR UPDATE",id);
        if(rows.isEmpty())throw new IllegalStateException("NATIVE_RETIREMENT_RECEIPT_REQUIRED");
        for(Map<String,Object> row:rows)if(!"releasable".equals(ProviderBindingStore.text(row,"state"))||!clearReferences(row))throw new IllegalStateException("PROVIDER_RETIREMENT_PENDING");
        FINALIZING.set(id);try{int deleted=deletion.delete();if(deleted!=1)throw new IllegalStateException("NATIVE_RETIREMENT_DOMAIN_CHANGED");if(bodyCleanup!=null&&bodyCleanup.getIfUnique()!=null)bodyCleanup.getIfUnique().markOwnedDomainReleased(id);jdbc.update("UPDATE kc_plugin_provider_retirement SET state='released',reason='ORIGINAL_DOMAIN_OWNER_FINALIZED',version=version+1 WHERE domain_id=? AND state='releasable'",id);return deleted;}finally{FINALIZING.remove();}
    });}
    /** Same original SQL domain/binding owner; no second debit, no caller boolean bypass. */
    public int finalizeBodyIoOwned(SelfHostedBodyIoCleanupService.CleanupTicket ticket,Long id,OwnedDeletion deletion){return tx.execute(s->{
        ticket.requireForDomain(id);
        List<Map<String,Object>> aliases=jdbc.queryForList("SELECT * FROM kc_plugin_provider_retirement WHERE domain_id=? FOR UPDATE",id);
        for(Map<String,Object> row:aliases)if(!"releasable".equals(ProviderBindingStore.text(row,"state"))||!clearReferences(row))throw new IllegalStateException("PROVIDER_RETIREMENT_PENDING");
        FINALIZING.set(id);try{int removed=deletion.delete();if(removed!=1)throw new IllegalStateException("NATIVE_RETIREMENT_DOMAIN_CHANGED");bodyCleanup.getObject().markOwnedDomainReleased(id);return removed;}finally{FINALIZING.remove();}
    });}
    public static void requireFinalizing(Long id){if(id==null||!id.equals(FINALIZING.get()))throw new IllegalStateException("NATIVE_RETIREMENT_FINALIZE_CONTEXT_REQUIRED");}
    public interface OwnedDeletion {int delete();}
    /** Internal trusted-host ports only. No controller, token service, or plugin can supply these proofs. */
    public interface TrustedFinalityOwner { NativeFinalUsageProof verify(FinalityRequest request); }
    public interface TrustedCleanupOwner { boolean cleanAndVerify(FinalityRequest request,NativeFinalUsageProof finality); }
    /** Only this coordinator constructs the request from native SQL state, never from a request body. */
    public FinalityRequest inspectFinalityRequest(Map<String,Object> row) {
        JSONObject snapshot=JSON.parseObject(ProviderBindingStore.text(row,"snapshot_json"));
        JSONObject identity=snapshot.getJSONObject("identity");String route=ProviderBindingStore.text(row,"route_id");JSONObject resource=null;
        for(Object item:snapshot.getJSONArray("resources")){JSONObject candidate=(JSONObject)item;if(route.equals(candidate.getString("route_id")))resource=candidate;}
        if(resource==null)throw new IllegalStateException("NATIVE_FINALITY_RESOURCE_BINDING_REQUIRED");
        Long fixed=optionalNumber(row,"source_final_through");long required=snapshot.getLongValue("meteringStart");PageRange page=pageRange(required,optionalNumber(row,"settled_through"),fixed);
        List<CommittedWindow> windows=new ArrayList<>();
        for(Map<String,Object> member:jdbc.queryForList("SELECT m.*,e.input_json FROM kc_native_billing_member m JOIN kc_native_billing_execution e ON e.receipt_id=m.receipt_id WHERE m.retirement_id=? AND m.period_start>=? AND m.period_end<=? AND e.state='owner_applied' ORDER BY m.period_start,m.period_end,e.created_at",ProviderBindingStore.text(row,"retirement_id"),page.start,page.endLimit)) windows.add(new CommittedWindow(member));
        JSONObject generations=snapshot.getJSONObject("resourceGenerations");JSONObject generation=generations==null?null:generations.getJSONObject(route);
        return new FinalityRequest(ProviderBindingStore.text(row,"retirement_id"),ProviderBindingStore.text(row,"binding_fingerprint"),ProviderBindingStore.number(row,"domain_id"),identity.getLongValue("userId"),route,resource.getLongValue("account_id"),resource.getString("provider_resource_id"),resource.getString("native_route"),resource.getString("connector_kind"),ProviderBindingStore.number(row,"requested_at"),required,snapshot.getString("billingZone"),snapshot.toJSONString(),windows,page.start,page.endLimit,fixed==null?-1:fixed,ProviderBindingStore.text(row,"finality_owner"),ProviderBindingStore.text(row,"finality_epoch"),generation==null?null:generation.getString("generationId"));
    }
    public static final class FinalityRequest {
        public final String generationId;
        public final String retirementId,bindingFingerprint,aliasRoute,providerResourceId,nativeRoute,connectorKind,snapshotJson,billingZone,sourceOwnerId,sourceEpoch;
        public final long domainId,userId,accountId,preparedAt,requiredStart,pageStart,pageEndLimit,sourceFinalThrough;
        public final List<CommittedWindow> committedWindows;
        FinalityRequest(String id,String fingerprint,long domain,long user,String route,long account,String resource,String nativeRoute,String kind,long prepared,long requiredStart,String billingZone,String snapshot,List<CommittedWindow> windows,long pageStart,long pageEndLimit,long sourceFinalThrough,String sourceOwnerId,String sourceEpoch){this(id,fingerprint,domain,user,route,account,resource,nativeRoute,kind,prepared,requiredStart,billingZone,snapshot,windows,pageStart,pageEndLimit,sourceFinalThrough,sourceOwnerId,sourceEpoch,null);}
        FinalityRequest(String id,String fingerprint,long domain,long user,String route,long account,String resource,String nativeRoute,String kind,long prepared,long requiredStart,String billingZone,String snapshot,List<CommittedWindow> windows,long pageStart,long pageEndLimit,long sourceFinalThrough,String sourceOwnerId,String sourceEpoch,String generationId){this.generationId=generationId;retirementId=id;bindingFingerprint=fingerprint;domainId=domain;userId=user;aliasRoute=route;accountId=account;providerResourceId=resource;this.nativeRoute=nativeRoute;connectorKind=kind;preparedAt=prepared;this.requiredStart=requiredStart;this.billingZone=billingZone;snapshotJson=snapshot;committedWindows=Collections.unmodifiableList(new ArrayList<>(windows));this.pageStart=pageStart;this.pageEndLimit=pageEndLimit;this.sourceFinalThrough=sourceFinalThrough;this.sourceOwnerId=sourceOwnerId;this.sourceEpoch=sourceEpoch;}
    }
    public static final class CommittedWindow {
        public final String receiptId,bindingFingerprint,coverageState,baselineState,factDigest,evidenceJson,ownerInputJson;
        public final long start,end;
        CommittedWindow(Map<String,Object> row){receiptId=ProviderBindingStore.text(row,"receipt_id");bindingFingerprint=ProviderBindingStore.text(row,"binding_fingerprint");coverageState=ProviderBindingStore.text(row,"coverage_state");baselineState=ProviderBindingStore.text(row,"baseline_state");factDigest=ProviderBindingStore.text(row,"fact_digest");evidenceJson=ProviderBindingStore.text(row,"evidence_json");ownerInputJson=ProviderBindingStore.text(row,"input_json");start=ProviderBindingStore.number(row,"period_start");end=ProviderBindingStore.number(row,"period_end");}
    }
    /** sourceEpoch identifies the trusted finality/drain proof generation; facts retain their own counterEpoch. */
    public static final class NativeFinalUsageProof {
        public final String retirementId,bindingFingerprint,sourceOwnerId,sourceProofId,sourceEpoch,generationId;
        public final long start,end,finalThrough;public final Map<String,String> windowFactDigests;
        public NativeFinalUsageProof(String retirement,String fingerprint,String owner,String proof,String epoch,long start,long end,long finalThrough,Map<String,String> windows){this(retirement,fingerprint,owner,proof,epoch,start,end,finalThrough,windows,null);}
        public NativeFinalUsageProof(String retirement,String fingerprint,String owner,String proof,String epoch,long start,long end,long finalThrough,Map<String,String> windows,String generationId){this.generationId=generationId;retirementId=retirement;bindingFingerprint=fingerprint;sourceOwnerId=owner;sourceProofId=proof;sourceEpoch=epoch;this.start=start;this.end=end;this.finalThrough=finalThrough;windowFactDigests=Collections.unmodifiableMap(new HashMap<>(windows));}
    }
}
