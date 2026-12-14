package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.SelfHostedNode;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.jcraft.jsch.*;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.component.SshTrustSchemaGate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

/** Row-locked SSH trust, exclusive operations and installation audit. */
@Service
public class SshHostKeyTrustService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final SshTrustSchemaGate schemaGate;
    private final SecureRandom random = new SecureRandom();
    private final Semaphore probes = new Semaphore(4);
    private static final long TTL_MS = 300_000L;
    private static final String OWNER_INSTANCE = java.util.UUID.randomUUID().toString();
    private static final String OWNER_RUNTIME = runtimeName();
    private static final long OWNER_STARTED_MS = java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime();
    private static String runtimeName() {
        String name=java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
        return name.length()>255 ? name.substring(0,255) : name;
    }
    private static String confirmedFingerprint(Object value) {
        if (value==null) return null;
        String[] parts=value.toString().split(" ",-1);
        if (parts.length!=2) throw new Rejected("已确认主机密钥格式无效");
        try { return fingerprint(Base64.getDecoder().decode(parts[1])); }
        catch(IllegalArgumentException e) { throw new Rejected("已确认主机密钥格式无效"); }
    }
    public SshHostKeyTrustService(JdbcTemplate db, PlatformTransactionManager manager, SshTrustSchemaGate schemaGate) {
        this.db = db; this.schemaGate=schemaGate; this.tx = new TransactionTemplate(manager); this.tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public void ensureReady() throws BusinessException {
        if (schemaGate==null) throw new BusinessException("SSH 信任表未就绪，请检查 V001 迁移及结构");
        schemaGate.requireReady();
    }
    private void requireSchema() {
        try { ensureReady(); } catch (BusinessException e) { throw new Rejected(e.getMessage()); }
    }
    private static final class Rejected extends RuntimeException {
        Rejected(String message) { super(message); }
    }
    private static String digest(byte[] bytes) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder b = new StringBuilder(64); for (byte x : h) b.append(String.format("%02x", x & 255));
            return b.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    private static String digest(String value) { return digest(value.getBytes(StandardCharsets.UTF_8)); }
    private static String fingerprint(byte[] bytes) {
        try { return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    private static long num(Object v) { return ((Number)v).longValue(); }
    /** All node/trust reads and writes must use the same connection as the row locks. */
    private void requireBoundTransaction() {
        javax.sql.DataSource source = db.getDataSource();
        PlatformTransactionManager manager = tx.getTransactionManager();
        if (source == null || !(manager instanceof org.springframework.jdbc.datasource.DataSourceTransactionManager)
                || ((org.springframework.jdbc.datasource.DataSourceTransactionManager) manager).getDataSource() != source
                || !org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || !org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(source))
            throw new IllegalStateException("节点操作事务未绑定");
        java.sql.Connection connection = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(source);
        try {
            if (!org.springframework.jdbc.datasource.DataSourceUtils.isConnectionTransactional(connection,source)
                    || connection.getAutoCommit())
                throw new IllegalStateException("节点操作事务不匹配");
        } catch (java.sql.SQLException ignored) {
            throw new IllegalStateException("节点操作事务无法核验");
        } finally {
            org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(connection,source);
        }
    }

    private Map<String,Object> lock(long id) {
        requireSchema();
        requireBoundTransaction();
        List<Map<String,Object>> n = db.queryForList("SELECT id,host,ssh_port FROM self_hosted_node WHERE id=? FOR UPDATE", id);
        if (n.size()!=1) throw new Rejected("节点不存在");
        List<Map<String,Object>> t=db.queryForList("SELECT * FROM self_hosted_ssh_trust WHERE node_id=? FOR UPDATE", id);
        if (t.size()!=1) throw new Rejected("历史节点尚未完成隔离核查和安全迁移，SSH 操作已拒绝");
        Map<String,Object> row=n.get(0); row.putAll(t.get(0)); return row;
    }
    /** Called only after a newly inserted node, inside the same transaction. */
    @Transactional(propagation=Propagation.MANDATORY, rollbackFor=Exception.class)
    public void registerNewNode(long nodeId) throws BusinessException {
        ensureReady();
        requireBoundTransaction();
        List<Map<String,Object>> nodes=db.queryForList("SELECT id FROM self_hosted_node WHERE id=? FOR UPDATE",nodeId);
        if (nodes.size()!=1) throw new BusinessException("新节点不存在，不能创建 SSH 信任状态");
        int inserted=db.update("INSERT INTO self_hosted_ssh_trust(node_id) VALUES (?)",nodeId);
        if (inserted!=1) throw new BusinessException("新节点 SSH 信任状态创建失败");
    }
    private static final String[] LEASE_FIELDS = {"operation_state","operation_token_hash","operation_started_ms",
            "operation_owner_instance","operation_owner_runtime","operation_owner_started_ms",
            "operation_endpoint_version","operation_host","operation_port","operation_key_fingerprint"};

    private static void requireIdle(Map<String,Object> row) {
        for (String field : LEASE_FIELDS)
            if (row.get(field) != null) throw new Rejected("节点存在进行中或待恢复的 SSH 操作");
    }

    private static boolean numberEquals(Object value, long expected) {
        return value instanceof Number && ((Number)value).longValue()==expected;
    }

    private static void requireLocalOwner(Map<String,Object> row, String token) {
        if (token == null || !"active".equals(row.get("operation_state"))
                || !digest(token).equals(row.get("operation_token_hash"))
                || !OWNER_INSTANCE.equals(row.get("operation_owner_instance"))
                || !OWNER_RUNTIME.equals(row.get("operation_owner_runtime"))
                || !numberEquals(row.get("operation_owner_started_ms"),OWNER_STARTED_MS))
            throw new Rejected("SSH 操作租约已变化");
    }

    private static boolean validEndpoint(Map<String,Object> row) {
        Object host=row.get("host"), port=row.get("ssh_port"), version=row.get("endpoint_version");
        if (!(host instanceof String) || host.toString().trim().isEmpty()
                || !(port instanceof Number) || num(port)<1 || num(port)>65535
                || !(version instanceof Number) || num(version)<1) return false;
        if (row.get("confirmed_key")==null)
            return row.get("confirmed_host")==null && row.get("confirmed_port")==null;
        return host.equals(row.get("confirmed_host")) && numberEquals(row.get("confirmed_port"),num(port));
    }

    private static boolean sameSnapshot(Map<String,Object> row) {
        if (!validEndpoint(row) || !(row.get("operation_started_ms") instanceof Number)
                || num(row.get("operation_started_ms")) < OWNER_STARTED_MS
                || !row.get("host").equals(row.get("operation_host"))
                || !numberEquals(row.get("operation_port"),num(row.get("ssh_port")))
                || !numberEquals(row.get("operation_endpoint_version"),num(row.get("endpoint_version")))) return false;
        try {
            return java.util.Objects.equals(confirmedFingerprint(row.get("confirmed_key")),
                    row.get("operation_key_fingerprint"));
        } catch (Rejected invalidKey) { return false; }
    }

    private static void requireOwner(Map<String,Object> row, String token) {
        requireLocalOwner(row,token);
        if (!sameSnapshot(row)) throw new Rejected("操作期间节点或主机身份已变化，请核查操作状态");
    }

    // A public snapshot reference only detects a changed selection. Authorization
    // still depends on the operator, CSRF validation and the confirmed host identity.
    private static String endpointRef(long id,Map<String,Object> row) {
        if (!validEndpoint(row) || row.get("confirmed_key")==null) return null;
        String host=row.get("host").toString();
        return digest(id+"|"+num(row.get("endpoint_version"))+"|"+host.length()+":"+host+"|"
                +num(row.get("ssh_port"))+"|"+confirmedFingerprint(row.get("confirmed_key")));
    }

    public String beginInstallOperation(long nodeId, String expected) throws BusinessException {
        if (expected==null || !expected.matches("[0-9a-f]{64}"))
            throw new BusinessException("请刷新页面并核查安装目标");
        return acquire(nodeId, expected);
    }

    public String beginOperation(long nodeId) throws BusinessException {
        return acquire(nodeId, null);
    }

    private String acquire(long nodeId, String expected) throws BusinessException {
        byte[] bytes=new byte[32]; random.nextBytes(bytes);
        String token=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        try { tx.execute(status -> {
            Map<String,Object> r=lock(nodeId); requireIdle(r);
            if (!validEndpoint(r)) throw new Rejected("节点端点信息不完整，请先核查节点配置");
            if (expected!=null && !expected.equals(endpointRef(nodeId,r)))
                throw new Rejected("节点地址、修订号或主机身份已变化，请重新核查");
            int acquired=db.update("UPDATE self_hosted_ssh_trust SET operation_state='active',operation_token_hash=?,operation_started_ms=?,operation_owner_instance=?,operation_owner_runtime=?,operation_owner_started_ms=?,operation_endpoint_version=?,operation_host=?,operation_port=?,operation_key_fingerprint=? WHERE node_id=? AND operation_state IS NULL AND operation_token_hash IS NULL",digest(token),System.currentTimeMillis(),OWNER_INSTANCE,OWNER_RUNTIME,OWNER_STARTED_MS,r.get("endpoint_version"),r.get("host"),r.get("ssh_port"),confirmedFingerprint(r.get("confirmed_key")),nodeId);
            if (acquired!=1) throw new Rejected("未取得节点操作租约");
            return null;
        }); return token; } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }
    private void requireInstallOwner(long id, String token) {
        Map<String,Object> row = lock(id);
        requireOwner(row,token);
        if (row.get("confirmed_key")==null) throw new Rejected("节点主机身份尚未确认");
    }

    /** The credential write and its active owner check must commit on the same connection. */
    public void claimInstallOwned(long id, String token, String newHash) throws BusinessException {
        if (newHash==null || !newHash.matches("[a-f0-9]{64}"))
            throw new BusinessException("无法开始节点安装");
        try {
            tx.execute(status -> {
                requireInstallOwner(id,token);
                int changed=db.update("UPDATE self_hosted_node SET agent_token_hash=?,status='installing',"
                        +"last_error=NULL,update_time=? WHERE id=? AND status NOT IN ('installing','disabled') "
                        +"AND enabled=1 AND (agent_token_hash IS NULL OR LENGTH(agent_token_hash)=0)",
                        newHash, new java.sql.Timestamp(System.currentTimeMillis()),id);
                if (changed!=1) throw new Rejected("节点已停用、正在安装或已有 Agent 凭证，无法开始新安装");
                return null;
            });
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }

    /** A transport return is not proof of success. Never replace a concurrent agent heartbeat. */
    public boolean markInstallPendingOwned(long id, String token, String expectedHash) throws BusinessException {
        if (expectedHash==null || !expectedHash.matches("[a-f0-9]{64}"))
            throw new BusinessException("无法核对本次节点安装");
        try {
            Boolean updated=tx.execute(status -> {
                requireInstallOwner(id,token);
                String actual=db.queryForObject("SELECT agent_token_hash FROM self_hosted_node WHERE id=?", String.class,id);
                if (!expectedHash.equals(actual)) throw new Rejected("节点凭证已变化，安装结果需核查");
                int changed=db.update("UPDATE self_hosted_node SET status='pending',cache_local_fallback=0,update_time=? "
                        +"WHERE id=? AND status='installing' AND enabled=1",
                        new java.sql.Timestamp(System.currentTimeMillis()),id);
                if (changed<0 || changed>1) throw new IllegalStateException("节点状态更新结果不明");
                return changed==1;
            });
            if (updated==null) throw new IllegalStateException("节点状态更新结果不明");
            return updated;
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }

    /** Returns only after the fenced failure transition commits. */
    public boolean markInstallFailedOwned(long nodeId, String token, String detail) throws BusinessException {
        final String bounded = detail == null ? null : detail.substring(0, Math.min(detail.length(), 1000));
        try {
            Boolean changed = tx.execute(status -> {
                Map<String,Object> row = lock(nodeId);
                requireOwner(row, token);
                java.sql.Timestamp now = new java.sql.Timestamp(System.currentTimeMillis());
                int updated = bounded == null
                        ? db.update("UPDATE self_hosted_node SET status='install_failed',update_time=? WHERE id=? AND status='installing'", now, nodeId)
                        : db.update("UPDATE self_hosted_node SET status='install_failed',last_error=?,update_time=? WHERE id=? AND status='installing'", bounded, now, nodeId);
                if (updated != 0 && updated != 1) throw new IllegalStateException("SSH 失败状态更新行数异常");
                return updated == 1;
            });
            if (changed == null) throw new IllegalStateException("SSH 失败状态事务结果未知");
            return changed;
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }



    private static final com.fasterxml.jackson.databind.ObjectMapper RECEIPTS=
            new com.fasterxml.jackson.databind.ObjectMapper()
                    .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** Only the latest completed deployment may authorize the next credential generation. */
    String lastInstallation(long id,String revision) throws BusinessException {
        try {
            List<String> rows=db.queryForList("SELECT evidence FROM self_hosted_ssh_recovery_audit "
                    +"WHERE node_id=? AND prior_state='active' ORDER BY id DESC LIMIT 1",String.class,id);
            if (rows.size()==1 && rows.get(0)!=null && rows.get(0).length()<=1000) {
                com.fasterxml.jackson.databind.JsonNode receipt=RECEIPTS.readTree(rows.get(0));
                String binding=receipt.path("binding").textValue();
                String result=receipt.path("outcome").textValue();
                if (receipt.path("protocol").isInt() && receipt.path("protocol").intValue()==2 &&
                        receipt.path("released").isBoolean() && receipt.path("released").booleanValue() &&
                        ("INSTALLED".equals(result) || "RESTORED".equals(result)) &&
                        revision.equals(receipt.path("revision").textValue()) &&
                        binding!=null && binding.matches("[0-9a-f]{64}") && !binding.matches("0+"))return binding;
            }
        } catch (java.io.IOException | org.springframework.dao.DataAccessException invalid) {
            throw new BusinessException("无法核对上次安装记录，请保留现场核查");
        }
        throw new BusinessException("缺少匹配本版本的已完成安装记录，不能自动重装");
    }

    private static final String CLEAR_OPERATION = "operation_state=NULL,operation_token_hash=NULL,operation_started_ms=NULL,"
            + "operation_owner_instance=NULL,operation_owner_runtime=NULL,operation_owner_started_ms=NULL,"
            + "operation_endpoint_version=NULL,operation_host=NULL,operation_port=NULL,operation_key_fingerprint=NULL";

    private Map<String,Object> installationOwner(NodeInstallSession job,String token) {
        Map<String,Object> row=lock(job.id);
        requireOwner(row,token);
        if (!job.operationHash.equals(row.get("operation_token_hash")) || !job.endpoint.equals(endpointRef(job.id,row))
                || !job.hostKey.equals(row.get("operation_key_fingerprint")))
            throw new Rejected("目标身份或安装操作已变化，请核查现场");
        return row;
    }

    // Use a current read on exactly the same connection. A stale ORM object, a
    // previously authenticated heartbeat or an older credential cannot finish a job.
    private SelfHostedNode currentInstallNode(long nodeId,String expectedHash) {
        SelfHostedNode n=db.queryForObject("SELECT enabled,status,ssh_username,agent_token_hash,last_error,"
                +"last_heartbeat,agent_version,desired_config_version,applied_config_version "
                +"FROM self_hosted_node WHERE id=? FOR UPDATE", (rs,i)->{
            SelfHostedNode value=new SelfHostedNode();
            value.setId(nodeId);
            value.setEnabled(rs.getInt("enabled"));
            value.setStatus(rs.getString("status"));
            value.setSshUsername(rs.getString("ssh_username"));
            value.setAgentTokenHash(rs.getString("agent_token_hash"));
            value.setLastError(rs.getString("last_error"));
            value.setLastHeartbeat(rs.getTimestamp("last_heartbeat"));
            value.setAgentVersion(rs.getString("agent_version"));
            value.setDesiredConfigVersion(rs.getLong("desired_config_version"));
            if (rs.wasNull())value.setDesiredConfigVersion(null);
            value.setAppliedConfigVersion(rs.getLong("applied_config_version"));
            if (rs.wasNull())value.setAppliedConfigVersion(null);
            return value;
        },nodeId);
        if (n==null || !Integer.valueOf(1).equals(n.getEnabled()) || !"root".equals(n.getSshUsername())
                || "disabled".equals(n.getStatus()) || n.getStatus()==null || n.getDesiredConfigVersion()==null
                || n.getDesiredConfigVersion()<0 || n.getDesiredConfigVersion()==Long.MAX_VALUE
                || !java.util.Objects.equals(expectedHash,SelfHostedNodeInstallService.prior(n)))
            throw new Rejected("节点状态或凭证已变化，安装结果需要核查");
        return n;
    }

    private static long requireRunning(SelfHostedNode node) {
        java.util.Date threshold=new java.util.Date(System.currentTimeMillis()-120_000L);
        if (SelfHostedNodeInstallService.installationPendingReason(node,threshold)!=null || node.getDesiredConfigVersion()<=0)
            throw new Rejected("节点最新心跳、服务版本或应用配置不一致");
        return node.getDesiredConfigVersion();
    }

    private static void once(int count) {
        if (count!=1) throw new Rejected("安装记录未能确认，请保留现场");
    }

    private void writeCredential(SelfHostedNode node,String hash,String state) {
        long now=System.currentTimeMillis();
        long revision=Math.max(now,node.getDesiredConfigVersion()+1L);
        once(db.update("UPDATE self_hosted_node SET agent_token_hash=?,status=?,last_error=NULL,"
                +"last_heartbeat=NULL,agent_version=NULL,desired_config_version=?,update_time=? WHERE id=? AND enabled=1",
                hash,state,revision,new java.sql.Timestamp(now),node.getId()));
    }

    /** Only PREPARED permits a single claim. Never put the raw SSH or Agent secret in SQL. */
    void claimPrepared(NodeInstallSession job,String token) throws BusinessException {
        try {
            Boolean applied=tx.execute(status->{
                installationOwner(job,token);
                SelfHostedNode n=currentInstallNode(job.id,job.prior);
                if ("installing".equals(n.getStatus()))throw new Rejected("节点正在安装，请先核查操作状态");
                if (job.prior!=null) requireRunning(n);
                try {
                    if (job.prior!=null && !lastInstallation(job.id,job.revision).equals(job.previous))
                        throw new Rejected("上次安装记录已变化，请重新核对");
                    job.requirePrepared();
                }
                catch (BusinessException e){ throw new Rejected(e.getMessage()); }
                writeCredential(n,job.next,"installing");
                return Boolean.TRUE;
            });
            if (!Boolean.TRUE.equals(applied))throw new IllegalStateException("节点凭证提交结果未知");
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }

    void rollbackCredential(NodeInstallSession job,String token) throws BusinessException {
        try {
            Boolean applied=tx.execute(status->{
                installationOwner(job,token);
                SelfHostedNode n=currentInstallNode(job.id,job.next);
                try { job.requireRestored(); }
                catch (BusinessException e) { throw new Rejected(e.getMessage()); }
                writeCredential(n,job.prior,"pending");
                return Boolean.TRUE;
            });
            if (!Boolean.TRUE.equals(applied))throw new IllegalStateException("节点凭证回退结果未知");
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }

    private static void stillFresh(NodeInstallSession job,boolean released) {
        try { job.requireFresh(released); }
        catch (BusinessException e) { throw new Rejected(e.getMessage()); }
    }

    private static void verifyBeforeCommit(NodeInstallSession job,boolean released) {
        stillFresh(job,released);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void beforeCommit(boolean readOnly) {
                if (readOnly) throw new Rejected("安装记录需要可写事务");
                stillFresh(job,released);
            }
        });
    }

    /** Decision commit happens with the target fence still held. The SQL lease remains active
     * across the acknowledgement. A crash between the two commits never makes the node idle. */
    String recordTerminal(NodeInstallSession job,String token) throws BusinessException {
        try {
            String recorded=tx.execute(status->{
                Map<String,Object> r=installationOwner(job,token);
                boolean restored=job.outcome()==NodeInstallSession.Outcome.RESTORED;
                boolean unchanged=job.outcome()==NodeInstallSession.Outcome.UNCHANGED;
                SelfHostedNode n=currentInstallNode(job.id,restored ? job.prior : job.next);
                long version=unchanged ? 0L : requireRunning(n);
                if (unchanged && (n.getLastHeartbeat()!=null || !"installing".equals(n.getStatus())))
                    throw new Rejected("首次安装状态不一致");
                String evidence;
                try {
                    job.verify(version);
                    evidence=job.evidence(false);
                } catch (BusinessException e) { throw new Rejected(e.getMessage()); }
                if (unchanged) {
                    once(db.update("UPDATE self_hosted_node SET agent_token_hash=NULL,status='install_failed',"
                            +"last_error=?,update_time=? WHERE id=? AND enabled=1 AND status='installing' AND agent_token_hash=?",
                            "安装未执行，请检查目标环境",new java.sql.Timestamp(System.currentTimeMillis()),job.id,job.next));
                }
                once(db.update("INSERT INTO self_hosted_ssh_recovery_audit "
                        +"(node_id,actor_id,session_hash,prior_token_hash,prior_state,owner_instance,owner_runtime,"
                        +"owner_started_ms,endpoint_version,endpoint_host,endpoint_port,endpoint_fingerprint,evidence,created_ms)"
                        +" VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",job.id,job.actor,job.sessionHash,job.operationHash,
                        r.get("operation_state"),r.get("operation_owner_instance"),r.get("operation_owner_runtime"),
                        r.get("operation_owner_started_ms"),r.get("operation_endpoint_version"),r.get("operation_host"),
                        r.get("operation_port"),job.hostKey,evidence,System.currentTimeMillis()));
                verifyBeforeCommit(job,false);
                return evidence;
            });
            if (recorded==null)throw new IllegalStateException("安装记录提交结果未知");
            return recorded;
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }

    void consumeTerminal(NodeInstallSession job,String token,String recorded) throws BusinessException {
        try {
            Boolean consumed=tx.execute(status->{
                installationOwner(job,token);
                SelfHostedNode n=currentInstallNode(job.id,job.outcome()==NodeInstallSession.Outcome.INSTALLED
                        ? job.next : job.prior);
                if (job.outcome()==NodeInstallSession.Outcome.UNCHANGED) {
                    if (!"install_failed".equals(n.getStatus()) || n.getLastHeartbeat()!=null)
                        throw new Rejected("安装结果不一致");
                } else if (requireRunning(n)!=job.checkedVersion())throw new Rejected("应用配置已变化，请核查安装结果");
                String finalEvidence;
                try { finalEvidence=job.evidence(true); }
                catch (BusinessException e) { throw new Rejected(e.getMessage()); }
                once(db.update("UPDATE self_hosted_ssh_recovery_audit SET evidence=? "
                        +"WHERE node_id=? AND prior_token_hash=? AND actor_id=? AND session_hash=? AND owner_instance=? "
                        +"AND prior_state='active' AND endpoint_fingerprint=? AND evidence=?",
                        finalEvidence,job.id,job.operationHash,job.actor,job.sessionHash,OWNER_INSTANCE,job.hostKey,recorded));
                once(db.update("UPDATE self_hosted_ssh_trust SET "+CLEAR_OPERATION+
                        " WHERE node_id=? AND operation_state='active' AND operation_token_hash=? AND operation_owner_instance=?",
                        job.id,job.operationHash,OWNER_INSTANCE));
                verifyBeforeCommit(job,true);
                return Boolean.TRUE;
            });
            if (!Boolean.TRUE.equals(consumed))throw new IllegalStateException("安装终态提交结果未知");
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }


    /** Release only the exact locally owned snapshot. Commit the hold before reporting a mismatch. */
    public void finishOperation(long nodeId,String token,boolean safe) throws BusinessException {
        try {
            Boolean matched=tx.execute(status -> {
                Map<String,Object> row=lock(nodeId);
                requireLocalOwner(row,token);
                boolean unchanged=sameSnapshot(row);
                String set = safe && unchanged ? CLEAR_OPERATION : "operation_state='orphaned'";
                int changed=db.update("UPDATE self_hosted_ssh_trust SET "+set
                        +" WHERE node_id=? AND operation_state='active' AND operation_token_hash=? AND operation_owner_instance=?",
                        nodeId,digest(token),OWNER_INSTANCE);
                if(changed!=1) throw new Rejected("节点操作状态未能确认，请保留现场");
                return unchanged;
            });
            if (!Boolean.TRUE.equals(matched)) throw new BusinessException("节点身份已变化，操作保持锁定，请核查现场");
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }

    @Transactional(propagation=Propagation.MANDATORY, rollbackFor=Exception.class)
    public void beforeNodeStateChange(long nodeId) throws BusinessException {
        try { requireIdle(lock(nodeId)); } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }
    @Transactional(propagation=Propagation.MANDATORY, rollbackFor=Exception.class)
    public void beforeDelete(long nodeId) throws BusinessException {
        try {
            Map<String,Object> row=lock(nodeId); requireIdle(row);
            db.update("DELETE FROM self_hosted_ssh_trust WHERE node_id=?",nodeId);
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }
    @Transactional(propagation=Propagation.MANDATORY, rollbackFor=Exception.class)
    public void beforeEndpointSave(long nodeId, String newHost, int newPort) throws BusinessException {
        try {
            Map<String,Object> row=lock(nodeId); requireIdle(row);
            if (!newHost.equals(row.get("host")) || newPort != (int)num(row.get("ssh_port"))) {
                db.update("UPDATE self_hosted_ssh_trust SET endpoint_version=endpoint_version+1,confirmed_host=NULL,confirmed_port=NULL,confirmed_key=NULL,pending_host=NULL,pending_port=NULL,pending_version=NULL,pending_key=NULL,pending_fingerprint=NULL,pending_challenge_hash=NULL,pending_actor=NULL,pending_session_hash=NULL,pending_expiry_ms=NULL WHERE node_id=?",nodeId);
            }
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }
    private static final class Capture implements HostKeyRepository {
        volatile byte[] key;
        public int check(String host, byte[] presented) { key=presented.clone(); return CHANGED; }
        public void add(HostKey k, UserInfo u) { throw new UnsupportedOperationException(); }
        public void remove(String h,String t) { throw new UnsupportedOperationException(); }
        public void remove(String h,String t,byte[] k) { throw new UnsupportedOperationException(); }
        public String getKnownHostsRepositoryID(){return "capture-and-reject";}
        public HostKey[] getHostKey(){return new HostKey[0];}
        public HostKey[] getHostKey(String h,String t){return new HostKey[0];}
    }
    public JSONObject probe(long nodeId, long actor, String sessionId) throws BusinessException {
        if (sessionId==null || sessionId.isEmpty()) throw new BusinessException("会话不可用");
        if (!probes.tryAcquire()) throw new BusinessException("探测繁忙，请稍后重试");
        String operation=null;
        boolean disconnected=true;
        RemoteInstallLease.Admission admission=null;
        try {
            admission=RemoteInstallLease.admit();
            operation=beginOperation(nodeId);
            final String operationToken=operation;
            Map<String,Object> snapshot=tx.execute(status -> { Map<String,Object> r=lock(nodeId); requireOwner(r,operationToken); return r; });
            String host=(String)snapshot.get("host"); int port=(int)num(snapshot.get("ssh_port"));
            long version=num(snapshot.get("endpoint_version"));
            Capture capture=new Capture(); JSch j=new JSch(); Session session=null;
            try {
                session=j.getSession("host-key-probe",host,port);
                session.setHostKeyRepository(capture); session.setConfig("StrictHostKeyChecking","yes");
                session.setConfig("PreferredAuthentications","none");
                session.connect(15_000);
                throw new Rejected("探测未按预期拒绝认证");
            } catch (JSchException expected) {
                if (capture.key==null) throw new Rejected("无法获取 SSH 主机密钥");
            } catch (Exception e) {
                if (e instanceof Rejected) throw (Rejected)e;
                throw new Rejected("SSH 主机密钥探测失败");
            } finally {
                disconnected=RemoteInstallLease.disconnectSessionBounded(session);
            }
            if (!disconnected) throw new Rejected("主机身份探测未能断开连接，请核查操作状态");
            HostKey key;
            try { key=new HostKey(host,capture.key); } catch (JSchException e) { throw new Rejected("不支持的 SSH 主机密钥"); }
            String publicKey=key.getType()+" "+key.getKey(); String fp=fingerprint(capture.key);
            byte[] nonce=new byte[32]; random.nextBytes(nonce);
            String challenge=Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
            tx.execute(status -> {
                Map<String,Object> fresh=lock(nodeId); requireOwner(fresh,operationToken);
                if (!host.equals(fresh.get("host")) || port!=(int)num(fresh.get("ssh_port")) || version!=num(fresh.get("endpoint_version"))) throw new Rejected("节点地址已变化，请重新探测");
                db.update("UPDATE self_hosted_ssh_trust SET pending_host=?,pending_port=?,pending_version=?,pending_key=?,pending_fingerprint=?,pending_challenge_hash=?,pending_actor=?,pending_session_hash=?,pending_expiry_ms=? WHERE node_id=?", host,port,version,publicKey,fp,digest(challenge),actor,digest(sessionId),System.currentTimeMillis()+TTL_MS,nodeId);
                return null;
            });
            JSONObject result=new JSONObject(); result.put("host",host); result.put("port",port);
            result.put("algorithm",key.getType()); result.put("fingerprint",fp); result.put("challenge",challenge); return result;
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
        finally {
            try { if (operation!=null) finishOperation(nodeId,operation,disconnected); }
            finally { if (admission!=null) admission.close(); probes.release(); }
        }
    }
    public void confirm(long nodeId, long actor, String sessionId, String challenge, String input) throws BusinessException {
        if (sessionId==null || challenge==null || input==null || challenge.length()>256 || input.length()>128) throw new BusinessException("确认参数无效");
        try {
            tx.execute(status -> {
                Map<String,Object> r=lock(nodeId); requireIdle(r);
                if (r.get("pending_key")==null || r.get("pending_expiry_ms")==null || System.currentTimeMillis()>num(r.get("pending_expiry_ms")) ||
                    r.get("pending_actor")==null || actor!=num(r.get("pending_actor")) || !digest(sessionId).equals(r.get("pending_session_hash")) ||
                    !digest(challenge).equals(r.get("pending_challenge_hash")) || !input.trim().equals(r.get("pending_fingerprint")) ||
                    !r.get("host").equals(r.get("pending_host")) || num(r.get("ssh_port"))!=num(r.get("pending_port")) || num(r.get("endpoint_version"))!=num(r.get("pending_version"))) throw new Rejected("确认信息无效或已过期，请重新探测");
                db.update("UPDATE self_hosted_ssh_trust SET confirmed_host=pending_host,confirmed_port=pending_port,confirmed_key=pending_key,pending_host=NULL,pending_port=NULL,pending_version=NULL,pending_key=NULL,pending_fingerprint=NULL,pending_challenge_hash=NULL,pending_actor=NULL,pending_session_hash=NULL,pending_expiry_ms=NULL WHERE node_id=?",nodeId);
                return null;
            });
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }
    /** A display-only projection. Starting an operation always repeats the transaction and trust checks. */
    public Map<Long,String> operationSummary() {
        try {
            Map<Long,String> result=new java.util.HashMap<>();
            db.query("SELECT node_id,operation_state,operation_token_hash IS NULL AS free_token,"
                    +"confirmed_key IS NOT NULL AS confirmed FROM self_hosted_ssh_trust",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs->{
                String value=rs.getString("operation_state");
                String state="unknown";
                if (value==null && rs.getBoolean("free_token")) {
                    state=rs.getBoolean("confirmed") ? "idle" : "unconfirmed";
                } else if ("active".equals(value) || "orphaned".equals(value))state=value;
                result.put(rs.getLong("node_id"),state);
            });
            return result;
        } catch (org.springframework.dao.DataAccessException unavailable) {
            return java.util.Collections.emptyMap();
        }
    }

    /** Metadata identifies an attempt; it does not prove process or target liveness. */
    public JSONObject operationStatus(long nodeId) throws BusinessException {
        try { return tx.execute(status -> {
            Map<String,Object> r=lock(nodeId); JSONObject out=new JSONObject();
            if (r.get("operation_state")==null) {
                requireIdle(r);
                out.put("state","idle");
                out.put("host",r.get("host"));
                out.put("port",r.get("ssh_port"));
                out.put("endpointVersion",String.valueOf(r.get("endpoint_version")));
                out.put("endpointRef",endpointRef(nodeId,r));
                return out;
            }
            out.put("state",r.get("operation_state")); out.put("operationRef",r.get("operation_token_hash"));
            out.put("ownerInstance",r.get("operation_owner_instance")); out.put("ownerRuntime",r.get("operation_owner_runtime"));
            out.put("ownerStartedMs",r.get("operation_owner_started_ms")); out.put("operationStartedMs",r.get("operation_started_ms"));
            out.put("endpointVersion",r.get("operation_endpoint_version")); out.put("host",r.get("operation_host"));
            out.put("port",r.get("operation_port")); out.put("keyFingerprint",r.get("operation_key_fingerprint"));
            return out;
        }); } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }
    /** Fail-closed placeholder: manual text is not accepted as isolation proof. */
    public void recoverOrphan(long nodeId, long actor, String sessionId, String operationRef,
                              String evidence, String acknowledgement, String activeAcknowledgement) throws BusinessException {
        if (sessionId==null || sessionId.isEmpty() || operationRef==null || !operationRef.matches("[a-f0-9]{64}") ||
            evidence==null || evidence.trim().length()<20 || evidence.length()>1000 ||
            !"已确认目标停机且原操作进程终止".equals(acknowledgement)) throw new BusinessException("恢复需要操作引用、完整的现场证据和明确确认");
        try { tx.execute(status -> {
            Map<String,Object> r=lock(nodeId); String state=(String)r.get("operation_state");
            if ((!"orphaned".equals(state) && !"active".equals(state)) || !operationRef.equals(r.get("operation_token_hash")))
                throw new Rejected("操作已变化或不存在，请重新查询状态");
            if (r.get("operation_host")==null || r.get("operation_port")==null || r.get("operation_endpoint_version")==null ||
                !r.get("operation_host").equals(r.get("host")) || num(r.get("operation_port"))!=num(r.get("ssh_port")) ||
                num(r.get("operation_endpoint_version"))!=num(r.get("endpoint_version")))
                throw new Rejected("操作端点或修订已变化，不能使用此恢复请求");
            // A synchronous proof cannot be transferred to an HTTP orphan-recovery request.
            // A human-entered statement cannot prove that an old remote shell stopped.
            throw new Rejected("尚无可信目标隔离证明，操作状态保持锁定；请执行受控现场核查流程");
        }); } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }
    /** Caller must already hold the node row lock and transaction until authentication finishes. */
    @Transactional(propagation=Propagation.MANDATORY, rollbackFor=Exception.class)
    public String trustedPinUnderLock(long nodeId, String host, int port, String operationToken) throws BusinessException {
        try {
            Map<String,Object> r=lock(nodeId); requireOwner(r,operationToken);
            if (!host.equals(r.get("host")) || port!=(int)num(r.get("ssh_port")) || !host.equals(r.get("confirmed_host")) || r.get("confirmed_port")==null || port!=(int)num(r.get("confirmed_port")) || r.get("confirmed_key")==null) throw new Rejected("SSH 主机密钥尚未独立确认或节点地址已变化");
            return (String)r.get("confirmed_key");
        } catch (Rejected e) { throw new BusinessException(e.getMessage()); }
    }
}
