package com.kuocai.cdn.service;

import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.*;
import com.kuocai.cdn.service.usage.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import javax.annotation.PostConstruct;
import java.util.*;

/** Original creation/commit/first-dispatch lineage. These rows are not body-I/O or a birth exclusion proof. */
@Service
public class SelfHostedSourceBirthService implements NativeBirthWitnessRecorder {
    private final JdbcTemplate jdbc;
    private final NativeResourceGenerationService generations;
    private final NativeBirthClockService clocks;
    private final Environment environment;
    private final TransactionTemplate afterCommit;

    public SelfHostedSourceBirthService(JdbcTemplate jdbc,NativeResourceGenerationService generations,
            NativeBirthClockService clocks,Environment environment,PlatformTransactionManager manager) {
        this.jdbc=jdbc;this.generations=generations;this.clocks=clocks;this.environment=environment;
        afterCommit=new TransactionTemplate(manager);afterCommit.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @PostConstruct public void initialize() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_native_source_birth_attempt (generation_id VARCHAR(64) PRIMARY KEY,operation_id VARCHAR(128) NOT NULL UNIQUE,witness_digest VARCHAR(64) NOT NULL,witness_json LONGTEXT NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_native_source_birth_manifest (generation_id VARCHAR(64) PRIMARY KEY,manifest_digest VARCHAR(64) NOT NULL,manifest_json LONGTEXT NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_native_source_birth_precommit (generation_id VARCHAR(64) PRIMARY KEY,witness_digest VARCHAR(64) NOT NULL,witness_json LONGTEXT NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_native_source_birth_commit (generation_id VARCHAR(64) PRIMARY KEY,witness_digest VARCHAR(64) NOT NULL,witness_json LONGTEXT NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_native_source_first_issuance (assignment_id VARCHAR(64) PRIMARY KEY,generation_id VARCHAR(64) NOT NULL,node_id BIGINT NOT NULL,witness_digest VARCHAR(64) NOT NULL,witness_json LONGTEXT NOT NULL)");
    }

    private boolean enabled(){return "true".equals(environment.getProperty("plugin-platform.native-source-measurement-enabled"));}

    @Override public Object begin(Long user,String route,String name,String operation) {
        if(!enabled())return null;
        NativeUsageCaptureService.mandatory();
        String scope=UsageJson.hash(user+":"+route+":"+name);
        Map<String,Object> reservation=jdbc.queryForMap("SELECT * FROM kc_native_self_create_reservation WHERE scope_key=? FOR UPDATE",scope);
        if(!user.equals(number(reservation,"user_id"))||!route.equals(text(reservation,"route_id"))||!name.equals(text(reservation,"domain_name"))||!"empty".equals(text(reservation,"state")))throw failure("RESERVATION_NOT_NEW");
        JSONObject bracket=clocks.capture();
        JSONArray history=new JSONArray();
        for(Map<String,Object> row:jdbc.queryForList("SELECT generation_id,birth_operation_id,user_id,native_route,observed_from,state FROM kc_native_resource_birth WHERE source_kind='SELF_HOSTED' AND domain_name=? ORDER BY observed_from,generation_id FOR UPDATE",name))history.add(new JSONObject(row));
        return new Attempt(user,route,name,operation,scope,bracket,history,text(reservation,"previous_release_ref"));
    }

    @Override public void reserved(NativeResourceGenerationService.Creation creation,Object opaque) {
        if(opaque==null&&!enabled())return;
        NativeUsageCaptureService.mandatory();
        if(!(opaque instanceof Attempt))throw failure("PRIVATE_ATTEMPT_REQUIRED");
        Attempt attempt=(Attempt)opaque;
        if(attempt.used||!creation.userId.equals(attempt.user)||!creation.nativeRoute.equals(attempt.route)||!creation.domainName.equals(attempt.name)||!creation.birthOperationId.equals(attempt.operation))throw failure("ATTEMPT_SCOPE_CHANGED");
        Map<String,Object> reservation=jdbc.queryForMap("SELECT * FROM kc_native_self_create_reservation WHERE scope_key=? FOR UPDATE",attempt.scope);
        if(!creation.generationId.equals(text(reservation,"generation_id"))||!creation.birthOperationId.equals(text(reservation,"operation_id"))||!"reserved".equals(text(reservation,"state")))throw failure("RESERVATION_CHANGED");
        Map<String,Object> absence=jdbc.queryForMap("SELECT * FROM kc_native_self_birth_absence WHERE generation_id=? FOR UPDATE",creation.generationId);
        JSONObject actual=JSON.parseObject(text(absence,"witness_json"));
        if(!UsageJson.hash(UsageJson.canonical(actual)).equals(text(absence,"basis_digest"))||!creation.generationId.equals(actual.getString("generationId"))||!creation.birthOperationId.equals(actual.getString("birthOperationId"))||!creation.userId.equals(actual.getLong("userId"))||!creation.nativeRoute.equals(actual.getString("routeId"))||!creation.domainName.equals(actual.getString("domainName"))||!actual.containsKey("matchingNativeDomainRows")||actual.getLongValue("matchingNativeDomainRows")!=0)throw failure("ORIGINAL_NEGATIVE_CHANGED");
        JSONObject witness=new JSONObject(true);witness.put("generation",creation.json());witness.put("scopeKey",attempt.scope);witness.put("attemptId",attempt.id);witness.put("beforeNegative",attempt.before);witness.put("afterReservation",clocks.capture());witness.put("originalAbsenceDigest",text(absence,"basis_digest"));witness.put("priorPhysicalHistory",attempt.history);witness.put("previousReleaseEvidenceRef",attempt.previousRelease);
        String json=UsageJson.canonical(witness);
        jdbc.update("INSERT INTO kc_native_source_birth_attempt VALUES(?,?,?,?)",creation.generationId,creation.birthOperationId,UsageJson.hash(json),json);
        attempt.used=true;
    }

    /** Called inside the original atomic config+generation transaction, before any config polling can see it. */
    public void onOriginalConfigCreated(CdnDomain domain,SelfHostedDomainConfig config,NativeResourceIdentity identity) {
        if(!enabled())return;
        NativeUsageCaptureService.mandatory();
        JSONObject attempt=attempt(identity.generationId);
        if(!identity.nativeLocalDomainId.equals(domain.getId())||!identity.nativeConfigId.equals(config.getId())||!identity.userId.equals(domain.getUserId())||!identity.nativeRoute.equals(domain.getRoute())||!identity.nativeLocalDomainId.equals(config.getCdnDomainId()))throw failure("ORIGINAL_CONFIG_LINEAGE_CHANGED");
        JSONObject birth=attempt.getJSONObject("generation");
        if(!identity.birthOperationId.equals(birth.getString("birthOperationId"))||identity.observedFrom!=birth.getLongValue("observedFrom"))throw failure("ORIGINAL_BIRTH_CHANGED");
        JSONArray nodes=new JSONArray();
        for(Long node:jdbc.queryForList("SELECT n.id FROM self_hosted_group_node g JOIN self_hosted_node n ON n.id=g.node_id WHERE g.group_id=? AND n.enabled=1 ORDER BY n.id FOR UPDATE",Long.class,config.getNodeGroupId()))nodes.add(String.valueOf(node));
        JSONObject manifest=new JSONObject(true);manifest.put("generation",identity.json());manifest.put("attemptDigest",UsageJson.hash(UsageJson.canonical(attempt)));manifest.put("domainName",domain.getDomainName());manifest.put("nodeGroupId",String.valueOf(config.getNodeGroupId()));manifest.put("initialServingNodes",nodes);manifest.put("configRevision",String.valueOf(config.getDesiredConfigVersion()));
        manifest.put("originalTransactionObserved",clocks.capture());manifest.put("status","ORIGINAL_COMMIT_NOT_YET_OBSERVED");
        String json=UsageJson.canonical(manifest),digest=UsageJson.hash(json);
        List<String> existing=jdbc.queryForList("SELECT manifest_digest FROM kc_native_source_birth_manifest WHERE generation_id=? FOR UPDATE",String.class,identity.generationId);
        if(!existing.isEmpty()){if(!existing.get(0).equals(digest))throw failure("MANIFEST_REPLAY_CHANGED");return;}
        jdbc.update("INSERT INTO kc_native_source_birth_manifest VALUES(?,?,?)",identity.generationId,digest,json);
        if(!TransactionSynchronizationManager.isSynchronizationActive())throw failure("ORIGINAL_TRANSACTION_SYNCHRONIZATION_REQUIRED");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            private JSONObject precommit;
            @Override public void beforeCommit(boolean readOnly) {
                if(readOnly)throw failure("ORIGINAL_CREATE_READ_ONLY");
                precommit=clocks.capture();JSONObject value=new JSONObject(true);value.put("generationId",identity.generationId);value.put("manifestDigest",digest);value.put("beforeCommit",precommit);
                String raw=UsageJson.canonical(value);jdbc.update("INSERT INTO kc_native_source_birth_precommit VALUES(?,?,?)",identity.generationId,UsageJson.hash(raw),raw);
            }
            @Override public void afterCommit() {
                final JSONObject post=clocks.capture();
                try { afterCommit.execute(status->{recordCommit(identity.generationId,digest,precommit,post,"ACTUAL_AFTER_COMMIT_CALLBACK");return null;}); }
                catch(RuntimeException unavailable) { /* Committed rows stay COMMIT_NOT_OBSERVED. Issuance refuses them; never delete a committed domain here. */ }
            }
        });
    }

    private void recordCommit(String generation,String manifest,JSONObject before,JSONObject after,String basis) {
        NativeUsageCaptureService.mandatory();
        Map<String,Object> actual=jdbc.queryForMap("SELECT g.*,b.state AS birth_state FROM kc_native_resource_generation g JOIN kc_native_resource_birth b ON b.generation_id=g.generation_id WHERE g.generation_id=? FOR UPDATE",generation);
        if(!"committed".equals(text(actual,"birth_state")))throw failure("ORIGINAL_COMMIT_NOT_VISIBLE");
        JSONObject value=new JSONObject(true);value.put("generationId",generation);value.put("manifestDigest",manifest);value.put("beforeCommit",before);value.put("afterCommit",after);value.put("basis",basis);value.put("status","COMMIT_OBSERVED");
        String json=UsageJson.canonical(value),digest=UsageJson.hash(json);
        List<String> prior=jdbc.queryForList("SELECT witness_digest FROM kc_native_source_birth_commit WHERE generation_id=? FOR UPDATE",String.class,generation);
        if(prior.isEmpty())jdbc.update("INSERT INTO kc_native_source_birth_commit VALUES(?,?,?)",generation,digest,json);
        else if(!prior.get(0).equals(digest))throw failure("COMMIT_WITNESS_IMMUTABLE");
    }

    /** First delivery is durably tied to the committed original source identity; it is not an apply ACK. */
    public void recordFirstIssuance(NativeResourceIdentity identity,Long node,JSONObject source) {
        if(!enabled())return;
        NativeUsageCaptureService.mandatory();
        String assignment=source.getString("assignmentId");
        List<Map<String,Object>> prior=jdbc.queryForList("SELECT * FROM kc_native_source_first_issuance WHERE assignment_id=? FOR UPDATE",assignment);
        if(!prior.isEmpty()){
            JSONObject saved=JSON.parseObject(text(prior.get(0),"witness_json"));
            if(!identity.generationId.equals(saved.getString("generationId"))||!node.equals(saved.getLong("nodeId"))||!UsageJson.canonical(source).equals(UsageJson.canonical(saved.getJSONObject("assignment")))||!UsageJson.hash(UsageJson.canonical(saved)).equals(text(prior.get(0),"witness_digest")))throw failure("ISSUANCE_REPLAY_CHANGED");
            return;
        }
        Map<String,Object> committed=jdbc.queryForMap("SELECT * FROM kc_native_source_birth_commit WHERE generation_id=? FOR UPDATE",identity.generationId);
        JSONObject witness=JSON.parseObject(text(committed,"witness_json"));
        if(!UsageJson.hash(UsageJson.canonical(witness)).equals(text(committed,"witness_digest")))throw failure("COMMIT_DIGEST_CHANGED");
        JSONObject before=witness.getJSONObject("beforeCommit"),after=witness.getJSONObject("afterCommit"),now=clocks.capture();
        requireSynchronized(before);requireSynchronized(after);requireSynchronized(now);
        if(!before.getString("issuerEpoch").equals(after.getString("issuerEpoch"))||Long.parseLong(after.getString("afterMonoNs"))<Long.parseLong(before.getString("beforeMonoNs")))throw failure("COMMIT_CLOCK_EPOCH_OR_ORDER_CHANGED");
        if(after.getString("issuerEpoch").equals(now.getString("issuerEpoch"))&&Long.parseLong(now.getString("beforeMonoNs"))<Long.parseLong(after.getString("afterMonoNs")))throw failure("ISSUANCE_CLOCK_MOVED_BACKWARDS");
        JSONObject value=new JSONObject(true);value.put("generationId",identity.generationId);value.put("identityDigest",UsageJson.hash(UsageJson.canonical(identity.json())));value.put("nodeId",node);value.put("assignment",UsageJson.copy(source));value.put("commitWitnessDigest",text(committed,"witness_digest"));value.put("firstIssuanceBracket",now);value.put("meaning","FIRST_AUTHORIZED_DISPATCH_ONLY_NOT_APPLY_OR_MEASURED_ZERO");
        String json=UsageJson.canonical(value);jdbc.update("INSERT INTO kc_native_source_first_issuance VALUES(?,?,?,?,?)",assignment,identity.generationId,node,UsageJson.hash(json),json);
    }

    public JSONObject attempt(String generation) {
        NativeUsageCaptureService.mandatory();Map<String,Object> row=jdbc.queryForMap("SELECT * FROM kc_native_source_birth_attempt WHERE generation_id=? FOR UPDATE",generation);String json=text(row,"witness_json");if(!UsageJson.hash(json).equals(text(row,"witness_digest")))throw failure("ATTEMPT_DIGEST_CHANGED");return JSON.parseObject(json);
    }
    public boolean hasTrackedBirth(String generation){NativeUsageCaptureService.mandatory();return jdbc.queryForList("SELECT generation_id FROM kc_native_source_birth_attempt WHERE generation_id=?",generation).size()==1;}
    static void requireSynchronized(JSONObject clock){if(clock==null||!"SYNCHRONIZED".equals(clock.getString("status"))||!clock.containsKey("errorBoundMs")||clock.getLongValue("errorBoundMs")<1||clock.getLongValue("errorBoundMs")>60000)throw failure("HOST_CLOCK_NOT_PROVEN");}
    private static IllegalStateException failure(String reason){return new IllegalStateException("NATIVE_SOURCE_BIRTH_"+reason);}
    private static Object value(Map<String,Object> row,String key){for(Map.Entry<String,Object> entry:row.entrySet())if(key.equalsIgnoreCase(entry.getKey()))return entry.getValue();return null;}
    private static String text(Map<String,Object> row,String key){Object v=value(row,key);return v==null?null:String.valueOf(v);}
    private static Long number(Map<String,Object> row,String key){String v=text(row,key);return v==null?null:Long.valueOf(v);}
    private static final class Attempt {
        final Long user;final String route,name,operation,scope,previousRelease,id=UUID.randomUUID().toString();final JSONObject before;final JSONArray history;boolean used;
        Attempt(Long user,String route,String name,String operation,String scope,JSONObject before,JSONArray history,String previousRelease){this.user=user;this.route=route;this.name=name;this.operation=operation;this.scope=scope;this.before=UsageJson.copy(before);this.history=JSON.parseArray(UsageJson.canonical(history));this.previousRelease=previousRelease;}
    }
}
