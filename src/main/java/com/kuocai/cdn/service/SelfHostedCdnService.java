package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.kuocai.cdn.api.tencent.dns.CreateRecordResponse;
import com.kuocai.cdn.api.tencent.dns.TencentApi;
import com.kuocai.cdn.api.tencent.dns.dto.CreateRecordDTO;
import com.kuocai.cdn.api.tencent.dns.dto.DeleteRecordDTO;
import com.kuocai.cdn.api.tencent.dns.properties.TencentDns;
import com.kuocai.cdn.dao.CdnDomainDao;
import com.kuocai.cdn.dao.SelfHostedDomainConfigDao;
import com.kuocai.cdn.dao.SelfHostedCacheJobDao;
import com.kuocai.cdn.dao.SelfHostedCacheJobNodeDao;
import com.kuocai.cdn.dao.SelfHostedGroupNodeDao;
import com.kuocai.cdn.dao.SelfHostedNodeDao;
import com.kuocai.cdn.dao.SelfHostedNodeGroupDao;
import com.kuocai.cdn.dao.SelfHostedPortForwardDao;
import com.kuocai.cdn.dto.SelfHostedApplyResultRequest;
import com.kuocai.cdn.dto.SelfHostedCacheResultRequest;
import com.kuocai.cdn.dto.SelfHostedDiskInfo;
import com.kuocai.cdn.dto.SelfHostedGroupSaveRequest;
import com.kuocai.cdn.dto.SelfHostedHeartbeatRequest;
import com.kuocai.cdn.dto.SelfHostedNodeSaveRequest;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.entity.SelfHostedCacheJob;
import com.kuocai.cdn.entity.SelfHostedCacheJobNode;
import com.kuocai.cdn.entity.SelfHostedDomainConfig;
import com.kuocai.cdn.entity.SelfHostedGroupNode;
import com.kuocai.cdn.entity.SelfHostedNode;
import com.kuocai.cdn.entity.SelfHostedNodeGroup;
import com.kuocai.cdn.entity.SelfHostedPortForward;
import com.kuocai.cdn.enumeration.domainmerage.CdnRoute;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.util.AliyunIcpComplianceProbe;
import com.kuocai.cdn.util.Assert;
import com.kuocai.cdn.util.ConfigureRsaUtils;
import com.kuocai.cdn.util.SelfHostedDomainValidator;
import com.kuocai.cdn.util.SelfHostedOriginValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Slf4j
@Service
public class SelfHostedCdnService {
    public static final long DNS_RECORD_TTL_SECONDS = 600L;

    private static final Pattern HOST_PATTERN = Pattern.compile("^[a-zA-Z0-9._:-]{1,255}$");
    private static final Pattern USER_PATTERN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_-]{0,63}$");
    private static final Pattern LABEL_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$");
    private static final long OFFLINE_AFTER_MS = 90_000L;
    private static final long CACHE_JOB_TIMEOUT_MS = 10 * 60_000L;
    private static final long CONFIG_APPLY_POLL_MS = 1_000L;
    private static final String LEGACY_COVERAGE = "legacy";
    private static final String DEFAULT_CACHE_DISK_MOUNT = "/";
    private static final int DEFAULT_CACHE_MAX_SIZE_GB = 50;
    private static final int DEFAULT_CACHE_CLEANUP_AGE_DAYS = 7;
    private static final int DEFAULT_CACHE_CLEANUP_MIN_HITS = 1;
    private static final String PORT_FORWARD_AGENT_MIN_VERSION = "1.2.0";
    private static final String PORT_FORWARD_OLD_AGENT_WARNING =
            "当前节点 Agent 版本过低，端口转发未下发，请重新安装 Agent";
    private static final String PORT_FORWARD_UNKNOWN_AGENT_WARNING =
            "节点 Agent 尚未上报版本，端口转发暂未下发";
    private static final String PORT_FORWARD_RELOAD_WARNING =
            "当前节点 Nginx 重载端口转发配置失败，请重新安装 Agent";
    private static final String PORT_FORWARD_COMPATIBILITY_RESET_AGENT_VERSION = "1.5.12";
    private static final int SHARED_CACHE_SLICE_SIZE_MB = 16;
    private static final List<String> GROUP_COVERAGES = Arrays.asList(
            LEGACY_COVERAGE, "mainland", "overseas", "global");

    private org.springframework.jdbc.core.JdbcTemplate applyResultJdbc;
    private org.mybatis.spring.SqlSessionTemplate applyResultSessions;
    private org.springframework.transaction.support.TransactionTemplate applyResultTransaction;

    @Autowired(required=false)
    public void setApplyResultTransaction(org.springframework.jdbc.core.JdbcTemplate jdbc,
                                          org.mybatis.spring.SqlSessionTemplate sessions,
                                          org.springframework.transaction.PlatformTransactionManager manager) {
        this.applyResultJdbc = jdbc;
        this.applyResultSessions = sessions;
        this.applyResultTransaction = new org.springframework.transaction.support.TransactionTemplate(manager);
        this.applyResultTransaction.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private static final class ApplyIdentityRejected extends RuntimeException { }
    private static final class ApplyOutcome {
        final SelfHostedNode before;
        final SelfHostedNode after;
        ApplyOutcome(SelfHostedNode before, SelfHostedNode after) { this.before = before; this.after = after; }
    }

    private static QueryWrapper<SelfHostedNode> applyResultProjection(Long nodeId) {
        return new QueryWrapper<SelfHostedNode>()
                .select("id", "enabled", "status", "agent_version", "desired_config_version",
                        "applied_config_version", "cache_storage_key", "cache_storage_writer",
                        "cache_local_fallback", "last_error", "update_time")
                .eq("id", nodeId);
    }
    private final SelfHostedNodeDao nodeDao;
    private final SelfHostedNodeGroupDao groupDao;
    private final SelfHostedGroupNodeDao groupNodeDao;
    private final SelfHostedDomainConfigDao domainConfigDao;
    private final SelfHostedCacheJobDao cacheJobDao;
    private final SelfHostedCacheJobNodeDao cacheJobNodeDao;
    private final CdnDomainDao cdnDomainDao;
    private final SelfHostedPortForwardDao portForwardDao;
    private final SecureRandom secureRandom = new SecureRandom();
    private SelfHostedNodeTelemetryService telemetryService;
    private SshHostKeyTrustService sshHostKeyTrustService;
    @Autowired public void setSshHostKeyTrustService(SshHostKeyTrustService value) { this.sshHostKeyTrustService = value; }
    private NativeResourceGenerationService generations;
    private SelfHostedSourceAssignmentService sourceAssignments;
    private CdnDomainRouteBindingService sourceBindings;
    @Autowired(required=false) public void setSourceBindings(CdnDomainRouteBindingService value){this.sourceBindings=value;}
    @Autowired(required=false) public void setGenerations(NativeResourceGenerationService value){this.generations=value;}
    @Autowired(required=false) public void setSourceAssignments(SelfHostedSourceAssignmentService value){this.sourceAssignments=value;}

    public SelfHostedCdnService(SelfHostedNodeDao nodeDao,
                                SelfHostedNodeGroupDao groupDao,
                                SelfHostedGroupNodeDao groupNodeDao,
                                SelfHostedDomainConfigDao domainConfigDao,
                                SelfHostedCacheJobDao cacheJobDao,
                                SelfHostedCacheJobNodeDao cacheJobNodeDao,
                                CdnDomainDao cdnDomainDao,
                                SelfHostedPortForwardDao portForwardDao) {
        this.nodeDao = nodeDao;
        this.groupDao = groupDao;
        this.groupNodeDao = groupNodeDao;
        this.domainConfigDao = domainConfigDao;
        this.cacheJobDao = cacheJobDao;
        this.cacheJobNodeDao = cacheJobNodeDao;
        this.cdnDomainDao = cdnDomainDao;
        this.portForwardDao = portForwardDao;
    }

    @Autowired
    public void setTelemetryService(SelfHostedNodeTelemetryService telemetryService) {
        this.telemetryService = telemetryService;
    }

    public List<SelfHostedNode> listNodes() {
        List<SelfHostedNode> nodes = nodeDao.selectList(new QueryWrapper<SelfHostedNode>().orderByDesc("id"));
        Date now = new Date();
        for (SelfHostedNode node : nodes) {
            if (node.getEnabled() != null && node.getEnabled() == 0) {
                node.setStatus("disabled");
            } else if (node.getLastHeartbeat() != null
                    && now.getTime() - node.getLastHeartbeat().getTime() > OFFLINE_AFTER_MS) {
                node.setStatus("offline");
                node.setRxRateBps(0L);
                node.setTxRateBps(0L);
            }
        }
        return nodes;
    }

    public List<JSONObject> listNodeViews() {
        List<JSONObject> result = new ArrayList<>();
        List<SelfHostedNode> nodes=listNodes();
        if (nodes.isEmpty())return result;
        java.util.Map<Long,String> operations=sshHostKeyTrustService==null ? java.util.Collections.emptyMap()
                : sshHostKeyTrustService.operationSummary();
        for (SelfHostedNode node : nodes) {
            JSONObject view=toNodeView(node);
            view.put("sshOperationState",operations.getOrDefault(node.getId(),"unknown"));
            result.add(view);
        }
        return result;
    }

    public JSONObject nodeView(Long id) throws BusinessException {
        SelfHostedNode node = getNode(id);
        if (node.getEnabled() != null && node.getEnabled() == 0) {
            node.setStatus("disabled");
        } else if (node.getLastHeartbeat() != null
                && System.currentTimeMillis() - node.getLastHeartbeat().getTime() > OFFLINE_AFTER_MS) {
            node.setStatus("offline");
            node.setRxRateBps(0L);
            node.setTxRateBps(0L);
        }
        return toNodeView(node);
    }

    private JSONObject toNodeView(SelfHostedNode node) {
        JSONObject item = (JSONObject) JSON.toJSON(node);
        item.remove("sshPasswordCipher");
        item.remove("agentTokenHash");
        item.remove("detectedDisksJson");
        String cacheDiskMount = normalizeStoredCacheDiskMount(node.getCacheDiskMount());
        item.put("cacheDiskMount", cacheDiskMount);
        item.put("cacheDirectory", cacheDirectory(cacheDiskMount));
        item.put("cacheMaxSizeGb", valueOrDefault(node.getCacheMaxSizeGb(), DEFAULT_CACHE_MAX_SIZE_GB));
        item.put("cacheCleanupEnabled", valueOrDefault(node.getCacheCleanupEnabled(), 1));
        item.put("cacheCleanupAgeDays", valueOrDefault(
                node.getCacheCleanupAgeDays(), DEFAULT_CACHE_CLEANUP_AGE_DAYS));
        item.put("cacheCleanupMinHits", valueOrDefault(
                node.getCacheCleanupMinHits(), DEFAULT_CACHE_CLEANUP_MIN_HITS));
        item.put("detectedDisks", parseDetectedDisks(node.getDetectedDisksJson()));
        item.put("passwordConfigured", !Assert.isEmpty(node.getSshPasswordCipher()));
        item.put("agentCredentialConfigured",node.getAgentTokenHash()!=null && !node.getAgentTokenHash().isEmpty());
        if (isPortForwardCompatibilityError(node.getLastError())) {
            item.put("portForwardWarning", portForwardCompatibilityWarning(node));
            item.remove("lastError");
        }
        List<SelfHostedGroupNode> relations = groupNodeDao.selectList(
                new QueryWrapper<SelfHostedGroupNode>().eq("node_id", node.getId()).orderByAsc("id"));
        List<Long> groupIds = new ArrayList<>();
        List<String> groupNames = new ArrayList<>();
        if (!relations.isEmpty()) {
            for (SelfHostedGroupNode relation : relations) {
                SelfHostedNodeGroup group = groupDao.selectById(relation.getGroupId());
                if (group != null) {
                    groupIds.add(group.getId());
                    groupNames.add(group.getGroupName());
                }
            }
            if (!groupIds.isEmpty()) {
                item.put("groupId", groupIds.get(0));
                item.put("groupIds", groupIds);
                item.put("groupName", String.join("、", groupNames));
            }
        }
        SharedCacheRole sharedCacheRole = sharedCacheRole(node);
        item.put("sharedCacheEnabled", sharedCacheRole.enabled);
        item.put("sharedCacheLeader", sharedCacheRole.leader);
        item.put("sharedCacheLeaderId", sharedCacheRole.leaderNodeId);
        item.put("sharedCacheLeaderName", sharedCacheRole.leaderName);
        item.put("sharedCacheLeaderHost", sharedCacheRole.leaderHost);
        boolean localFallback = requiresLocalCacheFallback(node, cacheDiskMount);
        String activeMount = sharedCacheRole.enabled && !sharedCacheRole.leader || localFallback
                ? DEFAULT_CACHE_DISK_MOUNT : cacheDiskMount;
        item.put("cacheLocalFallback", localFallback);
        item.put("activeCacheDirectory", cacheDirectory(activeMount));
        return item;
    }

    public List<SelfHostedNodeGroup> listGroups() {
        return groupDao.selectList(new QueryWrapper<SelfHostedNodeGroup>().orderByDesc("is_default").orderByAsc("id"));
    }

    public SelfHostedNodeGroup defaultGroup() throws BusinessException {
        SelfHostedNodeGroup group = groupDao.selectOne(new QueryWrapper<SelfHostedNodeGroup>()
                .eq("coverage", LEGACY_COVERAGE).eq("is_default", 1)
                .eq("status", "enabled").last("LIMIT 1"));
        if (group == null) {
            group = groupDao.selectOne(new QueryWrapper<SelfHostedNodeGroup>()
                    .eq("is_default", 1).eq("status", "enabled").last("LIMIT 1"));
        }
        if (group == null) {
            throw new BusinessException("请先创建并启用一个默认自建 CDN 节点组");
        }
        return group;
    }

    public SelfHostedNodeGroup defaultGroup(String route) throws BusinessException {
        String coverage = CdnRoute.selfHostedCoverage(route);
        if (coverage == null) {
            return defaultGroup();
        }
        SelfHostedNodeGroup group = groupDao.selectOne(new QueryWrapper<SelfHostedNodeGroup>()
                .eq("coverage", coverage).eq("is_default", 1)
                .eq("status", "enabled").last("LIMIT 1"));
        if (group == null) {
            throw new BusinessException("请先创建并启用一个“" + coverageName(coverage) + "”默认节点组");
        }
        return group;
    }

    @Transactional(rollbackFor = Exception.class)
    public SelfHostedNode saveNode(SelfHostedNodeSaveRequest request) throws BusinessException {
        validateNode(request);
        if (sshHostKeyTrustService == null) throw new BusinessException("SSH 信任组件不可用");
        sshHostKeyTrustService.ensureReady();
        if (request.getId() != null) {
            sshHostKeyTrustService.beforeEndpointSave(request.getId(), request.getHost().trim(), normalizePort(request.getSshPort()));
        }
        SelfHostedNode node = request.getId() == null ? null : nodeDao.selectById(request.getId());
        if (request.getId() != null && node == null) {
            throw new BusinessException("节点不存在");
        }
        QueryWrapper<SelfHostedNode> duplicate = new QueryWrapper<SelfHostedNode>()
                .eq("host", request.getHost().trim()).eq("ssh_port", normalizePort(request.getSshPort()));
        if (request.getId() != null) {
            duplicate.ne("id", request.getId());
        }
        if (nodeDao.selectCount(duplicate) > 0) {
            throw new BusinessException("该 IP 和 SSH 端口已存在");
        }
        String previousStorageKey = normalizeStoredCacheStorageKey(
                node == null ? null : node.getCacheStorageKey());
        Date now = new Date();
        if (node == null) {
            node = new SelfHostedNode();
            node.setCreateTime(now);
            node.setStatus("pending");
            node.setDesiredConfigVersion(0L);
            node.setAppliedConfigVersion(0L);
            node.setRxBytes(0L);
            node.setTxBytes(0L);
            node.setRxRateBps(0L);
            node.setTxRateBps(0L);
            node.setCacheBytes(0L);
            node.setCacheDiskMount(DEFAULT_CACHE_DISK_MOUNT);
            node.setCacheStorageWriter(0);
            node.setCacheLocalFallback(0);
            node.setCacheMaxSizeGb(DEFAULT_CACHE_MAX_SIZE_GB);
            node.setCacheCleanupEnabled(1);
            node.setCacheCleanupAgeDays(DEFAULT_CACHE_CLEANUP_AGE_DAYS);
            node.setCacheCleanupMinHits(DEFAULT_CACHE_CLEANUP_MIN_HITS);
        }
        node.setNodeName(request.getNodeName().trim());
        node.setHost(request.getHost().trim());
        node.setSshPort(normalizePort(request.getSshPort()));
        node.setSshUsername(request.getSshUsername().trim());
        if (request.getSshPassword() != null && !request.getSshPassword().isEmpty()) {
            Map<String, String> secret = new HashMap<>();
            secret.put("password", request.getSshPassword());
            node.setSshPasswordCipher(ConfigureRsaUtils.encryptConfigStr(secret));
        }
        node.setRegion(trim(request.getRegion()));
        node.setWeight(request.getWeight() == null ? 100 : request.getWeight());
        node.setEnabled(request.getEnabled() == null ? 1 : request.getEnabled());
        String requestedCacheMount = request.getCacheDiskMount() == null
                ? normalizeStoredCacheDiskMount(node.getCacheDiskMount()) : request.getCacheDiskMount();
        node.setCacheDiskMount(normalizeCacheDiskMount(
                requestedCacheMount, node.getCacheDiskMount(), node.getDetectedDisksJson()));
        if (request.getCacheDiskMount() != null) {
            // Saving the mount is the operator's explicit request to retry it after fixing OSSFS.
            node.setCacheLocalFallback(0);
        }
        if (request.getCacheStorageKey() != null) {
            node.setCacheStorageKey(normalizeCacheStorageKey(request.getCacheStorageKey()));
        }
        String storageKey = normalizeStoredCacheStorageKey(node.getCacheStorageKey());
        if (request.getCacheStorageWriter() != null) {
            node.setCacheStorageWriter(request.getCacheStorageWriter() == 1 ? 1 : 0);
        }
        if (storageKey == null) {
            if (request.getCacheStorageWriter() != null && request.getCacheStorageWriter() == 1) {
                throw new BusinessException("设置首选写入节点前请先填写共享存储标识");
            }
            node.setCacheStorageWriter(0);
        }
        node.setCacheMaxSizeGb(request.getCacheMaxSizeGb() == null
                ? valueOrDefault(node.getCacheMaxSizeGb(), DEFAULT_CACHE_MAX_SIZE_GB)
                : request.getCacheMaxSizeGb());
        node.setCacheCleanupEnabled(request.getCacheCleanupEnabled() == null
                ? valueOrDefault(node.getCacheCleanupEnabled(), 1)
                : (request.getCacheCleanupEnabled() == 0 ? 0 : 1));
        node.setCacheCleanupAgeDays(request.getCacheCleanupAgeDays() == null
                ? valueOrDefault(node.getCacheCleanupAgeDays(), DEFAULT_CACHE_CLEANUP_AGE_DAYS)
                : request.getCacheCleanupAgeDays());
        node.setCacheCleanupMinHits(request.getCacheCleanupMinHits() == null
                ? valueOrDefault(node.getCacheCleanupMinHits(), DEFAULT_CACHE_CLEANUP_MIN_HITS)
                : request.getCacheCleanupMinHits());
        node.setRemark(trim(request.getRemark()));
        node.setUpdateTime(now);
        if (node.getId() == null) {
            nodeDao.insert(node);
            sshHostKeyTrustService.registerNewNode(node.getId());
        } else {
            nodeDao.updateById(node);
            int endpointRows = nodeDao.update(null, new UpdateWrapper<SelfHostedNode>()
                    .eq("id", node.getId()).set("host", node.getHost()).set("ssh_port", node.getSshPort())
                    .set("ssh_username", node.getSshUsername()).set("ssh_password_cipher", node.getSshPasswordCipher()));
            if (endpointRows < 0 || endpointRows > 1) throw new BusinessException("节点地址更新失败");
        }
        if (storageKey != null && Integer.valueOf(1).equals(node.getCacheStorageWriter())) {
            nodeDao.update(null, new UpdateWrapper<SelfHostedNode>()
                    .eq("cache_storage_key", storageKey).ne("id", node.getId())
                    .set("cache_storage_writer", 0).set("update_time", now));
        }
        List<SelfHostedGroupNode> oldRelations = groupNodeDao.selectList(
                new QueryWrapper<SelfHostedGroupNode>().eq("node_id", node.getId()));
        Set<Long> targetGroupIds = new LinkedHashSet<>();
        if (request.getGroupIds() != null) {
            for (Long groupId : request.getGroupIds()) {
                if (groupId != null) {
                    targetGroupIds.add(groupId);
                }
            }
        }
        if (targetGroupIds.isEmpty() && request.getGroupId() != null) {
            targetGroupIds.add(request.getGroupId());
        }
        if (targetGroupIds.isEmpty()) {
            targetGroupIds.add(defaultGroup().getId());
        }
        groupNodeDao.delete(new QueryWrapper<SelfHostedGroupNode>().eq("node_id", node.getId()));
        for (Long targetGroupId : targetGroupIds) {
            assignNode(node.getId(), targetGroupId);
        }
        for (SelfHostedGroupNode oldRelation : oldRelations) {
            if (!targetGroupIds.contains(oldRelation.getGroupId())) {
                bumpGroupVersion(oldRelation.getGroupId());
            }
        }
        bumpStorageMembers(previousStorageKey);
        if (!java.util.Objects.equals(previousStorageKey, storageKey)) {
            bumpStorageMembers(storageKey);
        }
        return nodeDao.selectById(node.getId());
    }

    @Transactional(rollbackFor = Exception.class)
    public SelfHostedNodeGroup saveGroup(SelfHostedGroupSaveRequest request) throws BusinessException {
        if (request == null || Assert.isEmpty(request.getGroupName()) || Assert.isEmpty(request.getCnameLabel())) {
            throw new BusinessException("节点组名称和 CNAME 标签不能为空");
        }
        String label = request.getCnameLabel().trim().toLowerCase();
        if (!LABEL_PATTERN.matcher(label).matches()) {
            throw new BusinessException("CNAME 标签格式不正确");
        }
        QueryWrapper<SelfHostedNodeGroup> duplicate = new QueryWrapper<SelfHostedNodeGroup>()
                .and(wrapper -> wrapper.eq("group_name", request.getGroupName().trim())
                        .or().eq("cname_label", label));
        if (request.getId() != null) {
            duplicate.ne("id", request.getId());
        }
        if (groupDao.selectCount(duplicate) > 0) {
            throw new BusinessException("节点组名称或调度标签已存在");
        }
        SelfHostedNodeGroup group = request.getId() == null ? null : groupDao.selectById(request.getId());
        if (request.getId() != null && group == null) {
            throw new BusinessException("节点组不存在");
        }
        String coverage = normalizeCoverage(request.getCoverage(), group);
        Date now = new Date();
        if (group == null) {
            group = new SelfHostedNodeGroup();
            group.setCreateTime(now);
        }
        group.setGroupName(request.getGroupName().trim());
        group.setCnameLabel(label);
        group.setCoverage(coverage);
        // Shared storage is a per-node property because one scheduling group may contain nodes
        // backed by several independent disks or object-storage mounts.
        group.setSharedCacheEnabled(0);
        group.setIsDefault(request.getIsDefault() == null ? 0 : request.getIsDefault());
        group.setStatus(Assert.isEmpty(request.getStatus()) ? "enabled" : request.getStatus());
        group.setRemark(trim(request.getRemark()));
        group.setUpdateTime(now);
        if (group.getIsDefault() == 1) {
            groupDao.update(null, new UpdateWrapper<SelfHostedNodeGroup>()
                    .eq("coverage", coverage).set("is_default", 0));
        }
        if (group.getId() == null) {
            groupDao.insert(group);
        } else {
            groupDao.updateById(group);
        }
        if (request.getNodeIds() != null) {
            groupNodeDao.delete(new QueryWrapper<SelfHostedGroupNode>().eq("group_id", group.getId()));
            for (Long nodeId : request.getNodeIds()) {
                assignNode(nodeId, group.getId());
            }
        }
        bumpGroupVersion(group.getId());
        return groupDao.selectById(group.getId());
    }

    @Transactional(rollbackFor = Exception.class)
    public void assignNode(Long nodeId, Long groupId) throws BusinessException {
        if (nodeDao.selectById(nodeId) == null || groupDao.selectById(groupId) == null) {
            throw new BusinessException("节点或节点组不存在");
        }
        if (groupNodeDao.selectCount(new QueryWrapper<SelfHostedGroupNode>()
                .eq("group_id", groupId).eq("node_id", nodeId)) == 0) {
            Date now = new Date();
            groupNodeDao.insert(SelfHostedGroupNode.builder().groupId(groupId).nodeId(nodeId)
                    .weight(100).priority(100).createTime(now).updateTime(now).build());
        }
        bumpGroupVersion(groupId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void setNodeEnabled(Long id, boolean enabled) throws BusinessException {
        if (sshHostKeyTrustService == null) throw new BusinessException("SSH 信任组件不可用");
        sshHostKeyTrustService.beforeNodeStateChange(id);
        SelfHostedNode node = nodeDao.selectById(id);
        if (node == null) {
            throw new BusinessException("节点不存在");
        }
        node.setEnabled(enabled ? 1 : 0);
        node.setStatus(enabled ? "pending" : "disabled");
        node.setUpdateTime(new Date());
        nodeDao.updateById(node);
        recordStatusEventSafely(node.getId(), node.getStatus(), null);
        bumpNodeGroups(id);
        bumpStorageMembers(node.getCacheStorageKey());
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteNode(Long id) throws BusinessException {
        if (sshHostKeyTrustService == null) throw new BusinessException("SSH 信任组件不可用");
        sshHostKeyTrustService.beforeDelete(id);
        SelfHostedNode node = nodeDao.selectById(id);
        if (node == null) {
            throw new BusinessException("节点不存在");
        }
        List<SelfHostedGroupNode> relations = groupNodeDao.selectList(
                new QueryWrapper<SelfHostedGroupNode>().eq("node_id", id));
        groupNodeDao.delete(new QueryWrapper<SelfHostedGroupNode>().eq("node_id", id));
        deleteTelemetrySafely(id);
        nodeDao.deleteById(id);
        for (SelfHostedGroupNode relation : relations) {
            bumpGroupVersion(relation.getGroupId());
        }
        bumpStorageMembers(node.getCacheStorageKey());
    }

    public String issueAgentToken(Long nodeId,String operationToken) throws BusinessException {
        if (sshHostKeyTrustService == null) throw new BusinessException("SSH 信任组件不可用");
        byte[] bytes = new byte[36];
        secureRandom.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sshHostKeyTrustService.claimInstallOwned(nodeId, operationToken, sha256(token));
        return token;
    }

    public SelfHostedNode authenticate(Long nodeId, String authorization) throws BusinessException {
        SelfHostedNode node = nodeDao.selectById(nodeId);
        if (node == null || Assert.isEmpty(node.getAgentTokenHash()) || Assert.isEmpty(authorization)
                || !authorization.startsWith("Bearer ")) {
            throw new BusinessException("节点认证失败");
        }
        String actual = sha256(authorization.substring(7).trim());
        if (!MessageDigest.isEqual(actual.getBytes(StandardCharsets.UTF_8),
                node.getAgentTokenHash().getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException("节点认证失败");
        }
        if (node.getEnabled() != null && node.getEnabled() == 0) {
            throw new BusinessException("节点已停用");
        }
        return node;
    }

    private static QueryWrapper<SelfHostedNode> heartbeatProjection(Long nodeId) {
        return new QueryWrapper<SelfHostedNode>().select("id", "enabled", "status", "last_error",
                "last_heartbeat", "rx_bytes", "tx_bytes", "rx_rate_bps", "tx_rate_bps", "cache_bytes",
                "cpu_usage", "memory_usage", "disk_usage", "agent_version", "detected_disks_json",
                "desired_config_version", "applied_config_version", "cache_storage_key",
                "cache_storage_writer", "cache_local_fallback", "update_time").eq("id", nodeId);
    }

    private static boolean heartbeatNumberEqual(java.math.BigDecimal a, java.math.BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }

    private static boolean heartbeatHasSuccessfulHttpConfiguration(SelfHostedNode node) {
        return node != null && (Assert.isEmpty(node.getLastError())
                || isPortForwardCompatibilityError(node.getLastError()));
    }

    private static java.math.BigDecimal heartbeatStoredMetric(java.math.BigDecimal value, int scale) {
        return value == null ? null : value.setScale(scale, java.math.RoundingMode.HALF_UP);
    }

    public static final class HeartbeatRejected extends RuntimeException {
        private HeartbeatRejected() { super("节点认证失败或状态服务不可用"); }
    }

    public JSONObject heartbeat(SelfHostedNode authenticated, SelfHostedHeartbeatRequest request) {
        try { return heartbeatChecked(authenticated, request); }
        catch (ApplyIdentityRejected rejected) { throw new HeartbeatRejected(); }
    }

    private JSONObject heartbeatChecked(SelfHostedNode authenticated, SelfHostedHeartbeatRequest request) {
        if (authenticated == null || authenticated.getId() == null || Assert.isEmpty(authenticated.getAgentTokenHash())
                || request == null || applyResultJdbc == null || applyResultSessions == null || applyResultTransaction == null
                || org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new ApplyIdentityRejected();
        ApplyOutcome outcome = applyResultTransaction.execute(tx -> {
            javax.sql.DataSource source = applyResultJdbc.getDataSource();
            org.springframework.transaction.PlatformTransactionManager manager = applyResultTransaction.getTransactionManager();
            org.apache.ibatis.mapping.Environment environment = applyResultSessions.getSqlSessionFactory().getConfiguration().getEnvironment();
            if (source == null || !(manager instanceof org.springframework.jdbc.datasource.DataSourceTransactionManager)
                    || ((org.springframework.jdbc.datasource.DataSourceTransactionManager) manager).getDataSource() != source
                    || environment == null || environment.getDataSource() != source
                    || !(environment.getTransactionFactory() instanceof org.mybatis.spring.transaction.SpringManagedTransactionFactory)
                    || !org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
                throw new ApplyIdentityRejected();
            java.sql.Connection connection = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(source);
            try {
                if (!org.springframework.jdbc.datasource.DataSourceUtils.isConnectionTransactional(connection, source))
                    throw new ApplyIdentityRejected();
            } finally { org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(connection, source); }
            java.util.List<String> hashes = applyResultJdbc.queryForList(
                    "SELECT agent_token_hash FROM self_hosted_node WHERE id=? FOR UPDATE", String.class, authenticated.getId());
            if (hashes.size() != 1 || Assert.isEmpty(hashes.get(0))
                    || !MessageDigest.isEqual(authenticated.getAgentTokenHash().getBytes(StandardCharsets.UTF_8),
                            hashes.get(0).getBytes(StandardCharsets.UTF_8))) throw new ApplyIdentityRejected();
            SelfHostedNodeDao dao = applyResultSessions.getMapper(SelfHostedNodeDao.class);
            SelfHostedNode before = dao.selectOne(heartbeatProjection(authenticated.getId()));
            if (before == null || Integer.valueOf(0).equals(before.getEnabled())) throw new ApplyIdentityRejected();
            int[] scales = applyResultJdbc.queryForObject(
                    "SELECT cpu_usage,memory_usage,disk_usage FROM self_hosted_node WHERE id=?", (rs, row) -> {
                        java.sql.ResultSetMetaData md = rs.getMetaData();
                        int[] result = new int[3];
                        for (int i = 1; i <= 3; i++) {
                            int type = md.getColumnType(i), scale = md.getScale(i);
                            if ((type != java.sql.Types.DECIMAL && type != java.sql.Types.NUMERIC) || scale < 0 || scale > 30)
                                throw new IllegalStateException("心跳指标列类型不受支持");
                            result[i - 1] = scale;
                        }
                        return result;
                    }, before.getId());
            if (scales == null) throw new IllegalStateException("心跳指标列元数据不可用");
            Date now = new Date();
            long rx = valueOrZero(request.getRxBytes()), txBytes = valueOrZero(request.getTxBytes());
            long rxRate = calculateRate(valueOrZero(before.getRxBytes()), rx, before.getLastHeartbeat(), now);
            long txRate = calculateRate(valueOrZero(before.getTxBytes()), txBytes, before.getLastHeartbeat(), now);
            long cache = valueOrZero(request.getCacheBytes());
            String reported = trim(request.getLastError());
            String error = Assert.isEmpty(reported) && isPortForwardCompatibilityError(before.getLastError())
                    && !isAgentVersionAtLeast(trim(request.getAgentVersion()), PORT_FORWARD_COMPATIBILITY_RESET_AGENT_VERSION)
                    ? before.getLastError() : reported;
            String status = Assert.isEmpty(error) || isPortForwardCompatibilityError(error) ? "online" : "degraded";
            String agent = trim(request.getAgentVersion());
            Long version = request.getAppliedConfigVersion() == null ? before.getAppliedConfigVersion() : request.getAppliedConfigVersion();
            Integer fallback = isNginxCachePermissionError(reported) ? Integer.valueOf(1) : before.getCacheLocalFallback();
            String disks = request.getDisks() == null ? before.getDetectedDisksJson()
                    : normalizeDetectedDisks(request.getDisks()).toJSONString();
            UpdateWrapper<SelfHostedNode> update = new UpdateWrapper<SelfHostedNode>().eq("id", before.getId())
                    .set("status", status).set("last_heartbeat", now).set(agent != null, "agent_version", agent)
                    .set(request.getAppliedConfigVersion() != null, "applied_config_version", version)
                    .set(request.getCpuUsage() != null, "cpu_usage", request.getCpuUsage())
                    .set(request.getMemoryUsage() != null, "memory_usage", request.getMemoryUsage())
                    .set(request.getDiskUsage() != null, "disk_usage", request.getDiskUsage())
                    .set("rx_bytes", rx).set("tx_bytes", txBytes).set("rx_rate_bps", rxRate).set("tx_rate_bps", txRate)
                    .set("cache_bytes", cache).set(request.getDisks() != null, "detected_disks_json", disks)
                    .set(isNginxCachePermissionError(reported), "cache_local_fallback", 1)
                    .set(error != null, "last_error", error).set("update_time", now);
            int count = dao.update(null, update);
            if (count < 0 || count > 1) throw new IllegalStateException("心跳更新行数异常");
            applyResultSessions.clearCache();
            SelfHostedNode after = dao.selectOne(heartbeatProjection(authenticated.getId()));
            if (after == null || after.getLastHeartbeat() == null || after.getUpdateTime() == null
                    || Math.abs(after.getLastHeartbeat().getTime() - now.getTime()) >= 1000L
                    || Math.abs(after.getUpdateTime().getTime() - now.getTime()) >= 1000L
                    || !java.util.Objects.equals(after.getStatus(), status)
                    || !java.util.Objects.equals(after.getAgentVersion(), agent == null ? before.getAgentVersion() : agent)
                    || !java.util.Objects.equals(after.getAppliedConfigVersion(), version)
                    || !java.util.Objects.equals(after.getLastError(), error == null ? before.getLastError() : error)
                    || !java.util.Objects.equals(after.getCacheLocalFallback(), fallback)
                    || !java.util.Objects.equals(after.getDetectedDisksJson(), disks)
                    || !java.util.Objects.equals(after.getRxBytes(), rx) || !java.util.Objects.equals(after.getTxBytes(), txBytes)
                    || !java.util.Objects.equals(after.getRxRateBps(), rxRate) || !java.util.Objects.equals(after.getTxRateBps(), txRate)
                    || !java.util.Objects.equals(after.getCacheBytes(), cache)
                    || !heartbeatNumberEqual(after.getCpuUsage(), request.getCpuUsage() == null ? before.getCpuUsage() : heartbeatStoredMetric(request.getCpuUsage(), scales[0]))
                    || !heartbeatNumberEqual(after.getMemoryUsage(), request.getMemoryUsage() == null ? before.getMemoryUsage() : heartbeatStoredMetric(request.getMemoryUsage(), scales[1]))
                    || !heartbeatNumberEqual(after.getDiskUsage(), request.getDiskUsage() == null ? before.getDiskUsage() : heartbeatStoredMetric(request.getDiskUsage(), scales[2])))
                throw new IllegalStateException("心跳写入结果不一致");
            return new ApplyOutcome(before, after);
        });
        if (outcome == null) throw new IllegalStateException("心跳事务结果未知");
        SelfHostedNode before = outcome.before, after = outcome.after;
        if (!java.util.Objects.equals(before.getStatus(), after.getStatus())) bumpStorageMembers(after.getCacheStorageKey());
        // Preserve the old telemetry contract: missing metrics remain missing in the
        // event even though MyBatis' non-null update strategy retains database values.
        SelfHostedNode telemetry = new SelfHostedNode();
        telemetry.setId(after.getId()); telemetry.setLastHeartbeat(after.getLastHeartbeat());
        telemetry.setStatus(after.getStatus()); telemetry.setCpuUsage(request.getCpuUsage());
        telemetry.setMemoryUsage(request.getMemoryUsage()); telemetry.setDiskUsage(request.getDiskUsage());
        telemetry.setRxBytes(after.getRxBytes()); telemetry.setTxBytes(after.getTxBytes());
        telemetry.setRxRateBps(after.getRxRateBps()); telemetry.setTxRateBps(after.getTxRateBps());
        telemetry.setCacheBytes(after.getCacheBytes()); telemetry.setDesiredConfigVersion(after.getDesiredConfigVersion());
        telemetry.setAppliedConfigVersion(after.getAppliedConfigVersion());
        String reportedError = trim(request.getLastError());
        telemetry.setLastError(Assert.isEmpty(reportedError) && isPortForwardCompatibilityError(before.getLastError())
                && !isAgentVersionAtLeast(trim(request.getAgentVersion()), PORT_FORWARD_COMPATIBILITY_RESET_AGENT_VERSION)
                ? before.getLastError() : reportedError);
        recordHeartbeatSafely(telemetry, before.getStatus(), before.getLastError());
        applyResultSessions.clearCache();
        SelfHostedNode current = applyResultSessions.getMapper(SelfHostedNodeDao.class).selectOne(heartbeatProjection(after.getId()));
        if (current == null || Integer.valueOf(0).equals(current.getEnabled())) throw new ApplyIdentityRejected();
        // The old MyBatis NOT_NULL update keeps a previous DB error when this
        // report clears it; use the report for reconciliation only while the
        // re-read still matches this heartbeat's own status snapshot.
        boolean sameHeartbeat = java.util.Objects.equals(current.getLastHeartbeat(), after.getLastHeartbeat())
                && java.util.Objects.equals(current.getStatus(), after.getStatus())
                && java.util.Objects.equals(current.getLastError(), after.getLastError())
                && java.util.Objects.equals(current.getAppliedConfigVersion(), after.getAppliedConfigVersion());
        if (sameHeartbeat && telemetry.getLastError() == null && after.getLastError() != null)
            current.setLastError(null);
        boolean configCurrent = isNodeConfigCurrent(current);
        if (configCurrent) {
            if (sameHeartbeat || heartbeatHasSuccessfulHttpConfiguration(current)) reconcileAppliedDomains(current);
            if (!safeEquals(before.getAppliedConfigVersion(), current.getAppliedConfigVersion())) bumpSharedCacheFollowers(current);
        }
        authenticated.setStatus(after.getStatus());
        authenticated.setLastError(telemetry.getLastError());
        authenticated.setLastHeartbeat(after.getLastHeartbeat());
        authenticated.setAgentVersion(trim(request.getAgentVersion()));
        authenticated.setCpuUsage(request.getCpuUsage());
        authenticated.setMemoryUsage(request.getMemoryUsage());
        authenticated.setDiskUsage(request.getDiskUsage());
        authenticated.setRxBytes(after.getRxBytes()); authenticated.setTxBytes(after.getTxBytes());
        authenticated.setRxRateBps(after.getRxRateBps()); authenticated.setTxRateBps(after.getTxRateBps());
        authenticated.setCacheBytes(after.getCacheBytes());
        authenticated.setDetectedDisksJson(after.getDetectedDisksJson());
        authenticated.setCacheLocalFallback(after.getCacheLocalFallback());
        authenticated.setUpdateTime(after.getUpdateTime());
        authenticated.setAppliedConfigVersion(after.getAppliedConfigVersion());
        authenticated.setDesiredConfigVersion(current.getDesiredConfigVersion());
        JSONObject response = new JSONObject();
        response.put("desiredConfigVersion", current.getDesiredConfigVersion());
        response.put("configChanged", !configCurrent);
        response.put("heartbeatIntervalSeconds", 30);
        response.put("cacheJobs", configCurrent ? pendingCacheJobs(current.getId()) : new JSONArray());
        return response;
    }

    public JSONArray pendingCacheJobs(Long nodeId) {
        JSONArray result = new JSONArray();
        List<SelfHostedCacheJobNode> records = cacheJobNodeDao.selectList(
                new QueryWrapper<SelfHostedCacheJobNode>().eq("node_id", nodeId).eq("status", "pending")
                        .orderByAsc("id").last("LIMIT 20"));
        for (SelfHostedCacheJobNode record : records) {
            SelfHostedCacheJob job = cacheJobDao.selectById(record.getJobId());
            if (job == null) continue;
            JSONObject item = new JSONObject();
            item.put("taskId", job.getTaskId());
            item.put("operation", job.getOperation());
            item.put("targetType", job.getTargetType());
            String targetsJson = Assert.isEmpty(record.getTargetsJson()) ? job.getTargetsJson() : record.getTargetsJson();
            item.put("targets", JSON.parseArray(targetsJson, String.class));
            result.add(item);
        }
        return result;
    }

    public void cacheResult(SelfHostedNode node, SelfHostedCacheResultRequest request) throws BusinessException {
        SelfHostedCacheJob job = cacheJobDao.selectOne(new QueryWrapper<SelfHostedCacheJob>()
                .eq("task_id", request.getTaskId()).last("LIMIT 1"));
        if (job == null) throw new BusinessException("缓存任务不存在");
        SelfHostedCacheJobNode record = cacheJobNodeDao.selectOne(new QueryWrapper<SelfHostedCacheJobNode>()
                .eq("job_id", job.getId()).eq("node_id", node.getId()).last("LIMIT 1"));
        if (record == null) throw new BusinessException("节点无权处理该缓存任务");
        record.setStatus(Boolean.TRUE.equals(request.getSuccess()) ? "completed" : "failed");
        record.setLastError(trim(request.getError()));
        record.setUpdateTime(new Date());
        cacheJobNodeDao.updateById(record);
        int success = cacheJobNodeDao.selectCount(new QueryWrapper<SelfHostedCacheJobNode>()
                .eq("job_id", job.getId()).eq("status", "completed")).intValue();
        int failed = cacheJobNodeDao.selectCount(new QueryWrapper<SelfHostedCacheJobNode>()
                .eq("job_id", job.getId()).eq("status", "failed")).intValue();
        job.setSuccessNodes(success);
        job.setFailedNodes(failed);
        if (success + failed >= job.getTotalNodes()) {
            job.setStatus(failed == 0 ? "completed" : "failed");
        } else {
            job.setStatus("processing");
        }
        job.setUpdateTime(new Date());
        cacheJobDao.updateById(job);
    }

    public JSONObject desiredConfig(SelfHostedNode node) {
        JSONObject result = new JSONObject();
        result.put("version", node.getDesiredConfigVersion());
        result.put("generatedAt", System.currentTimeMillis());
        List<SelfHostedGroupNode> relations = groupNodeDao.selectList(
                new QueryWrapper<SelfHostedGroupNode>().eq("node_id", node.getId()));
        SharedCacheRole sharedCacheRole = sharedCacheRole(node);
        JSONObject cachePolicy = new JSONObject();
        String configuredCacheMount = normalizeStoredCacheDiskMount(node.getCacheDiskMount());
        boolean localFallback = requiresLocalCacheFallback(node, configuredCacheMount);
        String effectiveCacheMount = sharedCacheRole.enabled && !sharedCacheRole.leader || localFallback
                ? DEFAULT_CACHE_DISK_MOUNT : configuredCacheMount;
        cachePolicy.put("diskMount", effectiveCacheMount);
        cachePolicy.put("directory", cacheDirectory(effectiveCacheMount));
        cachePolicy.put("configuredDiskMount", configuredCacheMount);
        cachePolicy.put("localFallback", localFallback);
        cachePolicy.put("storageKey", normalizeStoredCacheStorageKey(node.getCacheStorageKey()));
        cachePolicy.put("maxSizeGb", valueOrDefault(node.getCacheMaxSizeGb(), DEFAULT_CACHE_MAX_SIZE_GB));
        cachePolicy.put("sharedCacheEnabled", sharedCacheRole.enabled);
        cachePolicy.put("sharedCacheLeader", sharedCacheRole.leader);
        cachePolicy.put("sharedCacheLeaderReady", sharedCacheRole.leaderReady);
        cachePolicy.put("sharedCacheLeaderHost", sharedCacheRole.leaderHost);
        cachePolicy.put("writeEnabled", !sharedCacheRole.enabled || sharedCacheRole.leader);
        cachePolicy.put("cleanupEnabled", valueOrDefault(node.getCacheCleanupEnabled(), 1) == 1
                && (!sharedCacheRole.enabled || sharedCacheRole.leader));
        cachePolicy.put("cleanupAgeDays", valueOrDefault(
                node.getCacheCleanupAgeDays(), DEFAULT_CACHE_CLEANUP_AGE_DAYS));
        cachePolicy.put("cleanupMinHits", valueOrDefault(
                node.getCacheCleanupMinHits(), DEFAULT_CACHE_CLEANUP_MIN_HITS));
        cachePolicy.put("bodyIoMeasurementEnabled", sourceAssignments!=null&&(sourceAssignments.enabled()||sourceAssignments.hasAssignmentsForNode(node.getId())));
        result.put("cachePolicy", cachePolicy);
        JSONArray domains = new JSONArray();
        for (SelfHostedGroupNode relation : relations) {
            List<SelfHostedDomainConfig> configs = domainConfigDao.selectList(
                    new QueryWrapper<SelfHostedDomainConfig>().eq("node_group_id", relation.getGroupId())
                            .in("status", "enabled", "icp_blocked"));
            for (SelfHostedDomainConfig config : configs) {
                CdnDomain domain = sourceParentForConfig(config);
                boolean icpBlocked = "icp_blocked".equals(config.getStatus());
                if (domain == null
                        || ("offline".equals(domain.getDomainStatus()) && !icpBlocked)) {
                    continue;
                }
                String normalizedDomainName;
                try {
                    normalizedDomainName = SelfHostedDomainValidator.validateAndNormalize(domain.getDomainName());
                } catch (BusinessException e) {
                    quarantineInvalidDomainConfig(config, domain, e.getMessage());
                    continue;
                }
                if (icpBlocked) {
                    JSONObject item = new JSONObject(true);
                    item.put("domainName", SelfHostedDomainValidator.toAgentServerName(normalizedDomainName));
                    item.put("icpBlocked", true);
                    item.put("ipv6Enabled", valueOrDefault(config.getIpv6Enabled(), 0));
                    item.put("httpsEnabled", valueOrDefault(config.getHttpsEnabled(), 0));
                    item.put("httpsConfigJson", Assert.isEmpty(config.getHttpsConfigJson())
                            ? "{}" : config.getHttpsConfigJson());
                    item.put("certificate", decryptSecret(config.getCertificateCipher(), "certificate"));
                    item.put("privateKey", decryptSecret(config.getPrivateKeyCipher(), "privateKey"));
                    attachSourceMeasurement(node,domain,config,item);
                    domains.add(item);
                    continue;
                }
                JSONObject normalizedOriginConfig;
                String normalizedOriginAddress;
                try {
                    normalizedOriginAddress = SelfHostedOriginValidator.validateAndNormalize(
                            config.getOriginType(), config.getOriginAddress(), "主源站");
                    normalizedOriginConfig = validateAndNormalizeNestedOrigins(config.getOriginConfigJson());
                } catch (BusinessException e) {
                    quarantineInvalidDomainConfig(config, domain, e.getMessage());
                    continue;
                }
                JSONObject item = (JSONObject) JSON.toJSON(config);
                item.remove("certificateCipher");
                item.remove("privateKeyCipher");
                item.remove("accessConfigCipher");
                item.put("domainName", SelfHostedDomainValidator.toAgentServerName(normalizedDomainName));
                item.put("cname", domain.getCname());
                item.put("originAddress", normalizedOriginAddress);
                if (Assert.isEmpty(config.getOriginHost())
                        || normalizedDomainName.equalsIgnoreCase(config.getOriginHost().trim())) {
                    item.put("originHost", SelfHostedDomainValidator.defaultOriginHost(normalizedDomainName));
                }
                item.put("originConfigJson", normalizedOriginConfig.toJSONString());
                if (sharedCacheRole.enabled) {
                    if (sharedCacheRole.leader) {
                        configureSharedCacheWriter(item);
                    } else if (sharedCacheRole.leaderReady) {
                        configureSharedCacheRelay(item, normalizedDomainName, sharedCacheRole);
                    } else {
                        configureSharedCacheFollowerFallback(item);
                    }
                }
                item.put("accessConfigJson", readAccessConfig(config).toJSONString());
                item.put("certificate", decryptSecret(config.getCertificateCipher(), "certificate"));
                item.put("privateKey", decryptSecret(config.getPrivateKeyCipher(), "privateKey"));
                attachSourceMeasurement(node,domain,config,item);
                domains.add(item);
            }
        }
        result.put("domains", domains);
        if(sourceAssignments!=null)result.put("sourceRetirements",sourceAssignments.retirementCommands(node));
        JSONArray availablePortForwards = new JSONArray();
        Set<Long> processedPortForwardIds = new LinkedHashSet<>();
        for (SelfHostedGroupNode relation : relations) {
            List<SelfHostedPortForward> rules = portForwardDao.selectList(
                    new QueryWrapper<SelfHostedPortForward>().eq("node_group_id", relation.getGroupId())
                            .eq("status", "enabled"));
            if (rules == null) {
                continue;
            }
            for (SelfHostedPortForward rule : rules) {
                if (!processedPortForwardIds.add(rule.getId())) {
                    continue;
                }
                JSONObject item = (JSONObject) JSON.toJSON(rule);
                item.put("ruleId", rule.getId());
                item.put("proxyProtocolEnabled",
                        rule.getProxyProtocolEnabled() != null && rule.getProxyProtocolEnabled() == 1);
                availablePortForwards.add(item);
            }
        }
        JSONArray portForwards = new JSONArray();
        String portForwardWarning = portForwardCompatibilityWarning(node);
        if (Assert.isEmpty(portForwardWarning)) {
            portForwards.addAll(availablePortForwards);
        } else if (!availablePortForwards.isEmpty()) {
            result.put("portForwardWarning", portForwardWarning);
        }
        result.put("portForwards", portForwards);
        return result;
    }

    private CdnDomain sourceParentForConfig(SelfHostedDomainConfig config){
        Long linked=generations==null?null:generations.currentParentForNativeConfig(config.getId());CdnDomain parent=cdnDomainDao.selectById(linked==null?config.getCdnDomainId():linked);if(parent==null)return null;if(CdnRoute.isSelfHosted(parent.getRoute()))return parent;
        if(!"multi_cdn".equals(parent.getRoute())||generations==null||sourceBindings==null)return null;com.kuocai.cdn.service.usage.NativeResourceIdentity identity=generations.requireNativeIdentity(config.getCdnDomainId());if(!identity.proven()||identity.sourceKind!=com.kuocai.cdn.service.usage.NativeResourceIdentity.SourceKind.SELF_HOSTED||!config.getId().equals(identity.nativeConfigId)||!parent.getUserId().equals(identity.userId))return null;int matches=0;
        for(com.kuocai.cdn.entity.CdnDomainRouteBinding binding:sourceBindings.listActiveByDomainId(parent.getId()))if(config.getCdnDomainId().equals(binding.getLocalDomainId())&&identity.nativeRoute.equals(binding.getRoute())&&parent.getUserId().equals(binding.getUserId())&&parent.getDomainName().equals(binding.getDomainName())){com.kuocai.cdn.service.usage.NativeResourceIdentity bound=generations.requireBindingIdentity(parent.getId(),binding.getId());if(identity.generationId.equals(bound.generationId))matches++;}return matches==1?parent:null;
    }

    private void attachSourceMeasurement(SelfHostedNode node,CdnDomain domain,SelfHostedDomainConfig config,JSONObject item){if(sourceAssignments==null)return;JSONObject source=sourceAssignments.assignmentForConfig(node,domain,config,item);if(source!=null)item.put("sourceMeasurement",source);}

    private SharedCacheRole sharedCacheRole(SelfHostedNode node) {
        String storageKey = normalizeStoredCacheStorageKey(node == null ? null : node.getCacheStorageKey());
        if (node == null || storageKey == null) {
            return SharedCacheRole.independent(node);
        }
        List<SelfHostedNode> members = nodeDao.selectList(new QueryWrapper<SelfHostedNode>()
                .eq("cache_storage_key", storageKey).eq("enabled", 1).orderByAsc("id"));
        if (members == null || members.size() < 2) {
            return SharedCacheRole.independent(node);
        }
        SelfHostedNode leader = SelfHostedCacheWriterSelector.select(members);
        if (leader == null) {
            return SharedCacheRole.independent(node);
        }
        return new SharedCacheRole(true, node.getId() != null && node.getId().equals(leader.getId()),
                isNodeConfigCurrent(leader) && "online".equals(leader.getStatus()),
                leader.getId(), leader.getNodeName(), leader.getHost());
    }

    private boolean requiresLocalCacheFallback(SelfHostedNode node, String configuredMount) {
        if (node == null || DEFAULT_CACHE_DISK_MOUNT.equals(configuredMount)) {
            return false;
        }
        boolean persistedFallback = valueOrDefault(node.getCacheLocalFallback(), 0) == 1;
        if (!persistedFallback && agentVersionAtLeast(node.getAgentVersion(), 1, 4, 2)) {
            return false;
        }
        JSONArray disks = parseDetectedDisks(node.getDetectedDisksJson());
        for (int index = 0; index < disks.size(); index++) {
            JSONObject disk = disks.getJSONObject(index);
            if (disk != null && configuredMount.equals(safeReportedMount(disk.getString("mountPath")))
                    && "fuse.ossfs".equalsIgnoreCase(disk.getString("fsType"))) {
                return true;
            }
        }
        return false;
    }

    private boolean isNginxCachePermissionError(String value) {
        return !Assert.isEmpty(value) && value.contains("缓存目录对 Nginx 工作进程不可写");
    }

    private boolean agentVersionAtLeast(String value, int requiredMajor, int requiredMinor, int requiredPatch) {
        if (Assert.isEmpty(value)) {
            return false;
        }
        String normalized = value.trim().replaceFirst("^[^0-9]+", "");
        String[] parts = normalized.split("[^0-9]+");
        int[] actual = new int[]{0, 0, 0};
        for (int index = 0; index < actual.length && index < parts.length; index++) {
            try {
                actual[index] = Integer.parseInt(parts[index]);
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        if (actual[0] != requiredMajor) return actual[0] > requiredMajor;
        if (actual[1] != requiredMinor) return actual[1] > requiredMinor;
        return actual[2] >= requiredPatch;
    }

    private void configureSharedCacheWriter(JSONObject item) {
        JSONObject cacheConfig = JSONObject.parseObject(item.getString("cacheConfigJson"));
        if (cacheConfig == null) {
            cacheConfig = new JSONObject(true);
        }
        cacheConfig.put("sliceSizeMb", SHARED_CACHE_SLICE_SIZE_MB);
        item.put("cacheConfigJson", cacheConfig.toJSONString());
    }

    private void configureSharedCacheRelay(JSONObject item, String domainName, SharedCacheRole role) {
        item.put("originType", "ipaddr");
        item.put("originAddress", role.leaderHost);
        JSONArray sourceCachePeers=new JSONArray();String sourcePeerHost=role.leaderHost;
        if(sourcePeerHost!=null&&sourcePeerHost.contains(":")&&!sourcePeerHost.startsWith("["))sourcePeerHost="["+sourcePeerHost+"]";
        sourceCachePeers.add(sourcePeerHost+":80");item.put("sourceCachePeerEndpoints",sourceCachePeers);
        // Every writer has an HTTP virtual host, including domains whose actual origin is HTTPS.
        // The writer remains responsible for applying the configured origin protocol. Keeping
        // peer traffic on HTTP also supports domains that have not enabled HTTPS at the edge.
        item.put("originProtocol", "http");
        item.put("httpPort", 80);
        item.put("httpsPort", 443);
        item.put("originHost", SelfHostedDomainValidator.defaultOriginHost(domainName));
        JSONObject originConfig = new JSONObject(true);
        originConfig.put("originReceiveTimeout", 300);
        originConfig.put("rangeStatus", "on");
        originConfig.put("etagStatus", "off");
        originConfig.put("followRedirectStatus", "off");
        originConfig.put("followRedirectMaxTimes", 1);
        originConfig.put("originRequestHeader", new JSONArray());
        originConfig.put("originRequestUrlRewrite", new JSONArray());
        originConfig.put("flexibleOrigins", new JSONArray());
        item.put("originConfigJson", originConfig.toJSONString());
        configureSharedCacheFollowerFallback(item);
    }

    private void configureSharedCacheFollowerFallback(JSONObject item) {
        JSONObject bypassCache = new JSONObject(true);
        bypassCache.put("defaultTtl", 0);
        bypassCache.put("cacheRules", new JSONArray());
        bypassCache.put("errorCodeCache", new JSONArray());
        item.put("cacheConfigJson", bypassCache.toJSONString());
    }

    private static final class SharedCacheRole {
        private final boolean enabled;
        private final boolean leader;
        private final boolean leaderReady;
        private final Long leaderNodeId;
        private final String leaderName;
        private final String leaderHost;

        private SharedCacheRole(boolean enabled, boolean leader, boolean leaderReady, Long leaderNodeId,
                                String leaderName, String leaderHost) {
            this.enabled = enabled;
            this.leader = leader;
            this.leaderReady = leaderReady;
            this.leaderNodeId = leaderNodeId;
            this.leaderName = leaderName;
            this.leaderHost = leaderHost;
        }

        private static SharedCacheRole independent(SelfHostedNode node) {
            return new SharedCacheRole(false, true, true, node == null ? null : node.getId(),
                    node == null ? null : node.getNodeName(), node == null ? null : node.getHost());
        }
    }

    public void applyResult(SelfHostedNode authenticated, SelfHostedApplyResultRequest request) throws BusinessException {
        if (authenticated == null || authenticated.getId() == null || Assert.isEmpty(authenticated.getAgentTokenHash()))
            throw new BusinessException("节点认证失败");
        if (applyResultJdbc == null || applyResultSessions == null || applyResultTransaction == null)
            throw new BusinessException("节点状态服务暂不可用");
        java.util.Objects.requireNonNull(request);
        final ApplyOutcome outcome;
        try {
            outcome = applyResultTransaction.execute(tx -> {
                javax.sql.DataSource source = applyResultJdbc.getDataSource();
                org.springframework.transaction.PlatformTransactionManager manager = applyResultTransaction.getTransactionManager();
                org.apache.ibatis.mapping.Environment environment = applyResultSessions.getSqlSessionFactory().getConfiguration().getEnvironment();
                if (source == null || !(manager instanceof org.springframework.jdbc.datasource.DataSourceTransactionManager)
                        || ((org.springframework.jdbc.datasource.DataSourceTransactionManager) manager).getDataSource() != source
                        || environment == null || environment.getDataSource() != source
                        || !(environment.getTransactionFactory() instanceof org.mybatis.spring.transaction.SpringManagedTransactionFactory)
                        || !org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
                    throw new ApplyIdentityRejected();
                java.sql.Connection connection = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(source);
                try {
                    if (!org.springframework.jdbc.datasource.DataSourceUtils.isConnectionTransactional(connection, source))
                        throw new ApplyIdentityRejected();
                } finally {
                    org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(connection, source);
                }
                java.util.List<String> hashes = applyResultJdbc.queryForList(
                        "SELECT agent_token_hash FROM self_hosted_node WHERE id=? FOR UPDATE", String.class, authenticated.getId());
                if (hashes.size() != 1 || Assert.isEmpty(hashes.get(0))
                        || !MessageDigest.isEqual(authenticated.getAgentTokenHash().getBytes(StandardCharsets.UTF_8),
                                hashes.get(0).getBytes(StandardCharsets.UTF_8))) throw new ApplyIdentityRejected();
                SelfHostedNodeDao lockedDao = applyResultSessions.getMapper(SelfHostedNodeDao.class);
                SelfHostedNode before = lockedDao.selectOne(applyResultProjection(authenticated.getId()));
                if (before == null || Integer.valueOf(0).equals(before.getEnabled())) throw new ApplyIdentityRejected();
                UpdateWrapper<SelfHostedNode> update = new UpdateWrapper<SelfHostedNode>().eq("id", before.getId());
                String expectedStatus;
                String expectedError;
                Long expectedVersion = before.getAppliedConfigVersion();
                Integer expectedFallback = before.getCacheLocalFallback();
                if (Boolean.TRUE.equals(request.getSuccess())) {
                    String warning = trim(request.getError());
                    String retainedWarning = isPortForwardCompatibilityError(before.getLastError())
                            && hasEnabledPortForwards(before.getId())
                            && !isAgentVersionAtLeast(trim(before.getAgentVersion()),
                            PORT_FORWARD_COMPATIBILITY_RESET_AGENT_VERSION) ? before.getLastError() : null;
                    if (Assert.isEmpty(warning)) warning = retainedWarning;
                    expectedStatus = Assert.isEmpty(warning) || isPortForwardCompatibilityError(warning) ? "online" : "degraded";
                    expectedError = warning;
                    expectedVersion = request.getVersion();
                    update.set("applied_config_version", expectedVersion).set("status", expectedStatus)
                            .set("last_error", expectedError).set("update_time", new Date());
                } else {
                    String error = trim(request.getError());
                    expectedStatus = isPortForwardCompatibilityError(error) ? "online" : "degraded";
                    expectedError = error == null ? before.getLastError() : error;
                    boolean fallback = isNginxCachePermissionError(error);
                    if (fallback) expectedFallback = 1;
                    update.set("status", expectedStatus).set(error != null, "last_error", error)
                            .set(fallback, "cache_local_fallback", 1).set("update_time", new Date());
                }
                int updated = lockedDao.update(null, update);
                if (updated < 0 || updated > 1) throw new IllegalStateException("节点状态更新行数异常");
                applyResultSessions.clearCache();
                SelfHostedNode after = lockedDao.selectOne(applyResultProjection(authenticated.getId()));
                if (after == null || !java.util.Objects.equals(after.getStatus(), expectedStatus)
                        || !java.util.Objects.equals(after.getLastError(), expectedError)
                        || !java.util.Objects.equals(after.getAppliedConfigVersion(), expectedVersion)
                        || !java.util.Objects.equals(after.getCacheLocalFallback(), expectedFallback))
                    throw new IllegalStateException("节点状态写入结果不一致");
                return new ApplyOutcome(before, after);
            });
        } catch (ApplyIdentityRejected e) { throw new BusinessException("节点认证失败或状态服务不可用"); }
        if (outcome == null) throw new BusinessException("节点状态事务结果未知");
        SelfHostedNode before = outcome.before;
        SelfHostedNode after = outcome.after;
        authenticated.setAppliedConfigVersion(after.getAppliedConfigVersion());
        authenticated.setStatus(after.getStatus());
        authenticated.setLastError(after.getLastError());
        authenticated.setCacheLocalFallback(after.getCacheLocalFallback());
        authenticated.setUpdateTime(after.getUpdateTime());
        if (!java.util.Objects.equals(before.getStatus(), after.getStatus())
                || !java.util.Objects.equals(before.getLastError(), after.getLastError())) {
            recordStatusEventSafely(after.getId(), after.getStatus(), after.getLastError());
        }
        if (Boolean.TRUE.equals(request.getSuccess()) && isNodeConfigCurrent(after)) {
            reconcileAppliedDomains(after);
            if (!safeEquals(before.getAppliedConfigVersion(), after.getAppliedConfigVersion())) {
                bumpSharedCacheFollowers(after);
            }
        }
    }


    public boolean isDomainConfigurationApplied(Long cdnDomainId) throws BusinessException {
        SelfHostedDomainConfig config = getDomainConfig(cdnDomainId);
        long now = System.currentTimeMillis();
        for (SelfHostedNode node : nodesInGroup(config.getNodeGroupId(), true)) {
            if (node.getLastHeartbeat() != null
                    && now - node.getLastHeartbeat().getTime() <= OFFLINE_AFTER_MS
                    && isNodeConfigCurrent(node)) {
                return true;
            }
        }
        return false;
    }

    public boolean waitForDomainConfigurationApplied(Long cdnDomainId, long timeoutMs) throws BusinessException {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (System.currentTimeMillis() <= deadline) {
            if (isDomainConfigurationApplied(cdnDomainId)) {
                return true;
            }
            try {
                Thread.sleep(CONFIG_APPLY_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BusinessException("等待节点配置下发时任务被中断");
            }
        }
        return false;
    }

    public void expireStaleCacheJobs() {
        Date cutoff = new Date(System.currentTimeMillis() - CACHE_JOB_TIMEOUT_MS);
        List<SelfHostedCacheJob> jobs = cacheJobDao.selectList(new QueryWrapper<SelfHostedCacheJob>()
                .in("status", "pending", "processing").lt("update_time", cutoff));
        for (SelfHostedCacheJob job : jobs) {
            cacheJobNodeDao.update(null, new UpdateWrapper<SelfHostedCacheJobNode>()
                    .eq("job_id", job.getId()).in("status", "pending", "processing")
                    .set("status", "failed")
                    .set("last_error", "节点在规定时间内未返回缓存任务结果")
                    .set("update_time", new Date()));
            int success = cacheJobNodeDao.selectCount(new QueryWrapper<SelfHostedCacheJobNode>()
                    .eq("job_id", job.getId()).eq("status", "completed")).intValue();
            int failed = cacheJobNodeDao.selectCount(new QueryWrapper<SelfHostedCacheJobNode>()
                    .eq("job_id", job.getId()).eq("status", "failed")).intValue();
            job.setSuccessNodes(success);
            job.setFailedNodes(failed);
            job.setStatus("failed");
            job.setUpdateTime(new Date());
            cacheJobDao.updateById(job);
        }
    }

    public void markStaleNodesOffline() {
        Date cutoff = new Date(System.currentTimeMillis() - OFFLINE_AFTER_MS);
        List<SelfHostedNode> staleNodes = nodeDao.selectList(new QueryWrapper<SelfHostedNode>()
                .eq("enabled", 1)
                .lt("last_heartbeat", cutoff)
                .ne("status", "offline"));
        Set<String> affectedStorageKeys = new LinkedHashSet<>();
        for (SelfHostedNode node : staleNodes) {
            UpdateWrapper<SelfHostedNode> current = new UpdateWrapper<SelfHostedNode>()
                    .eq("id", node.getId()).eq("enabled", 1)
                    .lt("last_heartbeat", cutoff).ne("status", "offline")
                    .eq("status", node.getStatus());
            if (node.getCreateTime() == null) {
                current.isNull("create_time");
            } else {
                current.eq("create_time", node.getCreateTime());
            }
            if (node.getCacheStorageKey() == null) {
                current.isNull("cache_storage_key");
            } else {
                current.eq("cache_storage_key", node.getCacheStorageKey());
            }
            int updated = nodeDao.update(null, current.set("status", "offline")
                    .set("rx_rate_bps", 0L).set("tx_rate_bps", 0L).set("update_time", new Date()));
            if (updated == 0) {
                continue;
            }
            if (updated != 1) {
                throw new IllegalStateException("节点离线状态更新行数异常");
            }
            recordStatusEventSafely(node.getId(), "offline", node.getLastError());
            String storageKey = normalizeStoredCacheStorageKey(node.getCacheStorageKey());
            if (storageKey != null) {
                affectedStorageKeys.add(storageKey);
            }
        }
        for (String storageKey : affectedStorageKeys) {
            bumpStorageMembers(storageKey);
        }
    }

    public void purgeNodeTelemetry() {
        if (telemetryService != null) {
            telemetryService.purgeExpired();
        }
    }

    @Transactional(rollbackFor=Exception.class)
    public SelfHostedDomainConfig createDomainConfig(CdnDomain domain, String originType, String originAddress,
                                                      String originProtocol, Integer httpPort, Integer httpsPort,
                                                      String originHost) throws BusinessException {
        return createDomainConfig(domain,originType,originAddress,originProtocol,httpPort,httpsPort,originHost,null);
    }

    @Transactional(rollbackFor=Exception.class)
    public SelfHostedDomainConfig createDomainConfig(CdnDomain domain,String originType,String originAddress,String originProtocol,Integer httpPort,Integer httpsPort,String originHost,NativeResourceGenerationService.Creation creation) throws BusinessException {
        originAddress = SelfHostedOriginValidator.validateAndNormalize(originType, originAddress, "主源站");
        SelfHostedNodeGroup group = defaultGroup(domain.getRoute());
        requireActiveNode(group.getId());
        Date now = new Date();
        SelfHostedDomainConfig config = SelfHostedDomainConfig.builder()
                .cdnDomainId(domain.getId()).nodeGroupId(group.getId()).originType(originType)
                .originAddress(originAddress).originProtocol(normalizeProtocol(originProtocol))
                .httpPort(httpPort == null ? 80 : httpPort).httpsPort(httpsPort == null ? 443 : httpsPort)
                .originHost(Assert.isEmpty(originHost) ? domain.getDomainName() : originHost.trim())
                .originConfigJson(defaultOriginConfig().toJSONString())
                .cacheConfigJson("{\"defaultTtl\":3600,\"inactive\":\"7d\"}")
                .accessConfigCipher(encryptConfigJson(new JSONObject()))
                .advancedConfigJson(defaultAdvancedConfig().toJSONString())
                .httpsConfigJson(defaultHttpsConfig().toJSONString())
                .ipv6Enabled(0)
                .httpsEnabled(0).forceRedirect("off").desiredConfigVersion(1L)
                .status("enabled").createTime(now).updateTime(now).build();
        domainConfigDao.insert(config);
        if(creation!=null){if(generations==null)throw new IllegalStateException("NATIVE_GENERATION_SERVICE_REQUIRED");generations.commitCreation(creation,domain.getId());if(sourceAssignments!=null)sourceAssignments.onConfigCreated(domain,config);}
        bumpGroupVersion(group.getId());
        return config;
    }

    private JSONObject validateAndNormalizeNestedOrigins(String originConfigJson) throws BusinessException {
        JSONObject originConfig;
        try {
            originConfig = Assert.isEmpty(originConfigJson)
                    ? new JSONObject() : JSON.parseObject(originConfigJson);
        } catch (Exception e) {
            throw new BusinessException("回源配置格式不正确");
        }
        if (originConfig == null) {
            originConfig = new JSONObject();
        }
        JSONObject standby = originConfig.getJSONObject("standby");
        if (standby != null && !Assert.isEmpty(standby.getString("ipOrDomain"))) {
            standby.put("ipOrDomain", SelfHostedOriginValidator.validateAndNormalize(
                    standby.getString("originType"), standby.getString("ipOrDomain"), "备用源站"));
        }
        JSONArray flexibleOrigins = originConfig.getJSONArray("flexibleOrigins");
        if (flexibleOrigins != null) {
            for (int i = 0; i < flexibleOrigins.size(); i++) {
                JSONObject rule = flexibleOrigins.getJSONObject(i);
                JSONArray backSources = rule == null ? null : rule.getJSONArray("back_sources");
                if (backSources == null) {
                    continue;
                }
                for (int j = 0; j < backSources.size(); j++) {
                    JSONObject source = backSources.getJSONObject(j);
                    if (source == null || Assert.isEmpty(source.getString("ip_or_domain"))) {
                        continue;
                    }
                    source.put("ip_or_domain", SelfHostedOriginValidator.validateAndNormalize(
                            source.getString("sources_type"), source.getString("ip_or_domain"), "高级回源"));
                }
            }
        }
        return originConfig;
    }

    private void quarantineInvalidDomainConfig(SelfHostedDomainConfig config, CdnDomain domain, String error) {
        String message = "自建 CDN 配置无效，已自动隔离：" + error;
        if (message.length() > 1000) {
            message = message.substring(0, 1000);
        }
        try {
            domainConfigDao.update(null, new UpdateWrapper<SelfHostedDomainConfig>()
                    .eq("id", config.getId())
                    .set("status", "invalid")
                    .set("last_error", message)
                    .set("update_time", new Date()));
            if (domain != null) {
                domain.setDomainStatus("configure_failed");
                domain.setUpdateTime(new Date());
                cdnDomainDao.updateById(domain);
            }
        } catch (Exception persistenceError) {
            log.error("Unable to persist quarantined self-hosted domain configuration, configId={}",
                    config.getId(), persistenceError);
        }
        log.error("Self-hosted domain configuration quarantined, domain={}, configId={}, reason={}",
                domain == null ? config.getCdnDomainId() : domain.getDomainName(), config.getId(), error);
    }

    public SelfHostedDomainConfig getDomainConfig(Long cdnDomainId) throws BusinessException {
        SelfHostedDomainConfig config = domainConfigDao.selectOne(new QueryWrapper<SelfHostedDomainConfig>()
                .eq("cdn_domain_id", cdnDomainId).last("LIMIT 1"));
        if (config == null) {
            throw new BusinessException("自建 CDN 域名配置不存在");
        }
        return config;
    }

    public boolean pauseIfAliyunIcpBlocked(CdnDomain domain) throws BusinessException {
        if (domain == null || domain.getId() == null || !CdnRoute.isSelfHosted(domain.getRoute())) {
            return false;
        }
        SelfHostedDomainConfig config = getDomainConfig(domain.getId());
        if (!AliyunIcpComplianceProbe.isBlocked(config, domain.getDomainName())) {
            return false;
        }
        markAliyunIcpBlocked(domain, config);
        return true;
    }

    @Transactional(rollbackFor = Exception.class)
    void markAliyunIcpBlocked(CdnDomain domain, SelfHostedDomainConfig config) {
        Date now = new Date();
        config.setStatus("icp_blocked");
        config.setLastError(AliyunIcpComplianceProbe.USER_MESSAGE);
        updateDomainConfig(config);
        domain.setDomainStatus("offline");
        domain.setFailureReason(AliyunIcpComplianceProbe.USER_MESSAGE);
        domain.setUpdateTime(now);
        cdnDomainDao.updateById(domain);
        log.warn("Self-hosted domain paused because Alibaba ICP interception was detected: {}",
                domain.getDomainName());
    }

    public void clearAliyunIcpBlock(CdnDomain domain) throws BusinessException {
        if (domain == null || domain.getId() == null
                || !AliyunIcpComplianceProbe.isBlockedReason(domain.getFailureReason())) {
            return;
        }
        getDomainConfig(domain.getId());
        domain.setFailureReason(null);
        cdnDomainDao.update(null, new UpdateWrapper<CdnDomain>()
                .eq("id", domain.getId()).set("failure_reason", null));
    }

    public SelfHostedDomainConfig getDomainConfigByName(String domainName) throws BusinessException {
        CdnDomain domain = cdnDomainDao.selectOne(new QueryWrapper<CdnDomain>()
                .eq("domain_name", domainName).in("route", CdnRoute.selfHostedCodes()).last("LIMIT 1"));
        if (domain == null) {
            throw new BusinessException("自建 CDN 域名不存在");
        }
        return getDomainConfig(domain.getId());
    }

    public void updateDomainConfig(SelfHostedDomainConfig config) {
        config.setDesiredConfigVersion((config.getDesiredConfigVersion() == null ? 0L : config.getDesiredConfigVersion()) + 1L);
        config.setUpdateTime(new Date());
        domainConfigDao.updateById(config);
        if ("enabled".equals(config.getStatus())) {
            config.setLastError(null);
            domainConfigDao.update(null, new UpdateWrapper<SelfHostedDomainConfig>()
                    .eq("id", config.getId()).set("last_error", null));
        }
        bumpGroupVersion(config.getNodeGroupId());
    }

    public JSONObject readAccessConfig(SelfHostedDomainConfig config) {
        if (config == null || Assert.isEmpty(config.getAccessConfigCipher())) {
            return new JSONObject();
        }
        try {
            Map<?, ?> values = ConfigureRsaUtils.decryptConfigStr(config.getAccessConfigCipher(), Map.class);
            return JSON.parseObject(JSON.toJSONString(values));
        } catch (Exception e) {
            log.warn("Unable to decrypt self-hosted access configuration, configId={}", config.getId());
            return new JSONObject();
        }
    }

    public void writeAccessConfig(SelfHostedDomainConfig config, JSONObject accessConfig) {
        config.setAccessConfigCipher(encryptConfigJson(accessConfig == null ? new JSONObject() : accessConfig));
        updateDomainConfig(config);
    }

    @Transactional(rollbackFor=Exception.class)
    public void deleteDomainConfig(Long cdnDomainId) {
        SelfHostedDomainConfig config = domainConfigDao.selectOne(new QueryWrapper<SelfHostedDomainConfig>()
                .eq("cdn_domain_id", cdnDomainId).last("LIMIT 1"));
        if (config != null) {
            if(sourceAssignments!=null&&sourceAssignments.beginRetirement(cdnDomainId)){config.setStatus("draining");updateDomainConfig(config);return;}
            domainConfigDao.deleteById(config.getId());
            bumpGroupVersion(config.getNodeGroupId());
        }
    }

    /** Only the original config owner deletes after the private cleanup ticket revalidates durable proofs. */
    @Transactional(rollbackFor=Exception.class)
    public void finalizeBodyIoRetirement(SelfHostedBodyIoCleanupService.CleanupTicket ticket) {
        NativeUsageCaptureService.mandatory();
        if (ticket == null) throw new IllegalArgumentException("BODY_IO_CLEANUP_TICKET_REQUIRED");
        Long configId = ticket.configIdForLookup();
        SelfHostedDomainConfig config = domainConfigDao.selectOne(new QueryWrapper<SelfHostedDomainConfig>()
                .eq("id", configId).last("FOR UPDATE"));
        if (config == null || !java.util.Objects.equals(config.getCdnDomainId(), ticket.physicalDomainIdForLookup()))
            throw new IllegalStateException("BODY_IO_CLEANUP_PHYSICAL_CONFIG_CHANGED");
        ticket.requireForConfig(config.getId(), config.getCdnDomainId());
        if (domainConfigDao.deleteById(config.getId()) != 1)
            throw new IllegalStateException("BODY_IO_CLEANUP_CONFIG_DELETE_NOT_APPLIED");
        bumpGroupVersion(config.getNodeGroupId());
    }

    public void saveCertificate(SelfHostedDomainConfig config, boolean enabled, String certificate, String privateKey,
                                String forceRedirect) throws BusinessException {
        boolean newCertificateProvided = !Assert.isEmpty(certificate) || !Assert.isEmpty(privateKey);
        if (enabled && newCertificateProvided && (Assert.isEmpty(certificate) || Assert.isEmpty(privateKey))) {
            throw new BusinessException("开启 HTTPS 时证书和私钥不能为空");
        }
        if (enabled && !newCertificateProvided
                && (Assert.isEmpty(config.getCertificateCipher()) || Assert.isEmpty(config.getPrivateKeyCipher()))) {
            throw new BusinessException("首次开启 HTTPS 时证书和私钥不能为空");
        }
        config.setHttpsEnabled(enabled ? 1 : 0);
        if (enabled) {
            if (newCertificateProvided) {
                config.setCertificateCipher(encryptSecret("certificate", certificate));
                config.setPrivateKeyCipher(encryptSecret("privateKey", privateKey));
            }
        } else {
            domainConfigDao.update(null, new UpdateWrapper<SelfHostedDomainConfig>()
                    .eq("id", config.getId()).set("certificate_cipher", null)
                    .set("private_key_cipher", null));
            config.setCertificateCipher(null);
            config.setPrivateKeyCipher(null);
        }
        config.setForceRedirect(Assert.isEmpty(forceRedirect) ? "off" : forceRedirect);
        updateDomainConfig(config);
    }

    public enum DnsCleanupKind { TENCENT_MANAGED, MANUAL_EXTERNAL }

    /** Host-only immutable metadata; it never substitutes for the private retirement cleanup ticket. */
    public static final class DnsCleanupOwnership {
        private final SelfHostedCdnService owner;
        private final Long configId, physicalDomainId;
        private final DnsCleanupKind kind;
        private final String snapshotDigest, snapshotJson;
        private DnsCleanupOwnership(SelfHostedCdnService owner, Long configId, Long physicalDomainId,
                                    DnsCleanupKind kind, String snapshotJson) {
            this.owner=owner; this.configId=configId; this.physicalDomainId=physicalDomainId;
            this.kind=kind; this.snapshotJson=snapshotJson; this.snapshotDigest=com.kuocai.cdn.service.usage.UsageJson.hash(snapshotJson);
        }
        public DnsCleanupKind getKind(){return kind;}
        public String getSnapshotDigest(){return snapshotDigest;}
        public JSONObject snapshot(){return JSON.parseObject(snapshotJson);}
        public Long getConfigIdForLookup(){return configId;}
        public Long getPhysicalDomainIdForLookup(){return physicalDomainId;}
        public void requireCurrent(){
            NativeUsageCaptureService.mandatory();
            DnsCleanupOwnership current=owner.describeDnsCleanupOwnership(configId,physicalDomainId,JSON.parseObject(snapshotJson).getLong("parentId"));
            if(kind!=current.kind||!snapshotDigest.equals(current.snapshotDigest))
                throw new IllegalStateException("BODY_IO_DNS_OWNERSHIP_CHANGED");
        }
    }

    /** A compatibility caller may select only a hint; the fixed-parent overload verifies current locked ownership. */
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY,rollbackFor=Exception.class)
    public DnsCleanupOwnership describeDnsCleanupOwnership(Long configId, Long physicalDomainId) {
        NativeUsageCaptureService.mandatory();
        if(configId==null||physicalDomainId==null||generations==null)
            throw new IllegalStateException("BODY_IO_DNS_OWNERSHIP_IDENTITY_REQUIRED");
        Long parentHint=generations.currentParentForNativeConfig(configId);
        if(parentHint==null)throw new IllegalStateException("BODY_IO_DNS_OWNERSHIP_PARENT_REQUIRED");
        return describeDnsCleanupOwnership(configId,physicalDomainId,parentHint);
    }

    /** Guard and the caller's fixed parent precede current lineage verification and config/group locks. */
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY,rollbackFor=Exception.class)
    public DnsCleanupOwnership describeDnsCleanupOwnership(Long configId, Long physicalDomainId, Long expectedLockedParent) {
        NativeUsageCaptureService.mandatory();
        if(configId==null||physicalDomainId==null||expectedLockedParent==null||generations==null)
            throw new IllegalStateException("BODY_IO_DNS_OWNERSHIP_IDENTITY_REQUIRED");
        com.kuocai.cdn.service.usage.NativeResourceIdentity identity;
        try {
            identity=generations.requireNativeIdentity(physicalDomainId);
        } catch (org.springframework.dao.EmptyResultDataAccessException absentPhysicalIdentity) {
            throw new IllegalStateException("BODY_IO_DNS_OWNERSHIP_GENERATION_CHANGED",absentPhysicalIdentity);
        }
        if(!identity.proven()||identity.sourceKind!=com.kuocai.cdn.service.usage.NativeResourceIdentity.SourceKind.SELF_HOSTED
                ||!configId.equals(identity.nativeConfigId)||!physicalDomainId.equals(identity.nativeLocalDomainId))
            throw new IllegalStateException("BODY_IO_DNS_OWNERSHIP_GENERATION_CHANGED");
        // This owner verifier locks guard -> this exact parent -> current gen/bindings; it never switches parent.
        generations.requireCurrentSelfHostedParent(identity,expectedLockedParent);
        Long parentId=expectedLockedParent;
        CdnDomain domain=cdnDomainDao.selectOne(new QueryWrapper<CdnDomain>().eq("id",parentId).last("FOR UPDATE"));
        if(domain==null||!identity.userId.equals(domain.getUserId())||!generations.requireBirthDomainName(identity.generationId).equals(domain.getDomainName()))
            throw new IllegalStateException("BODY_IO_DNS_OWNERSHIP_PARENT_CHANGED");
        SelfHostedDomainConfig config=domainConfigDao.selectOne(new QueryWrapper<SelfHostedDomainConfig>()
                .eq("id",configId).last("FOR UPDATE"));
        if(config==null||!physicalDomainId.equals(config.getCdnDomainId()))
            throw new IllegalStateException("BODY_IO_DNS_OWNERSHIP_CONFIG_CHANGED");
        SelfHostedNodeGroup group=groupDao.selectOne(new QueryWrapper<SelfHostedNodeGroup>()
                .eq("id",config.getNodeGroupId()).last("FOR UPDATE"));
        if(group==null)throw new IllegalStateException("BODY_IO_DNS_OWNERSHIP_GROUP_REQUIRED");
        DnsCleanupKind kind=DnsCleanupKind.TENCENT_MANAGED;
        String manual="";
        // This original edition has no manual-DNS capability; missing record ID is not a manual proof.
        JSONObject snapshot=new JSONObject(true);
        snapshot.put("generationId",identity.generationId);snapshot.put("configId",configId);snapshot.put("physicalDomainId",physicalDomainId);
        snapshot.put("parentId",parentId);snapshot.put("userId",domain.getUserId());snapshot.put("domainName",domain.getDomainName());snapshot.put("route",domain.getRoute());
        snapshot.put("groupId",group.getId());snapshot.put("kind",kind.name());snapshot.put("manualCname",manual);snapshot.put("cname",domain.getCname());snapshot.put("tencentDnsId",domain.getTencentDnsId());
        snapshot.put("groupDnsStateDigest",com.kuocai.cdn.service.usage.UsageJson.hash(group.getDnsRecordIds()==null?"":group.getDnsRecordIds()));
        return new DnsCleanupOwnership(this,configId,physicalDomainId,kind,
                com.kuocai.cdn.service.usage.UsageJson.canonical(snapshot));
    }

    public String groupCname(SelfHostedNodeGroup group) {
        return group.getCnameLabel() + "." + TencentDns.LOCAL_DOMAIN_NAME;
    }

    public synchronized void syncGroupDns(Long groupId) throws BusinessException {
        SelfHostedNodeGroup group = groupDao.selectById(groupId);
        if (group == null) {
            throw new BusinessException("节点组不存在");
        }
        List<SelfHostedNode> nodes = healthyNodesInGroup(groupId);
        boolean ipv6Required = domainConfigDao.selectCount(new QueryWrapper<SelfHostedDomainConfig>()
                .eq("node_group_id", groupId).eq("status", "enabled").eq("ipv6_enabled", 1)) > 0;
        Set<String> desiredAddresses = new LinkedHashSet<>();
        for (SelfHostedNode node : nodes) {
            Map<String, String> addresses = resolveNodeAddresses(node.getHost(), ipv6Required);
            for (Map.Entry<String, String> address : addresses.entrySet()) {
                desiredAddresses.add(SelfHostedDnsPlan.recordKey(address.getKey(), address.getValue()));
            }
        }

        SelfHostedDnsPlan.State state = SelfHostedDnsPlan.State.parse(group.getDnsRecordIds());
        SelfHostedDnsPlan.Plan plan = SelfHostedDnsPlan.build(
                group, desiredAddresses, state, TencentDns.LOCAL_DOMAIN_NAME);
        try {
            deleteStaleParentRecords(group, state, plan.parentRecords);
            deleteStaleShardRecords(group, state, plan.shardAddresses);
            createMissingShardRecords(group, state, plan.shardAddresses);
            deleteLegacyDirectRecords(group, state);
            createMissingParentRecords(group, state, plan.parentRecords);

            state.shardRecords.keySet().retainAll(plan.shardAddresses.keySet());
            for (String shard : new ArrayList<>(state.shardRecords.keySet())) {
                if (state.shardRecords.get(shard).isEmpty()) {
                    state.shardRecords.remove(shard);
                }
            }
            persistDnsState(group, state);
        } catch (Exception e) {
            if (e instanceof BusinessException && e.getMessage() != null
                    && e.getMessage().startsWith("自建 CDN 节点组最多支持")) {
                throw (BusinessException) e;
            }
            throw new BusinessException("节点组 DNS 同步失败：" + e.getMessage()).setCause(e);
        }
    }

    private void deleteStaleParentRecords(SelfHostedNodeGroup group, SelfHostedDnsPlan.State state,
                                          Set<String> desiredParentRecords) throws Exception {
        for (String key : new ArrayList<>(state.parentRecords.keySet())) {
            if (!desiredParentRecords.contains(key)) {
                deleteTrackedDnsRecord(group, state, state.parentRecords, key);
            }
        }
    }

    private void deleteStaleShardRecords(SelfHostedNodeGroup group, SelfHostedDnsPlan.State state,
                                         Map<String, LinkedHashSet<String>> desiredShards) throws Exception {
        for (String shard : new ArrayList<>(state.shardRecords.keySet())) {
            Set<String> desired = desiredShards.get(shard);
            Map<String, Long> records = state.shardRecords.get(shard);
            for (String key : new ArrayList<>(records.keySet())) {
                if (desired == null || !desired.contains(key)) {
                    deleteTrackedDnsRecord(group, state, records, key);
                }
            }
            if (desired == null && records.isEmpty()) {
                state.shardRecords.remove(shard);
                persistDnsState(group, state);
            }
        }
    }

    private void createMissingShardRecords(SelfHostedNodeGroup group, SelfHostedDnsPlan.State state,
                                           Map<String, LinkedHashSet<String>> desiredShards) throws Exception {
        for (Map.Entry<String, LinkedHashSet<String>> shard : desiredShards.entrySet()) {
            LinkedHashMap<String, Long> records = state.shardRecords.computeIfAbsent(
                    shard.getKey(), key -> new LinkedHashMap<>());
            for (String recordKey : shard.getValue()) {
                if (!records.containsKey(recordKey)) {
                    createTrackedDnsRecord(group, state, records, recordKey, shard.getKey());
                }
            }
        }
    }

    private void deleteLegacyDirectRecords(SelfHostedNodeGroup group,
                                           SelfHostedDnsPlan.State state) throws Exception {
        for (String key : new ArrayList<>(state.legacyDirectRecords.keySet())) {
            deleteTrackedDnsRecord(group, state, state.legacyDirectRecords, key);
        }
        for (Long recordId : new ArrayList<>(state.legacyRecordIds)) {
            deleteDnsRecordAllowMissing(recordId);
            state.legacyRecordIds.remove(recordId);
            persistDnsState(group, state);
        }
    }

    private void createMissingParentRecords(SelfHostedNodeGroup group, SelfHostedDnsPlan.State state,
                                            Set<String> desiredParentRecords) throws Exception {
        for (String recordKey : desiredParentRecords) {
            if (!state.parentRecords.containsKey(recordKey)) {
                createTrackedDnsRecord(group, state, state.parentRecords,
                        recordKey, group.getCnameLabel());
            }
        }
    }

    private void createTrackedDnsRecord(SelfHostedNodeGroup group, SelfHostedDnsPlan.State state,
                                        Map<String, Long> records, String recordKey,
                                        String subDomain) throws Exception {
        CreateRecordDTO dto = new CreateRecordDTO().setDomain(TencentDns.LOCAL_DOMAIN_NAME)
                .setSubDomain(subDomain)
                .setRecordType(SelfHostedDnsPlan.recordType(recordKey))
                .setRecordLine("默认")
                .setValue(SelfHostedDnsPlan.recordValue(recordKey))
                .setTTL(DNS_RECORD_TTL_SECONDS);
        CreateRecordResponse response = createDnsRecord(dto);
        if (response == null || response.getRecordId() == null) {
            throw new BusinessException("DNS 服务未返回节点记录 ID");
        }
        records.put(recordKey, response.getRecordId());
        try {
            persistDnsState(group, state);
        } catch (Exception persistError) {
            records.remove(recordKey);
            try {
                deleteDnsRecord(response.getRecordId());
            } catch (Exception cleanupError) {
                log.warn("Failed to roll back an untracked self-hosted DNS record, recordId={}",
                        response.getRecordId(), cleanupError);
            }
            throw persistError;
        }
    }

    private void deleteTrackedDnsRecord(SelfHostedNodeGroup group, SelfHostedDnsPlan.State state,
                                        Map<String, Long> records, String recordKey) throws Exception {
        Long recordId = records.get(recordKey);
        if (recordId != null) {
            deleteDnsRecordAllowMissing(recordId);
        }
        records.remove(recordKey);
        persistDnsState(group, state);
    }

    private void deleteDnsRecordAllowMissing(Long recordId) throws Exception {
        try {
            deleteDnsRecord(recordId);
        } catch (Exception e) {
            String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
            if (!message.contains("记录不存在") && !message.contains("record not exist")
                    && !message.contains("invalidparameter.recordid")
                    && !message.contains("invalid record id")) {
                throw e;
            }
        }
    }

    private void persistDnsState(SelfHostedNodeGroup group,
                                 SelfHostedDnsPlan.State state) throws BusinessException {
        group.setDnsRecordIds(state.toJson());
        group.setUpdateTime(new Date());
        if (groupDao.updateById(group) != 1) {
            throw new BusinessException("保存节点组 DNS 状态失败");
        }
    }

    protected CreateRecordResponse createDnsRecord(CreateRecordDTO request) throws Exception {
        return TencentApi.createRecord(request);
    }

    protected void deleteDnsRecord(Long recordId) throws Exception {
        TencentApi.deleteRecord(new DeleteRecordDTO().setDomain(TencentDns.LOCAL_DOMAIN_NAME)
                .setRecordId(recordId));
    }

    public List<SelfHostedNode> nodesInGroup(Long groupId, boolean enabledOnly) {
        List<SelfHostedGroupNode> relations = groupNodeDao.selectList(
                new QueryWrapper<SelfHostedGroupNode>().eq("group_id", groupId));
        List<SelfHostedNode> result = new ArrayList<>();
        for (SelfHostedGroupNode relation : relations) {
            SelfHostedNode node = nodeDao.selectById(relation.getNodeId());
            if (node != null && (!enabledOnly || (node.getEnabled() != null && node.getEnabled() == 1))) {
                result.add(node);
            }
        }
        return result;
    }

    public List<SelfHostedNode> healthyNodesInGroup(Long groupId) {
        List<SelfHostedNode> result = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (SelfHostedNode node : nodesInGroup(groupId, true)) {
            if (node.getLastHeartbeat() != null
                    && now - node.getLastHeartbeat().getTime() <= OFFLINE_AFTER_MS
                    && ("online".equals(node.getStatus()) || "degraded".equals(node.getStatus()))) {
                result.add(node);
            }
        }
        return result;
    }

    public void requireActiveNode(Long groupId) throws BusinessException {
        if (activeNodeCount(groupId) == 0) {
            throw new BusinessException("自建 CDN 节点组中没有在线节点，请先安装节点并等待节点上线");
        }
    }

    public void reconcileGroupDns() {
        for (SelfHostedNodeGroup group : listGroups()) {
            if (!"enabled".equals(group.getStatus())) continue;
            try {
                syncGroupDns(group.getId());
            } catch (BusinessException e) {
                log.warn("Self-hosted CDN group DNS reconciliation failed, groupId={}: {}",
                        group.getId(), e.getMessage());
            }
        }
    }

    public String decryptSshPassword(SelfHostedNode node) throws BusinessException {
        if (node == null || Assert.isEmpty(node.getSshPasswordCipher())) {
            throw new BusinessException("节点未保存 SSH 密码，请重新编辑节点");
        }
        try {
            Map<?, ?> secret = ConfigureRsaUtils.decryptConfigStr(node.getSshPasswordCipher(), Map.class);
            Object password = secret.get("password");
            if (password == null) {
                throw new IllegalStateException("missing password");
            }
            return String.valueOf(password);
        } catch (Exception e) {
            throw new BusinessException("SSH 密码解密失败");
        }
    }

    public SelfHostedNode getNode(Long id) throws BusinessException {
        SelfHostedNode node = nodeDao.selectById(id);
        if (node == null) {
            throw new BusinessException("节点不存在");
        }
        return node;
    }

    public void markInstallPending(SelfHostedNode node, String operationToken, String token) throws BusinessException {
        if (sshHostKeyTrustService == null) throw new BusinessException("SSH 信任组件不可用");
        // Keep ciphertext and any new heartbeat. A pending node is still subject to independent verification.
        boolean changed=sshHostKeyTrustService.markInstallPendingOwned(node.getId(),operationToken,sha256(token));
        if (changed) recordStatusEventSafely(node.getId(), "pending", null);
        bumpNodeGroups(node.getId());
    }

    public void markGroupConfigurationChanged(Long groupId) {
        if (groupId != null) {
            bumpGroupVersion(groupId);
        }
    }

    public void markInstallFailed(Long nodeId, String operationToken, String error) throws BusinessException {
        if (sshHostKeyTrustService == null) throw new BusinessException("SSH 信任组件不可用");
        String detail = error == null ? null : error.substring(0, Math.min(error.length(), 1000));
        if (sshHostKeyTrustService.markInstallFailedOwned(nodeId, operationToken, detail)) {
            recordStatusEventSafely(nodeId, "install_failed", detail);
        }
    }


    static String portForwardCompatibilityWarning(SelfHostedNode node) {
        if (node == null) {
            return PORT_FORWARD_UNKNOWN_AGENT_WARNING;
        }
        if (isPortForwardCompatibilityError(node.getLastError())) {
            return isNginxReloadPipeError(node.getLastError())
                    ? PORT_FORWARD_RELOAD_WARNING : node.getLastError();
        }
        String version = trimStatic(node.getAgentVersion());
        if (Assert.isEmpty(version)) {
            return PORT_FORWARD_UNKNOWN_AGENT_WARNING;
        }
        return compareVersions(version, PORT_FORWARD_AGENT_MIN_VERSION) < 0
                ? PORT_FORWARD_OLD_AGENT_WARNING : null;
    }

    static boolean isPortForwardCompatibilityError(String error) {
        if (Assert.isEmpty(error)) {
            return false;
        }
        String normalized = error.toLowerCase(Locale.ROOT);
        return normalized.contains("stream 模块")
                || normalized.contains("nginx-mod-stream")
                || normalized.contains("libnginx-mod-stream")
                || normalized.contains("ngx_stream_module")
                || isNginxReloadPipeError(normalized);
    }

    private static boolean isNginxReloadPipeError(String error) {
        if (Assert.isEmpty(error)) {
            return false;
        }
        String normalized = error.toLowerCase(Locale.ROOT);
        return normalized.contains("nginx")
                && normalized.contains("reload")
                && normalized.contains("sigpipe");
    }

    private boolean hasEnabledPortForwards(Long nodeId) {
        if (nodeId == null) {
            return false;
        }
        for (SelfHostedGroupNode relation : groupNodeDao.selectList(
                new QueryWrapper<SelfHostedGroupNode>().eq("node_id", nodeId))) {
            if (portForwardDao.selectCount(new QueryWrapper<SelfHostedPortForward>()
                    .eq("node_group_id", relation.getGroupId()).eq("status", "enabled")) > 0) {
                return true;
            }
        }
        return false;
    }

    private static int compareVersions(String left, String right) {
        String[] leftParts = left.split("\\.");
        String[] rightParts = right.split("\\.");
        int length = Math.max(leftParts.length, rightParts.length);
        for (int index = 0; index < length; index++) {
            int leftValue = versionPart(leftParts, index);
            int rightValue = versionPart(rightParts, index);
            if (leftValue != rightValue) {
                return Integer.compare(leftValue, rightValue);
            }
        }
        return 0;
    }

    private static boolean isAgentVersionAtLeast(String version, String minimumVersion) {
        return !Assert.isEmpty(version) && compareVersions(version, minimumVersion) >= 0;
    }

    private static int versionPart(String[] parts, int index) {
        if (index >= parts.length) {
            return 0;
        }
        String digits = parts[index].replaceFirst("[^0-9].*$", "");
        try {
            return digits.isEmpty() ? 0 : Integer.parseInt(digits);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String trimStatic(String value) {
        return value == null ? null : value.trim();
    }

    private long calculateRate(long previous, long current, Date previousTime, Date currentTime) {
        if (previousTime == null || current < previous) {
            return 0L;
        }
        long elapsedMs = currentTime.getTime() - previousTime.getTime();
        if (elapsedMs < 1000L) {
            return 0L;
        }
        double rate = (current - previous) * 1000.0d / elapsedMs;
        return rate >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(0L, Math.round(rate));
    }

    private void recordHeartbeatSafely(SelfHostedNode node, String previousStatus, String previousError) {
        if (telemetryService == null) {
            return;
        }
        try {
            telemetryService.recordHeartbeat(node, previousStatus, previousError);
        } catch (Exception e) {
            log.warn("Unable to record self-hosted node heartbeat telemetry, nodeId={}: {}",
                    node.getId(), e.getMessage());
        }
    }

    private void recordStatusEventSafely(Long nodeId, String status, String details) {
        if (telemetryService == null) {
            return;
        }
        try {
            telemetryService.recordStatusEvent(nodeId, status, details);
        } catch (Exception e) {
            log.warn("Unable to record self-hosted node status event, nodeId={}: {}", nodeId, e.getMessage());
        }
    }

    private void deleteTelemetrySafely(Long nodeId) {
        if (telemetryService == null) {
            return;
        }
        try {
            telemetryService.deleteForNode(nodeId);
        } catch (Exception e) {
            log.warn("Unable to delete self-hosted node telemetry, nodeId={}: {}", nodeId, e.getMessage());
        }
    }

    private void validateNode(SelfHostedNodeSaveRequest request) throws BusinessException {
        if (request == null || Assert.isEmpty(request.getNodeName()) || Assert.isEmpty(request.getHost())
                || Assert.isEmpty(request.getSshUsername())) {
            throw new BusinessException("节点名称、IP/主机名和 SSH 用户名不能为空");
        }
        if (!HOST_PATTERN.matcher(request.getHost().trim()).matches()) {
            throw new BusinessException("节点 IP 或主机名格式不正确");
        }
        if (!USER_PATTERN.matcher(request.getSshUsername().trim()).matches()) {
            throw new BusinessException("SSH 用户名格式不正确");
        }
        int port = normalizePort(request.getSshPort());
        if (port < 1 || port > 65535) {
            throw new BusinessException("SSH 端口必须在 1-65535 范围内");
        }
        if (request.getWeight() != null && (request.getWeight() < 1 || request.getWeight() > 1000)) {
            throw new BusinessException("节点权重必须在 1-1000 范围内");
        }
        if (request.getCacheMaxSizeGb() != null
                && (request.getCacheMaxSizeGb() < 1 || request.getCacheMaxSizeGb() > 102400)) {
            throw new BusinessException("最大缓存容量必须在 1-102400 GB 范围内");
        }
        if (request.getCacheCleanupAgeDays() != null
                && (request.getCacheCleanupAgeDays() < 1 || request.getCacheCleanupAgeDays() > 3650)) {
            throw new BusinessException("缓存清理时间必须在 1-3650 天范围内");
        }
        if (request.getCacheCleanupMinHits() != null
                && (request.getCacheCleanupMinHits() < 1 || request.getCacheCleanupMinHits() > 1000000)) {
            throw new BusinessException("缓存访问次数阈值必须在 1-1000000 次范围内");
        }
    }

    private JSONArray normalizeDetectedDisks(List<SelfHostedDiskInfo> disks) {
        JSONArray result = new JSONArray();
        if (disks == null) {
            return result;
        }
        Set<String> seenMounts = new LinkedHashSet<>();
        for (SelfHostedDiskInfo disk : disks) {
            if (disk == null || result.size() >= 64) {
                continue;
            }
            String mountPath = safeReportedMount(disk.getMountPath());
            if (mountPath == null || !seenMounts.add(mountPath)) {
                continue;
            }
            JSONObject item = new JSONObject();
            item.put("device", trimLength(disk.getDevice(), 255));
            item.put("mountPath", mountPath);
            item.put("fsType", trimLength(disk.getFsType(), 64));
            item.put("totalBytes", Math.max(0L, valueOrZero(disk.getTotalBytes())));
            item.put("availableBytes", Math.max(0L, valueOrZero(disk.getAvailableBytes())));
            item.put("usedPercent", disk.getUsedPercent());
            item.put("writable", Boolean.TRUE.equals(disk.getWritable()));
            result.add(item);
        }
        return result;
    }

    private JSONArray parseDetectedDisks(String json) {
        if (Assert.isEmpty(json)) {
            return new JSONArray();
        }
        try {
            JSONArray disks = JSON.parseArray(json);
            return disks == null ? new JSONArray() : disks;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private String normalizeCacheStorageKey(String value) throws BusinessException {
        String normalized = normalizeStoredCacheStorageKey(value);
        if (value != null && !value.trim().isEmpty() && normalized == null) {
            throw new BusinessException("共享存储标识格式不正确，最多 128 个字符且不能包含控制字符");
        }
        return normalized;
    }

    private String normalizeStoredCacheStorageKey(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() > 128 || normalized.indexOf('\n') >= 0
                || normalized.indexOf('\r') >= 0 || normalized.indexOf('\0') >= 0) {
            return null;
        }
        return normalized;
    }

    private String normalizeCacheDiskMount(String requested, String current,
                                           String detectedDisksJson) throws BusinessException {
        String mount = safeReportedMount(requested);
        if (mount == null) {
            throw new BusinessException("缓存磁盘挂载点格式不正确");
        }
        if (DEFAULT_CACHE_DISK_MOUNT.equals(mount)
                || mount.equals(normalizeStoredCacheDiskMount(current))) {
            return mount;
        }
        JSONArray disks = parseDetectedDisks(detectedDisksJson);
        for (int index = 0; index < disks.size(); index++) {
            JSONObject disk = disks.getJSONObject(index);
            if (disk != null && mount.equals(safeReportedMount(disk.getString("mountPath")))) {
                if (!disk.getBooleanValue("writable")) {
                    throw new BusinessException("所选缓存磁盘当前不可写");
                }
                return mount;
            }
        }
        throw new BusinessException("所选磁盘未被节点检测到，请等待节点心跳刷新后重试");
    }

    private String normalizeStoredCacheDiskMount(String value) {
        String normalized = safeReportedMount(value);
        return normalized == null ? DEFAULT_CACHE_DISK_MOUNT : normalized;
    }

    private String safeReportedMount(String value) {
        if (value == null) {
            return null;
        }
        String mount = value.trim().replace('\\', '/');
        while (mount.length() > 1 && mount.endsWith("/")) {
            mount = mount.substring(0, mount.length() - 1);
        }
        if (!mount.startsWith("/") || mount.length() > 512
                || mount.indexOf('\n') >= 0 || mount.indexOf('\r') >= 0 || mount.indexOf('\0') >= 0) {
            return null;
        }
        for (String segment : mount.split("/")) {
            if ("..".equals(segment)) {
                return null;
            }
        }
        return mount;
    }

    static String cacheDirectory(String mountPath) {
        String mount = mountPath == null || mountPath.trim().isEmpty()
                ? DEFAULT_CACHE_DISK_MOUNT : mountPath.trim();
        return DEFAULT_CACHE_DISK_MOUNT.equals(mount)
                ? "/var/cache/kuocai-cdn" : mount + "/kuocai-cdn-cache";
    }

    private int valueOrDefault(Integer value, int defaultValue) {
        return value == null ? defaultValue : value;
    }

    private String trimLength(String value, int maxLength) {
        String normalized = trim(value);
        if (normalized == null || normalized.length() <= maxLength) {
            return normalized;
        }
        return normalized.substring(0, maxLength);
    }

    private int activeNodeCount(Long groupId) {
        return healthyNodesInGroup(groupId).size();
    }

    private void bumpNodeGroups(Long nodeId) {
        List<SelfHostedGroupNode> relations = groupNodeDao.selectList(
                new QueryWrapper<SelfHostedGroupNode>().eq("node_id", nodeId));
        for (SelfHostedGroupNode relation : relations) {
            bumpGroupVersion(relation.getGroupId());
        }
    }

    private void bumpGroupVersion(Long groupId) {
        long now = System.currentTimeMillis();
        UpdateWrapper<SelfHostedNode> scope = new UpdateWrapper<SelfHostedNode>()
                .apply("EXISTS (SELECT 1 FROM self_hosted_group_node WHERE self_hosted_group_node.node_id = self_hosted_node.id AND self_hosted_group_node.group_id = {0})", groupId);
        incrementDesiredConfigVersion(scope, now, new Date());
    }

    private void bumpStorageMembers(String value) {
        String storageKey = normalizeStoredCacheStorageKey(value);
        if (storageKey == null) {
            return;
        }
        long now = System.currentTimeMillis();
        UpdateWrapper<SelfHostedNode> scope = new UpdateWrapper<SelfHostedNode>()
                .eq("cache_storage_key", storageKey).eq("enabled", 1);
        incrementDesiredConfigVersion(scope, now, new Date());
    }

    private void bumpSharedCacheFollowers(SelfHostedNode leader) {
        String storageKey = normalizeStoredCacheStorageKey(
                leader == null ? null : leader.getCacheStorageKey());
        if (storageKey == null || !Integer.valueOf(1).equals(leader.getCacheStorageWriter())) {
            return;
        }
        long now = System.currentTimeMillis();
        UpdateWrapper<SelfHostedNode> scope = new UpdateWrapper<SelfHostedNode>()
                .eq("cache_storage_key", storageKey).eq("enabled", 1)
                .ne(leader.getId() != null, "id", leader.getId());
        incrementDesiredConfigVersion(scope, now, new Date());
    }

    private void incrementDesiredConfigVersion(UpdateWrapper<SelfHostedNode> scope, long now, Date updateTime) {
        scope.setSql("desired_config_version = CASE WHEN COALESCE(desired_config_version, 0) >= {0} THEN COALESCE(desired_config_version, 0) + 1 ELSE {1} END", now, now)
                .set("update_time", updateTime);
        nodeDao.update(null, scope);
    }

    private boolean isNodeConfigCurrent(SelfHostedNode node) {
        return node != null
                && node.getDesiredConfigVersion() != null
                && node.getDesiredConfigVersion() > 0
                && safeEquals(node.getDesiredConfigVersion(), node.getAppliedConfigVersion());
    }

    private void reconcileAppliedDomains(SelfHostedNode node) {
        List<SelfHostedGroupNode> relations = groupNodeDao.selectList(
                new QueryWrapper<SelfHostedGroupNode>().eq("node_id", node.getId()));
        Set<Long> processedDomainIds = new LinkedHashSet<>();
        for (SelfHostedGroupNode relation : relations) {
            List<SelfHostedDomainConfig> configs = domainConfigDao.selectList(
                    new QueryWrapper<SelfHostedDomainConfig>().eq("node_group_id", relation.getGroupId())
                            .eq("status", "enabled"));
            for (SelfHostedDomainConfig config : configs) {
                if (!processedDomainIds.add(config.getCdnDomainId())) {
                    continue;
                }
                CdnDomain domain = cdnDomainDao.selectById(config.getCdnDomainId());
                if (domain == null || !CdnRoute.isSelfHosted(domain.getRoute())
                        || !"configuring".equals(domain.getDomainStatus()) || Assert.isEmpty(domain.getCname())) {
                    continue;
                }
                domain.setDomainStatus("online");
                domain.setUpdateTime(new Date());
                cdnDomainDao.updateById(domain);
            }
        }
    }

    private int normalizePort(Integer port) {
        return port == null ? 22 : port;
    }

    private String normalizeCoverage(String coverage, SelfHostedNodeGroup existing) throws BusinessException {
        String normalized = Assert.isEmpty(coverage)
                ? (existing == null || Assert.isEmpty(existing.getCoverage()) ? "global" : existing.getCoverage())
                : coverage.trim().toLowerCase();
        if (!GROUP_COVERAGES.contains(normalized)) {
            throw new BusinessException("节点组服务区域不正确");
        }
        return normalized;
    }

    private String coverageName(String coverage) {
        if ("mainland".equals(coverage)) {
            return "国内自建 CDN";
        }
        if ("overseas".equals(coverage)) {
            return "海外自建 CDN";
        }
        if ("global".equals(coverage)) {
            return "全球自建 CDN";
        }
        return "旧版自建 CDN";
    }

    private Map<String, String> resolveNodeAddresses(String host, boolean includeIpv6) throws BusinessException {
        Map<String, String> result = new LinkedHashMap<>();
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (address instanceof Inet4Address && !result.containsKey("A")) {
                    result.put("A", address.getHostAddress());
                } else if (includeIpv6 && address instanceof Inet6Address && !result.containsKey("AAAA")) {
                    String value = address.getHostAddress();
                    int zoneIndex = value.indexOf('%');
                    result.put("AAAA", zoneIndex < 0 ? value : value.substring(0, zoneIndex));
                }
            }
            if (result.isEmpty() || (!includeIpv6 && !result.containsKey("A"))) {
                throw new BusinessException("节点没有可用的 IP 地址：" + host);
            }
            return result;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("节点地址解析失败：" + host);
        }
    }

    private String normalizeProtocol(String protocol) {
        if ("https".equalsIgnoreCase(protocol) || "follow".equalsIgnoreCase(protocol)) {
            return protocol.toLowerCase();
        }
        return "http";
    }

    private String encryptSecret(String key, String value) {
        Map<String, String> secret = new LinkedHashMap<>();
        secret.put(key, value);
        return ConfigureRsaUtils.encryptConfigStr(secret);
    }

    private String encryptConfigJson(JSONObject config) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (config != null) {
            values.putAll(config);
        }
        return ConfigureRsaUtils.encryptConfigStr(values);
    }

    private JSONObject defaultOriginConfig() {
        JSONObject config = new JSONObject();
        config.put("rangeStatus", "on");
        config.put("etagStatus", "off");
        config.put("originReceiveTimeout", 30);
        config.put("followRedirectStatus", "off");
        config.put("followRedirectMaxTimes", 1);
        config.put("originRequestUrlRewrite", new JSONArray());
        config.put("flexibleOrigins", new JSONArray());
        config.put("originRequestHeader", new JSONArray());
        return config;
    }

    private JSONObject defaultAdvancedConfig() {
        JSONObject config = new JSONObject();
        config.put("httpResponseHeaders", new JSONArray());
        config.put("errorCodeRedirectRules", new JSONArray());
        config.put("errorPages", new JSONArray());
        JSONObject compress = new JSONObject();
        compress.put("status", "on");
        compress.put("type", "gzip");
        config.put("compress", compress);
        JSONObject attackProtection = new JSONObject();
        attackProtection.put("status", "on");
        attackProtection.put("requestRate", 1000);
        attackProtection.put("burst", 2000);
        attackProtection.put("maxConnections", 300);
        config.put("attackProtection", attackProtection);
        return config;
    }

    private JSONObject defaultHttpsConfig() {
        JSONObject config = new JSONObject();
        config.put("certificateName", "self-hosted");
        config.put("http2Status", "on");
        config.put("tlsVersion", "TLSv1.2,TLSv1.3");
        config.put("ocspStaplingStatus", "off");
        return config;
    }

    private String decryptSecret(String cipher, String key) {
        if (Assert.isEmpty(cipher)) {
            return "";
        }
        try {
            Map<?, ?> secret = ConfigureRsaUtils.decryptConfigStr(cipher, Map.class);
            Object value = secret.get(key);
            return value == null ? "" : String.valueOf(value);
        } catch (Exception e) {
            return "";
        }
    }

    private String sha256(String value) throws BusinessException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new BusinessException("节点令牌生成失败");
        }
    }

    private boolean safeEquals(Long left, Long right) {
        return left == null ? right == null : left.equals(right);
    }

    private long valueOrZero(Long value) {
        return value == null ? 0L : value;
    }

    private String trim(String value) {
        return value == null ? null : value.trim();
    }
}
