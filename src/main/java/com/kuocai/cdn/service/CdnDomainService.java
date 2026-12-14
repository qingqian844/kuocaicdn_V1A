package com.kuocai.cdn.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.kuocai.cdn.api.huawei.cdn.DomainConfigureApi;
import com.kuocai.cdn.api.huawei.cdn.DomainOperationApi;
import com.kuocai.cdn.api.huawei.cdn.constant.DomainStatus;
import com.kuocai.cdn.api.huawei.cdn.constant.SourcePriority;
import com.kuocai.cdn.api.huawei.cdn.dto.DomainBodyDTO;
import com.kuocai.cdn.api.huawei.cdn.dto.DomainSourceDTO;
import com.kuocai.cdn.constant.CdnBusinessTypeMap;
import com.kuocai.cdn.constant.CdnServiceAreaMap;
import com.kuocai.cdn.constant.DomainStatusMap;
import com.kuocai.cdn.dao.CdnDomainDao;
import com.kuocai.cdn.dto.datatable.DataTableQuery;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.entity.SysUserAccount;
import com.kuocai.cdn.entity.TransactionOrder;
import com.kuocai.cdn.enumeration.domainmerage.CdnRoute;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.exception.CdnHuaweiException;
import com.kuocai.cdn.service.base.BaseService;
import com.kuocai.cdn.service.base.VoData;
import com.kuocai.cdn.util.Assert;
import com.kuocai.cdn.util.SupportedVendorUtils;
import com.kuocai.cdn.util.AliyunIcpComplianceProbe;
import com.kuocai.cdn.vo.CdnDomainVo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;


/**
 * 加速域名(CdnDomain)服务
 *
 * @author XUEW
 * @since 2023-02-26 23:30:24
 */
@Slf4j
@Service
public class CdnDomainService extends BaseService<CdnDomain> implements VoData<CdnDomain, CdnDomainVo> {
    @Override public int deleteById(java.io.Serializable id) {
        com.kuocai.cdn.plugin.adapter.ProviderRetirement.beforeDelete(id);
        return SelfHostedBodyIoCleanupService.originalDeletion(java.util.Collections.singletonList(id), () -> super.deleteById(id));
    }
    @Override public int deleteByIds(java.util.Collection<? extends java.io.Serializable> ids) {
        for(java.io.Serializable id:ids)com.kuocai.cdn.plugin.adapter.ProviderRetirement.beforeDelete(id);
        return SelfHostedBodyIoCleanupService.originalDeletion(ids, () -> super.deleteByIds(ids));
    }

    /** Internal host-only seam; the coordinator verifies all immutable receipts and references first. */
    public int finalizeProviderRetirement(Long id) {
        return cn.hutool.extra.spring.SpringUtil.getBean(NativeRetirementCoordinator.class).finalizeOwned(id, () -> {
            NativeRetirementCoordinator.requireFinalizing(id);
            routeBindingService.finalizeProviderRetirementBindings(id);
            return super.deleteById(id);
        });
    }

    /** Only the trusted body source cleanup factory can authorize the original local deletion. */
    public int finalizeBodyIoRetirement(SelfHostedBodyIoCleanupService.CleanupTicket ticket,Long id) {
        return cn.hutool.extra.spring.SpringUtil.getBean(NativeRetirementCoordinator.class).finalizeBodyIoOwned(ticket,id, () -> {
            NativeRetirementCoordinator.requireFinalizing(id);
            routeBindingService.finalizeProviderRetirementBindings(id);
            return super.deleteById(id);
        });
    }

    public static final String USER_DOMAIN_CONFIGURATION_FAILURE =
            "域名配置失败，请检查域名、源站和 DNS 配置；如仍失败请联系管理员。";

    private static final List<String> USER_HIDDEN_PROVIDER_FIELDS = Arrays.asList(
            "route", "primaryRoute", "vendorAccountId", "vendorAccountName", "multiCdn",
            "edgeOneIncluded", "cdnSupplier", "tencentCname", "tencentDnsId", "domainId");

    @Autowired
    private CdnDomainDao dao;

    @Autowired
    private SysUserService sysUserService;

    @Resource
    private SysUserAccountService userAccountService;

    @Resource
    private TransactionOrderService transactionOrderService;

    @Resource
    private SelfHostedCdnService selfHostedCdnService;

    @Resource
    private CdnDomainRouteBindingService routeBindingService;

    /**
     * 重写Datatable查询接口
     *
     * @param query 查询参数
     * @return 响应
     */
    @Override
    public JSONObject queryForDatatables(Long userId, DataTableQuery query) {
        JSONObject jsonObject;
        if (Assert.isEmpty(userId)) {
            jsonObject = super.queryForDatatables(query);
        } else {
            jsonObject = super.queryForDatatables(userId, query);
        }
        JSONArray jsonArray = jsonObject.getJSONArray("data");
        List<CdnDomainVo> rows = convert2Vo(jsonArray.toJavaList(CdnDomain.class));
        if (Assert.isEmpty(userId)) {
            jsonObject.put("data", rows);
        } else {
            jsonObject.put("data", rows.stream()
                    .map(CdnDomainService::toUserVisibleDomainRow)
                    .collect(Collectors.toList()));
        }
        return jsonObject;
    }

    static JSONObject toUserVisibleDomainRow(CdnDomainVo source) {
        if (source == null) {
            return new JSONObject();
        }
        JSONObject row = (JSONObject) JSONObject.toJSON(source);
        // FastJSON does not honor Jackson's ToStringSerializer annotation. Keep Snowflake IDs as
        // strings so browsers never round them beyond JavaScript's safe integer range.
        if (source.getId() != null) {
            row.put("id", String.valueOf(source.getId()));
        }
        if (source.getUserId() != null) {
            row.put("userId", String.valueOf(source.getUserId()));
        }
        boolean configurationRetryAllowed = (CdnRoute.isSelfHosted(source.getRoute()) || com.kuocai.cdn.plugin.adapter.ProviderRegistry.isPlugin(source.getRoute()))
                && "configure_failed".equals(source.getDomainStatus());
        row.put("configurationRetryAllowed", configurationRetryAllowed);
        boolean filingBlocked = AliyunIcpComplianceProbe.isBlockedReason(source.getFailureReason());
        row.put("filingBlocked", filingBlocked);
        if (filingBlocked) {
            row.put("failureReason", AliyunIcpComplianceProbe.USER_MESSAGE);
        } else if ("configure_failed".equals(source.getDomainStatus())
                || Assert.notEmpty(source.getFailureReason())) {
            row.put("failureReason", USER_DOMAIN_CONFIGURATION_FAILURE);
        }
        USER_HIDDEN_PROVIDER_FIELDS.forEach(row::remove);
        return row;
    }

    public void clearFailureReason(Long domainId) {
        if (domainId == null) {
            return;
        }
        UpdateWrapper<CdnDomain> update = new UpdateWrapper<>();
        update.eq("id", domainId).set("failure_reason", null);
        dao.update(null, update);
    }

    /**
     * 获取域名的详细配置
     *
     * @param domainName 域名
     * @return 域名配置
     */
    public JSONObject getDomainConfig(String domainName) throws BusinessException {
        JSONObject jsonObject = null;
        try {
            jsonObject = DomainConfigureApi.getDomainConfigs(domainName);
        } catch (CdnHuaweiException e) {
            log.error("获取域名的详细配置失败，域名：{}", domainName);
            throw new BusinessException(e.getMessage()).setCause(e).log();
        }
        JSONObject configs = jsonObject.getJSONObject("configs");
        // 解析主源站
        JSONArray sourcesArray = configs.getJSONArray("sources");
        for (int i = 0; i < sourcesArray.size(); i++) {
            JSONObject source = sourcesArray.getJSONObject(i);
            if (source.getInteger("priority") == SourcePriority.MAIN) {
                configs.put("main_source", source);
            }
            if (source.getInteger("priority") == SourcePriority.BACK) {
                configs.put("back_source", source);
            }
        }
        return configs;
    }

    /**
     * 根据域名ID查询域名信息
     *
     * @param domainId 域名ID
     * @return Optional<CdnDomain>
     */
    public Optional<CdnDomain> queryByDomainId(String domainId) {
        List<CdnDomain> cdnDomains = queryByObj(CdnDomain.builder().domainId(domainId).build());
        return cdnDomains.stream().findFirst();
    }

    /**
     * 根据用户ID查询域名信息
     *
     * @param userId 用户ID
     * @return List<CdnDomain>
     */
    public List<CdnDomain> queryByUserId(Long userId) {
        return queryByObj(CdnDomain.builder().userId(userId).build());
    }

    /**
     * 根据域名查询
     */
    public List<CdnDomain> queryByDomainNames(List<String> domains) {
        QueryWrapper<CdnDomain> queryWrapper = new QueryWrapper<>();
        queryWrapper.in("domain_name", domains);
        return queryByWrapper(queryWrapper);
    }

    public List<CdnDomainVo> queryVoByUserIds(List<Long> userIds) {
        List<CdnDomainVo> result = new ArrayList<>();
        if (Assert.isEmpty(userIds)) {
            return result;
        }
        QueryWrapper<CdnDomain> queryWrapper = new QueryWrapper<>();
        queryWrapper.in("user_id", userIds);
        return convert2Vo(queryByWrapper(queryWrapper));
    }

    /**
     * 根据域名查询
     */
    public CdnDomain queryByDomainName(String domain) {
        List<CdnDomain> cdnDomains = queryByObj(CdnDomain.builder().domainName(domain).build());
        if (Assert.notEmpty(cdnDomains)) {
            return cdnDomains.get(0);
        }
        return null;
    }

    /**
     * 根据域名查询
     */
    public List<CdnDomain> queryByDomainNames(String domains) {
        List<CdnDomain> result = new ArrayList<>();
        Arrays.stream(domains.split(",")).forEach(domain -> {
            CdnDomain cdnDomain = queryByDomainName(domain);
            if (Assert.notEmpty(cdnDomain)) {
                result.add(cdnDomain);
            }
        });
        return result;
    }

    /**
     * 查询所有的域名视图实体
     *
     * @return 域名VO列表
     */
    public CdnDomainVo getCdnDomainVoById(Long id) {
        CdnDomain domain = queryById(id);
        return convert2Vo(domain);
    }

    /**
     * 查询所有的域名视图实体
     *
     * @return 域名VO列表
     */
    public List<CdnDomainVo> getAllCdnDomainVo() {
        List<CdnDomain> domains = queryAll();
        return convert2Vo(domains);
    }

    /**
     * 查询所有的域名视图实体
     *
     * @return 域名VO列表
     */
    public List<CdnDomainVo> getMyCdnDomainVo(Long userId) {
        CdnDomain query = CdnDomain.builder().userId(userId).build();
        List<CdnDomain> domains = queryByObj(query);
        return convert2Vo(domains);
    }

    /**
     * 创建加速域名
     *
     * @param domainName   加速域名
     * @param businessType 业务类型
     * @param serviceArea  服务范围
     * @param originType   源站类别
     * @param ipOrDomain   源站
     * @return 域名信息
     */
    @Transactional(rollbackFor = {Exception.class})
    public CdnDomain create(Long userId, String domainName, String businessType, String serviceArea, String originType, String ipOrDomain) throws BusinessException {
        // 封装源站信息
        DomainSourceDTO sourceDTO = DomainSourceDTO.builder()
                .ip_or_domain(ipOrDomain)
                .origin_type(originType)
                .active_standby(1)
                .build();
        List<DomainSourceDTO> sourceDTOS = new ArrayList<>();
        sourceDTOS.add(sourceDTO);
        // 封装域名信息
        DomainBodyDTO bodyDTO = DomainBodyDTO.builder()
                .domain_name(domainName)
                .business_type(businessType)
                .service_area(serviceArea)
                .sources(sourceDTOS)
                .build();
        JSONObject jsonObject = null;
        try {
            jsonObject = DomainOperationApi.createDomain(bodyDTO);
        } catch (CdnHuaweiException e) {
            log.error("创建加速域名失败，用户：{}，域名：{}，业务类型：{}，服务范围：{}，源站类别：{}，源站：{}",
                    userId, domainName, businessType, serviceArea, originType, ipOrDomain);
            throw new BusinessException(e.getMessage()).setCause(e).log();
        }
        JSONObject domain = jsonObject.getJSONObject("domain");
        // 保存域名信息
        CdnDomain cdnDomain = convertDomain(domain);
        cdnDomain.setUserId(userId);
        return save(cdnDomain);
    }

    /**
     * 启用加速域名
     *
     * @param cdnDomain 加速域名
     * @return 域名信息
     */
    @Transactional(rollbackFor = {Exception.class})
    public CdnDomain enable(CdnDomain cdnDomain) throws BusinessException {
        JSONObject jsonObject = null;
        try {
            jsonObject = DomainOperationApi.enableDomain(cdnDomain.getDomainId());
        } catch (CdnHuaweiException e) {
            log.error("启用加速域名失败，域名信息：{}", cdnDomain);
            throw new BusinessException(e.getMessage()).setCause(e).log();
        }
        JSONObject domain = jsonObject.getJSONObject("domain");
        // 保存域名信息
        CdnDomain enableDomain = convertDomain(domain);
        enableDomain.setId(cdnDomain.getId());
        return save(enableDomain);
    }

    /**
     * 停用加速域名
     *
     * @param cdnDomain 加速域名
     * @return 域名信息
     */
    @Transactional(rollbackFor = {Exception.class})
    public CdnDomain disable(CdnDomain cdnDomain) throws BusinessException {
        JSONObject jsonObject = null;
        try {
            jsonObject = DomainOperationApi.disableDomain(cdnDomain.getDomainId());
        } catch (CdnHuaweiException e) {
            log.error("停用加速域名失败，域名信息：{}", cdnDomain);
            throw new BusinessException(e.getMessage()).setCause(e).log();
        }
        JSONObject domain = jsonObject.getJSONObject("domain");
        // 保存域名信息
        CdnDomain enableDomain = convertDomain(domain);
        enableDomain.setId(cdnDomain.getId());
        return save(enableDomain);
    }

    /**
     * 删除加速域名
     *
     * @param cdnDomain 加速域名
     * @return 域名信息
     */
    @Transactional(rollbackFor = {Exception.class})
    public void delete(CdnDomain cdnDomain) throws BusinessException {
        try {
            DomainOperationApi.deleteDomain(cdnDomain.getDomainId());
        } catch (CdnHuaweiException e) {
            log.error("删除加速域名失败，域名信息：{}", cdnDomain);
            throw new BusinessException(e.getMessage()).setCause(e).log();
        }
        // 删除域名信息
        deleteById(cdnDomain.getId());
        log.info("删除加速域名成功，域名信息：{}", cdnDomain);
        // TODO 根据domainId删除源站信息
        // TODO 根据domainId删除回源信息
        // TODO 根据domainId删除统计信息
    }

    /**
     * 域名结果转换
     *
     * @param domain 响应的域名信息
     * @return 域名实体
     */
    public CdnDomain convertDomain(JSONObject domain) {
        return CdnDomain.builder()
                .domainId(domain.getString("id"))
                .domainName(domain.getString("domain_name"))
                .businessType(domain.getString("business_type"))
                .serviceArea(domain.getString("service_area"))
                .domainStatus(domain.getString("domain_status"))
                .cnameHuawei(domain.getString("cname"))
                .build();
    }


    /**
     * 根据域名查询防盗链信息
     */
    public JSONObject getHotlinkPrevention(String domainId) throws BusinessException {
        JSONObject jsonObject = null;
        try {
            jsonObject = DomainConfigureApi.getReferer(domainId);
        } catch (CdnHuaweiException e) {
            log.error("查询域名防盗链信息失败，域名ID：{}", domainId);
            throw new BusinessException(e.getMessage()).setCause(e).log();
        }
        JSONObject referer = jsonObject.getJSONObject("referer");
        return referer;
    }

    /**
     * 根据域名查询IP黑白名单信息
     */
    public JSONObject getIpBlackWhiteList(String domainId) throws BusinessException {
        JSONObject jsonObject = null;
        try {
            jsonObject = DomainConfigureApi.getIpAcl(domainId);
        } catch (CdnHuaweiException e) {
            log.error("查询域名IP黑白名单信息失败，域名ID：{}", domainId);
            throw new BusinessException(e.getMessage()).setCause(e).log();
        }
        JSONArray ipList = jsonObject.getJSONArray("ip_list");
        String ipString = StrUtil.join(";", ipList);
        jsonObject.put("ip_list", ipString);
        return jsonObject;
    }

    /**
     * 转为Vo对象
     *
     * @param domain 域名对象
     * @return VO
     */
    public CdnDomainVo convert2Vo(CdnDomain domain) {
        SysUser sysUser = sysUserService.queryById(domain.getUserId());
        String jsonString = JSONObject.toJSONString(domain);
        CdnDomainVo cdnDomainVo = JSONObject.parseObject(jsonString, CdnDomainVo.class);
        cdnDomainVo.setBusinessTypeName(CdnBusinessTypeMap.huawei.get(domain.getBusinessType()));
        String serviceArea = resolveServiceArea(domain);
        cdnDomainVo.setServiceArea(serviceArea);
        cdnDomainVo.setServiceAreaName(CdnServiceAreaMap.huawei.get(serviceArea));
        cdnDomainVo.setUserImg(sysUser.getImg());
        cdnDomainVo.setUserName(sysUser.getUserName());
        applyRouteInfo(cdnDomainVo, domain);
        return cdnDomainVo;
    }

    /**
     * 转为Vo对象
     *
     * @param domains 域名对象列表
     * @return VO列表
     */
    @Override
    public List<CdnDomainVo> convert2Vo(List<CdnDomain> domains) {
        if (Assert.isEmpty(domains)) {
            return new ArrayList<>();
        }
        // 解析所有用户ID
        List<Long> userIds = domains.stream().map(CdnDomain::getUserId).distinct().collect(Collectors.toList());
        List<SysUser> sysUsers = sysUserService.queryByIds(userIds);
        Map<Long, SysUser> sysUserMap = sysUsers.stream().collect(Collectors.toMap(SysUser::getId, u -> u));
        domains = domains.stream().sorted(Comparator.comparing(CdnDomain::getCreateTime).reversed()).collect(Collectors.toList());
        ArrayList<CdnDomainVo> cdnDomainVos = new ArrayList<>();
        for (CdnDomain domain : domains) {
            String jsonString = JSONObject.toJSONString(domain);
            CdnDomainVo cdnDomainVo = JSONObject.parseObject(jsonString, CdnDomainVo.class);
            cdnDomainVo.setBusinessTypeName(CdnBusinessTypeMap.huawei.get(domain.getBusinessType()));
            String serviceArea = resolveServiceArea(domain);
            cdnDomainVo.setServiceArea(serviceArea);
            cdnDomainVo.setServiceAreaName(CdnServiceAreaMap.huawei.get(serviceArea));
            // 过滤出用户信息
            SysUser sysUser = sysUserMap.get(domain.getUserId());
            cdnDomainVo.setUserName(sysUser.getUserName());
            cdnDomainVo.setUserImg(sysUser.getImg());
            cdnDomainVo.setDomainStatusName(DomainStatusMap.huawei.get(domain.getDomainStatus()));
            applyRouteInfo(cdnDomainVo, domain);
            cdnDomainVos.add(cdnDomainVo);
        }
        return cdnDomainVos;
    }

    /**
     * 旧版 self_hosted 域名没有把线路拆成三种 route，展示区域必须以实际绑定的节点组为准。
     */
    private String resolveServiceArea(CdnDomain domain) {
        if (domain == null || !CdnRoute.SELF_HOSTED.getCode().equals(domain.getRoute())) {
            return domain == null ? null : domain.getServiceArea();
        }
        try {
            com.kuocai.cdn.entity.SelfHostedDomainConfig config =
                    selfHostedCdnService.getDomainConfig(domain.getId());
            com.kuocai.cdn.entity.SelfHostedNodeGroup group = selfHostedCdnService.listGroups().stream()
                    .filter(item -> item.getId().equals(config.getNodeGroupId()))
                    .findFirst().orElse(null);
            if (group != null) {
                String route = CdnRoute.selfHostedRouteForCoverage(group.getCoverage());
                String actualServiceArea = CdnRoute.selfHostedServiceArea(route);
                if (actualServiceArea != null) {
                    return actualServiceArea;
                }
            }
        } catch (Exception e) {
            log.debug("解析旧版自建 CDN 域名服务区域失败，domainId={}", domain.getId(), e);
        }
        return domain.getServiceArea();
    }
    private void applyRouteInfo(CdnDomainVo target, CdnDomain domain) {
        if (CdnRoute.isMultiCdn(domain.getRoute())) {
            List<com.kuocai.cdn.entity.CdnDomainRouteBinding> bindings =
                    routeBindingService.listActiveByDomainId(domain.getId());
            target.setVendorAccountName(routeBindingService.bindingNames(domain.getId()));
            target.setMultiCdn(true);
            target.setEdgeOneIncluded(bindings.stream().anyMatch(binding ->
                    CdnRoute.TENCENT_EDGEONE.getCode().equals(binding.getRoute())));
            if (!bindings.isEmpty()) {
                target.setPrimaryRoute(bindings.get(0).getRoute());
            }
            return;
        }
        target.setMultiCdn(false);
        target.setEdgeOneIncluded(CdnRoute.TENCENT_EDGEONE.getCode().equals(domain.getRoute()));
        target.setPrimaryRoute(domain.getRoute());
        target.setVendorAccountName(SupportedVendorUtils.vendorNameMap()
                .getOrDefault(domain.getRoute(), domain.getRoute()));
    }
    /**
     * 判断当前用户是否需要停止域名
     * 余额不足零, 有没有支付的订单
     *
     * @param userId 用户id
     * @return boolean
     */
    public boolean isCanStopDomain(Long userId) {
        SysUserAccount sysUserAccount = userAccountService.queryByUserId(userId);
        if (Assert.isEmpty(sysUserAccount)) {
            return true;
        }
        List<TransactionOrder> transactionOrders = transactionOrderService.queryFlowDeductionOrderType(userId);
        if (sysUserAccount.getAccountBalance().compareTo(BigDecimal.ZERO) < 0 || Assert.notEmpty(transactionOrders)) {
            return true;
        }
        return false;
    }

    /**
     * 获取用户域名数量
     *
     * @param userId 用户ID
     * @return 数量
     */
    public int queryUserDomainCount(Long userId) {
        return queryByUserId(userId).size();
    }

    /**
     * 查询所有融合线路的域名
     */
    public List<CdnDomain> queryMergeDomains() {
        CdnDomain cdnDomain = CdnDomain.builder()
                .route(CdnRoute.HUAWEI_VOLCENGINE.getCode())
                .build();
        return queryByObj(cdnDomain);
    }

    /**
     * 更新为配置中状态
     */
    public void updateConfiguring(Long domainId) {
        CdnDomain cdnDomain = CdnDomain.builder()
                .id(domainId)
                .domainStatus(DomainStatus.CONFIGURING)
                .build();
        save(cdnDomain);
    }

    /**
     * 保存域名信息
     *
     * @param cdnDomain 保存目标
     */
    @Override
    public CdnDomain save(CdnDomain cdnDomain) {
        if (Assert.isEmpty(cdnDomain.getId())) {
            cdnDomain.setCreateTime(new Date());
        }
        cdnDomain.setUpdateTime(new Date());
        return super.save(cdnDomain);
    }

    /**
     * 删除异常的域名
     *
     * @param message 异常信息
     */
    public void deleteExceptionDomain(String message) {
        log.error("尝试删除域名，错误信息：{}", message);
        if (Assert.isEmpty(message)) {
            return;
        }
        CdnDomain cdnDomain = null;
        if (message.startsWith("您没有权限操作域名:")) {
            String domainName = message.replace("您没有权限操作域名: ", "");
            cdnDomain = queryByDomainName(domainName);
        }
        if (message.startsWith("更新加速域名状态失败，加速域名不存在：")) {
            String domainName = message.replace("更新加速域名状态失败，加速域名不存在：", "");
            cdnDomain = queryByDomainName(domainName);
        }
        if (Assert.notEmpty(cdnDomain)) {
            log.info("已删除不存在的加速域名：{}", cdnDomain.getDomainName());
            deleteById(cdnDomain.getId());
        }
    }

    /**
     * 检查域名是否属于用户
     * @param userId 用户ID
     * @param domainId 域名ID
     * @return 是否属于用户
     */
    public boolean checkUserDomain(Long userId, Long domainId) {
        Long id = dao.selectOneIdByUserIdAndId(userId, domainId);
        return Assert.notEmpty(id);
    }
}
