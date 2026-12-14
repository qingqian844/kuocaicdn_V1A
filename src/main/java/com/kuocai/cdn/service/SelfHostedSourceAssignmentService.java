package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.entity.SelfHostedDomainConfig;
import com.kuocai.cdn.entity.SelfHostedNode;
import com.kuocai.cdn.service.usage.NativeResourceIdentity;
import com.kuocai.cdn.service.usage.UsageJson;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.annotation.PostConstruct;
import java.util.*;

/** Host assignment authority. Assignment, config application and measured coverage are separate facts. */
@Service
public class SelfHostedSourceAssignmentService {
    public static final String PROFILE = "self-hosted-body-io-v1";
    private final JdbcTemplate jdbc;
    private final NativeResourceGenerationService generations;
    private final Environment environment;
    private final TransactionTemplate tx;
    private SelfHostedSourceBirthService birthWitnesses;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private org.springframework.beans.factory.ObjectProvider<SelfHostedBodyIoCleanupService> retirementOwners;

    @org.springframework.beans.factory.annotation.Autowired
    public void setBirthWitnesses(SelfHostedSourceBirthService service){this.birthWitnesses=service;}

    public SelfHostedSourceAssignmentService(JdbcTemplate jdbc, NativeResourceGenerationService generations,
            Environment environment, PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.generations=generations; this.environment=environment; tx=new TransactionTemplate(manager);
    }

    @PostConstruct public void initialize() {
        NativeBillingExecutionReceiptService.initializeAdmissionSchema(jdbc);
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_native_source_scope (generation_id VARCHAR(64) PRIMARY KEY,native_config_id BIGINT NOT NULL UNIQUE,native_domain_id BIGINT NOT NULL,user_id BIGINT NOT NULL,birth_observed_from BIGINT NOT NULL,state VARCHAR(32) NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_native_source_stream (stream_id VARCHAR(64) PRIMARY KEY,generation_id VARCHAR(64) NOT NULL,node_id BIGINT NOT NULL,host_epoch VARCHAR(64) NOT NULL,created_at BIGINT NOT NULL,UNIQUE(generation_id,node_id))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_native_source_assignment (assignment_id VARCHAR(64) PRIMARY KEY,generation_id VARCHAR(64) NOT NULL,native_config_id BIGINT NOT NULL,node_id BIGINT NOT NULL,group_id BIGINT NOT NULL,config_revision BIGINT NOT NULL,native_config_revision BIGINT NOT NULL,stream_id VARCHAR(64) NOT NULL,profile_id VARCHAR(64) NOT NULL,config_digest VARCHAR(64),created_at BIGINT NOT NULL,UNIQUE(generation_id,node_id,config_revision))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_native_source_retirement (generation_id VARCHAR(64) PRIMARY KEY,retirement_intent_id VARCHAR(64) NOT NULL UNIQUE,native_config_id BIGINT NOT NULL,requested_at BIGINT NOT NULL,assignment_set_json LONGTEXT NOT NULL,assignment_set_digest VARCHAR(64) NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS kc_native_source_stop (generation_id VARCHAR(64) NOT NULL,node_id BIGINT NOT NULL,retirement_intent_id VARCHAR(64) NOT NULL,stop_config_version BIGINT NOT NULL,state VARCHAR(32) NOT NULL,PRIMARY KEY(generation_id,node_id))");
    }

    public boolean enabled() { return "true".equals(environment.getProperty("plugin-platform.native-source-measurement-enabled")); }
    public boolean hasAssignmentsForNode(Long nodeId) { Long count=jdbc.queryForObject("SELECT COUNT(*) FROM kc_native_source_assignment WHERE node_id=?",Long.class,nodeId); return count!=null&&count>0; }

    /** Participates after the actual config and generation are saved in the same original create transaction. */
    public void onConfigCreated(CdnDomain domain, SelfHostedDomainConfig config) {
        if(!enabled()) return;
        NativeUsageCaptureService.mandatory();
        NativeResourceIdentity identity=identity(config);
        requireParent(domain, config, identity);
        // A previously reserved/imported creation cannot acquire a causal birth by finishing a later config request.
        if(birthWitnesses!=null&&!birthWitnesses.hasTrackedBirth(identity.generationId))return;
        List<Map<String,Object>> existing=jdbc.queryForList("SELECT * FROM kc_native_source_scope WHERE generation_id=? FOR UPDATE",identity.generationId);
        if(existing.isEmpty()) jdbc.update("INSERT INTO kc_native_source_scope VALUES(?,?,?,?,?,?)",identity.generationId,config.getId(),identity.nativeLocalDomainId,identity.userId,identity.observedFrom,"allocating");
        else requireScope(existing.get(0),identity,config);
        // These are assignments, never fabricated zero coverage before a writer starts.
        for(Long node:jdbc.queryForList("SELECT n.id FROM self_hosted_group_node g JOIN self_hosted_node n ON n.id=g.node_id WHERE g.group_id=? AND n.enabled=1 ORDER BY n.id",Long.class,config.getNodeGroupId()))
            allocate(identity,config,node,null);
        if(birthWitnesses!=null)birthWitnesses.onOriginalConfigCreated(domain,config,identity);
    }

    /** Returns only host-minted identity metadata. Persisted config material is a digest; PEM/keys are never stored here. */
    public JSONObject assignmentForConfig(SelfHostedNode node, CdnDomain domain, SelfHostedDomainConfig config, JSONObject normalizedAgentItem) {
        if(!enabled()) return null;
        return tx.execute(status->{
            NativeResourceIdentity identity=identity(config);
            if(!identity.proven()) return null; // An existing legacy domain cannot acquire a genesis by fetching config.
            requireParent(domain,config,identity);
            List<Map<String,Object>> scopes=jdbc.queryForList("SELECT * FROM kc_native_source_scope WHERE generation_id=? FOR UPDATE",identity.generationId);
            if(scopes.size()!=1) return null;
            requireScope(scopes.get(0),identity,config);
            if(!jdbc.queryForList("SELECT generation_id FROM kc_native_source_retirement WHERE generation_id=?",identity.generationId).isEmpty()) return null;
            Map<String,Object> actualNode=jdbc.queryForMap("SELECT id,enabled FROM self_hosted_node WHERE id=? FOR UPDATE",node.getId());
            if(!Long.valueOf(1).equals(number(actualNode,"enabled"))) throw new IllegalStateException("NATIVE_SOURCE_NODE_DISABLED");
            List<Long> membership=jdbc.queryForList("SELECT node_id FROM self_hosted_group_node WHERE group_id=? AND node_id=? FOR UPDATE",Long.class,config.getNodeGroupId(),node.getId());
            if(membership.size()!=1) throw new IllegalStateException("NATIVE_SOURCE_NODE_ASSIGNMENT_CHANGED");
            JSONObject copy=UsageJson.copy(normalizedAgentItem); copy.remove("sourceMeasurement");
            return allocate(identity,config,node.getId(),UsageJson.hash(UsageJson.canonical(copy)));
        });
    }

    private NativeResourceIdentity identity(SelfHostedDomainConfig config) {
        NativeResourceIdentity identity=generations.requireNativeIdentity(config.getCdnDomainId());
        if(identity.proven()&&(identity.sourceKind!=NativeResourceIdentity.SourceKind.SELF_HOSTED||!config.getId().equals(identity.nativeConfigId)))
            throw new IllegalStateException("NATIVE_SOURCE_CONFIG_GENERATION_MISMATCH");
        return identity;
    }

    private void requireParent(CdnDomain supplied,SelfHostedDomainConfig config,NativeResourceIdentity identity) {
        if(!identity.proven()) throw new IllegalStateException("NATIVE_SOURCE_LEGACY_GENERATION_UNPROVEN");
        // Configuration polling must still work while a financial admission is executing/unknown.
        // The row lock gives the same SQL lock order without promoting an admission into an idle one.
        try { jdbc.update("INSERT INTO kc_native_billing_guard(user_id,active_receipt,admission_token,admission_state) VALUES(?,'','','idle')",identity.userId); }
        catch(org.springframework.dao.DuplicateKeyException exists) { /* existing admission stays intact */ }
        jdbc.queryForMap("SELECT * FROM kc_native_billing_guard WHERE user_id=? FOR UPDATE",identity.userId);
        Long parent=generations.currentParentForNativeConfig(config.getId());
        if(parent==null||!parent.equals(supplied.getId())) throw new IllegalStateException("NATIVE_SOURCE_PARENT_CHANGED");
        Map<String,Object> actualParent=jdbc.queryForMap("SELECT * FROM cdn_domain WHERE id=? FOR UPDATE",parent);
        if(!identity.userId.equals(number(actualParent,"user_id"))||!Objects.equals(supplied.getDomainName(),text(actualParent,"domain_name")))
            throw new IllegalStateException("NATIVE_SOURCE_PARENT_OWNER_CHANGED");
        Map<String,Object> actualConfig=jdbc.queryForMap("SELECT * FROM self_hosted_domain_config WHERE id=? FOR UPDATE",config.getId());
        if(!identity.nativeLocalDomainId.equals(number(actualConfig,"cdn_domain_id"))||!Objects.equals(config.getNodeGroupId(),number(actualConfig,"node_group_id"))||!Objects.equals(config.getDesiredConfigVersion(),number(actualConfig,"desired_config_version")))
            throw new IllegalStateException("NATIVE_SOURCE_CONFIG_CHANGED");
        if(!parent.equals(identity.nativeLocalDomainId)||!identity.nativeRoute.equals(text(actualParent,"route"))) {
            List<Map<String,Object>> links=jdbc.queryForList("SELECT b.id FROM cdn_domain_route_binding b JOIN kc_native_resource_binding g ON g.binding_id=b.id AND g.parent_domain_id=b.domain_id WHERE b.domain_id=? AND b.local_domain_id=? AND b.route=? AND b.user_id=? AND b.status='active' AND g.state='active' AND g.generation_id=? AND g.native_config_id=?",parent,identity.nativeLocalDomainId,identity.nativeRoute,identity.userId,identity.generationId,config.getId());
            if(links.size()!=1) throw new IllegalStateException("NATIVE_SOURCE_CANONICAL_BINDING_REQUIRED");
        }
    }

    private void requireScope(Map<String,Object> row,NativeResourceIdentity identity,SelfHostedDomainConfig config) {
        if(!identity.generationId.equals(text(row,"generation_id"))||!config.getId().equals(number(row,"native_config_id"))||!identity.nativeLocalDomainId.equals(number(row,"native_domain_id"))||!identity.userId.equals(number(row,"user_id"))||identity.observedFrom!=number(row,"birth_observed_from"))
            throw new IllegalStateException("NATIVE_SOURCE_SCOPE_CHANGED");
    }

    private JSONObject allocate(NativeResourceIdentity identity,SelfHostedDomainConfig config,Long node,String digest) {
        List<Map<String,Object>> streams=jdbc.queryForList("SELECT * FROM kc_native_source_stream WHERE generation_id=? AND node_id=? FOR UPDATE",identity.generationId,node);
        if(streams.isEmpty()) {
            jdbc.update("INSERT INTO kc_native_source_stream VALUES(?,?,?,?,?)",UUID.randomUUID().toString(),identity.generationId,node,UUID.randomUUID().toString(),System.currentTimeMillis());
            streams=jdbc.queryForList("SELECT * FROM kc_native_source_stream WHERE generation_id=? AND node_id=?",identity.generationId,node);
        }
        String stream=text(streams.get(0),"stream_id");
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM kc_native_source_assignment WHERE generation_id=? AND node_id=? ORDER BY config_revision DESC LIMIT 1 FOR UPDATE",identity.generationId,node);
        Map<String,Object> previous=rows.isEmpty()?null:rows.get(0);
        boolean changed=previous!=null&&(!config.getDesiredConfigVersion().equals(number(previous,"native_config_revision"))||!config.getNodeGroupId().equals(number(previous,"group_id"))||digest!=null&&text(previous,"config_digest")!=null&&!digest.equals(text(previous,"config_digest")));
        if(previous==null||changed) {
            long revision=previous==null?1:Math.addExact(number(previous,"config_revision"),1);
            String id=UUID.randomUUID().toString();
            jdbc.update("INSERT INTO kc_native_source_assignment VALUES(?,?,?,?,?,?,?,?,?,?,?)",id,identity.generationId,config.getId(),node,config.getNodeGroupId(),revision,config.getDesiredConfigVersion(),stream,PROFILE,digest,System.currentTimeMillis());
            rows=jdbc.queryForList("SELECT * FROM kc_native_source_assignment WHERE assignment_id=?",id);
        }
        Map<String,Object> row=rows.get(0);
        if(!config.getNodeGroupId().equals(number(row,"group_id"))||!stream.equals(text(row,"stream_id"))) throw new IllegalStateException("NATIVE_SOURCE_ASSIGNMENT_CONFLICT");
        if(digest!=null) {
            String old=text(row,"config_digest");
            if(old!=null&&!old.equals(digest)) throw new IllegalStateException("NATIVE_SOURCE_CONFIG_REVISION_REUSED");
            if(old==null) { jdbc.update("UPDATE kc_native_source_assignment SET config_digest=? WHERE assignment_id=? AND config_digest IS NULL",digest,text(row,"assignment_id")); row.put("config_digest",digest); }
        }
        JSONObject result=new JSONObject(true);
        result.put("schemaVersion","1"); result.put("profileId",PROFILE); result.put("assignmentId",text(row,"assignment_id"));
        result.put("generationId",identity.generationId); result.put("nativeConfigId",String.valueOf(config.getId()));
        result.put("nodeId",String.valueOf(node)); result.put("configRevision",String.valueOf(number(row,"config_revision"))); result.put("nativeConfigRevision",String.valueOf(config.getDesiredConfigVersion()));
        result.put("configDigest",digest==null?text(row,"config_digest"):digest); result.put("streamId",stream);
        result.put("hostEpoch",text(streams.get(0),"host_epoch")); result.put("observedFrom",identity.observedFrom);
        result.put("measurementState","awaiting-body-io-observation");
        if(digest!=null&&birthWitnesses!=null)birthWitnesses.recordFirstIssuance(identity,node,result);
        return result;
    }

    /** Freezes every historical assignment. Removing a node from its group cannot evade stop/drain. */
    public boolean beginRetirement(Long physicalDomainId) {
        return tx.execute(status->{
            List<Map<String,Object>> scopes=jdbc.queryForList("SELECT * FROM kc_native_source_scope WHERE native_domain_id=?",physicalDomainId);
            if(scopes.isEmpty()) return false;
            if(scopes.size()!=1) throw new IllegalStateException("NATIVE_SOURCE_RETIREMENT_AMBIGUOUS");
            Map<String,Object> scope=scopes.get(0); String gen=text(scope,"generation_id");
            NativeBillingExecutionReceiptService.lockRetirementAdmission(jdbc,number(scope,"user_id"));
            Long parent=generations.currentParentForNativeConfig(number(scope,"native_config_id"));
            if(parent==null)throw new IllegalStateException("NATIVE_SOURCE_RETIREMENT_PARENT_UNPROVEN");
            List<Map<String,Object>> parents=jdbc.queryForList("SELECT id,user_id FROM cdn_domain WHERE id=? FOR UPDATE",parent);
            if(parents.size()!=1||!number(scope,"user_id").equals(number(parents.get(0),"user_id")))throw new IllegalStateException("NATIVE_SOURCE_RETIREMENT_PARENT_CHANGED");
            // The pre-lock parent lookup is a hint; RR snapshots cannot certify current binding ownership.
            generations.requireCurrentSelfHostedSourceParent(generations.load(gen),parent);
            scope=jdbc.queryForMap("SELECT * FROM kc_native_source_scope WHERE generation_id=? FOR UPDATE",gen);
            if(!jdbc.queryForList("SELECT * FROM kc_native_source_retirement WHERE generation_id=? FOR UPDATE",gen).isEmpty()) return true;
            List<Map<String,Object>> assignments=jdbc.queryForList("SELECT * FROM kc_native_source_assignment WHERE generation_id=? ORDER BY node_id,config_revision,assignment_id FOR UPDATE",gen);
            // Even an empty original assignment set is retained. Absence of writers is not a measured finality proof.
            JSONArray fixed=new JSONArray(); Set<Long> nodes=new TreeSet<>();
            for(Map<String,Object> assignment:assignments) { JSONObject item=new JSONObject(true); for(String key:Arrays.asList("assignment_id","node_id","group_id","config_revision","native_config_revision","stream_id","profile_id","config_digest","created_at")) item.put(key,value(assignment,key)); fixed.add(item); nodes.add(number(assignment,"node_id")); }
            String intent=UUID.randomUUID().toString(),json=UsageJson.canonical(fixed);
            jdbc.update("INSERT INTO kc_native_source_retirement VALUES(?,?,?,?,?,?)",gen,intent,number(scope,"native_config_id"),System.currentTimeMillis(),json,UsageJson.hash(json));
            SelfHostedBodyIoCleanupService cleanup=retirementOwners==null?null:retirementOwners.getIfUnique();
            if(cleanup!=null)cleanup.captureRetirementSnapshot(gen,intent,number(scope,"native_domain_id"),number(scope,"native_config_id"),UsageJson.hash(json));
            for(Long node:nodes) {
                List<Map<String,Object>> present=jdbc.queryForList("SELECT desired_config_version FROM self_hosted_node WHERE id=? FOR UPDATE",node);
                if(present.isEmpty()) { jdbc.update("INSERT INTO kc_native_source_stop VALUES(?,?,?,?,?)",gen,node,intent,0,"NODE_IDENTITY_MISSING"); continue; }
                Long old=number(present.get(0),"desired_config_version"); long next=Math.addExact(old==null?0:old,1);
                jdbc.update("UPDATE self_hosted_node SET desired_config_version=? WHERE id=?",next,node);
                jdbc.update("INSERT INTO kc_native_source_stop VALUES(?,?,?,?,?)",gen,node,intent,next,"STOP_REQUESTED");
            }
            jdbc.update("UPDATE kc_native_source_scope SET state='draining' WHERE generation_id=?",gen);
            return true;
        });
    }

    public JSONArray retirementCommands(SelfHostedNode node) {
        JSONArray result=new JSONArray();
        for(Map<String,Object> row:jdbc.queryForList("SELECT r.*,s.stop_config_version,s.state AS stop_state FROM kc_native_source_stop s JOIN kc_native_source_retirement r ON r.generation_id=s.generation_id AND r.retirement_intent_id=s.retirement_intent_id WHERE s.node_id=? ORDER BY r.requested_at,r.generation_id",node.getId())) {
            JSONObject command=new JSONObject(true); command.put("schemaVersion","1"); command.put("profileId",PROFILE);
            command.put("generationId",text(row,"generation_id")); command.put("retirementIntentId",text(row,"retirement_intent_id"));
            command.put("nativeConfigId",String.valueOf(number(row,"native_config_id"))); command.put("stopConfigVersion",String.valueOf(number(row,"stop_config_version")));
            command.put("stopState",text(row,"stop_state"));
            command.put("assignmentSetDigest",text(row,"assignment_set_digest")); JSONArray own=new JSONArray();
            for(Object item:JSONArray.parseArray(text(row,"assignment_set_json"))) if(String.valueOf(node.getId()).equals(String.valueOf(((JSONObject)item).get("node_id")))) own.add(item);
            command.put("assignments",own); result.add(command);
        }
        return result;
    }

    private static Object value(Map<String,Object> row,String key) { for(Map.Entry<String,Object> entry:row.entrySet()) if(entry.getKey().equalsIgnoreCase(key)) return entry.getValue(); return null; }
    private static String text(Map<String,Object> row,String key) { Object v=value(row,key); return v==null?null:String.valueOf(v); }
    private static Long number(Map<String,Object> row,String key) { String v=text(row,key); return v==null?null:Long.valueOf(v); }
}
