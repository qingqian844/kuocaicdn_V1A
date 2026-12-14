package com.kuocai.cdn.controller.rest;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.constant.ConfigBizTypeConstants;
import com.kuocai.cdn.dto.SetupAdminRequest;
import com.kuocai.cdn.dto.SetupDomainRequest;
import com.kuocai.cdn.dto.SetupModuleRequest;
import com.kuocai.cdn.dto.SetupWebsiteRequest;
import com.kuocai.cdn.dto.resp.RespResult;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.enumeration.domainmerage.CdnRoute;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.service.InstallationStateService;
import com.kuocai.cdn.service.SetupDiagnosticsService;
import com.kuocai.cdn.service.SetupDomainService;
import com.kuocai.cdn.service.SetupModuleService;
import com.kuocai.cdn.service.SysConfigService;
import com.kuocai.cdn.service.SysUserService;
import com.kuocai.cdn.util.Assert;
import com.kuocai.cdn.util.JedisUtil;
import com.kuocai.cdn.util.JwtUtil;
import com.kuocai.cdn.util.SupportedVendorUtils;
import com.kuocai.cdn.vo.InstallationStateVo;
import com.kuocai.cdn.vo.WebsiteBaseConfigVo;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.Map;
import java.util.List;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/setup")
public class SetupController {

    private final InstallationStateService installationStateService;
    private final SetupDiagnosticsService diagnosticsService;
    private final SetupDomainService domainService;
    private final SetupModuleService moduleService;
    private final SysUserService userService;
    private final SysConfigService sysConfigService;

    public SetupController(InstallationStateService installationStateService,
                           SetupDiagnosticsService diagnosticsService,
                           SetupDomainService domainService,
                           SetupModuleService moduleService,
                           SysUserService userService,
                           SysConfigService sysConfigService) {
        this.installationStateService = installationStateService;
        this.diagnosticsService = diagnosticsService;
        this.domainService = domainService;
        this.moduleService = moduleService;
        this.userService = userService;
        this.sysConfigService = sysConfigService;
    }

    @GetMapping("/status")
    public RespResult status(HttpServletRequest request) {
        InstallationStateVo state = installationStateService.getState();
        JSONObject data = new JSONObject(true);
        Map<String, String> claims = JwtUtil.claimsFormRequest(request);
        boolean admin = claims != null && "admin".equals(claims.get("roleCode"))
                && claims.get("userId") != null && claims.get("userId").matches("[1-9][0-9]{0,18}");
        if (!admin || !InstallationStateVo.PENDING.equals(state.getStatus())) {
            // Keep the public installation indicator suitable for the deployment health check.
            JSONObject summary = new JSONObject(true);
            summary.put("status", state.getStatus());
            data.put("installation", summary);
            return RespResult.success("初始化状态查询成功", data);
        }
        state.setModuleTestHashes(null);
        data.put("installation", state);
        data.put("diagnostics", diagnosticsService.diagnose());
        data.put("vendors", SupportedVendorUtils.allVendorOptions().stream()
                .filter(item -> isSelectableDefaultRoute(item.get("code")))
                .collect(Collectors.toList()));
        WebsiteBaseConfigVo website = sysConfigService.getConfigContentVo(
                WebsiteBaseConfigVo.class, ConfigBizTypeConstants.WEBSITE_BASE_CONFIG);
        if (website != null) {
            // This VO has no credentials and is safe to return to the setup page.
            data.put("website", website);
        }
        return RespResult.success("初始化状态查询成功", data);
    }

    @PostMapping("/admin")
    public RespResult admin(@RequestBody SetupAdminRequest request, HttpServletRequest servletRequest) {
        try {
            Long adminId = requirePendingAdmin(servletRequest);
            SysUser admin = userService.queryById(adminId);
            if (admin == null || !Long.valueOf(1L).equals(admin.getRoleId()) || request == null || Assert.isEmpty(request.getCurrentPassword())
                    || !userService.checkUserAccountLogin(admin, request.getCurrentPassword())) {
                return RespResult.fail("当前临时管理员密码不正确");
            }
            if (Assert.isEmpty(request.getUserName()) || request.getUserName().trim().length() < 2) {
                return RespResult.fail("管理员账号至少需要 2 个字符");
            }
            try {
                installationStateService.configureAdmin(adminId, admin.getUserPwd(), request.getUserName().trim(),
                        trimToNull(request.getEmail()), request.getNewPassword());
            } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException
                    | IllegalStateException unavailable) {
                return RespResult.fail("管理员资料保存结果待核对，请重新登录后确认初始化进度");
            }
            try {
                JedisUtil.delKey("user:" + adminId);
            } catch (RuntimeException unavailable) {
                return RespResult.fail("管理员资料已保存，缓存刷新失败，请恢复缓存后使用新密码重新登录");
            }
            return RespResult.success("管理员账号已更新");
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }

    @PostMapping("/domain/verify")
    public RespResult verifyDomain(@RequestBody SetupDomainRequest request, HttpServletRequest servletRequest) {
        try {
            Long adminId = requirePendingAdmin(servletRequest);
            long revision = installationStateService.getState().getRevision();
            JSONObject result = domainService.verify(request == null ? null : request.getDomain());
            String domain = result.getString("domain");
            installationStateService.update(state -> {
                if (state.getRevision() != revision) throw new IllegalStateException("初始化进度已变化，请重新验证");
                state.setDomain(domain);
                state.setDomainVerified(true);
                state.setProxyConfigured(false);
                state.setCurrentStep(Math.max(state.getCurrentStep(), 4));
            }, adminId);
            return RespResult.success("域名解析和 HTTP 端口验证通过", result);
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        } catch (SysConfigService.RefreshFailedException committed) {
            return RespResult.fail(committed.getMessage());
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException
                | IllegalStateException failure) {
            return RespResult.fail("初始化资料未能确认，请重新读取当前进度并核对配置");
        }
    }

    @PostMapping("/domain/apply")
    public RespResult applyDomain(@RequestBody SetupDomainRequest request, HttpServletRequest servletRequest) {
        try {
            Long adminId = requirePendingAdmin(servletRequest);
            String domain = domainService.normalizeDomain(request == null ? null : request.getDomain());
            InstallationStateVo state = installationStateService.getState();
            if (!Boolean.TRUE.equals(state.getDomainVerified()) || !domain.equals(state.getDomain())) {
                return RespResult.fail("请先重新验证当前域名的 DNS 解析");
            }
            domainService.apply(domain);
            installationStateService.recordProxy(adminId, domain, state.getRevision());
            JSONObject result = new JSONObject(true);
            result.put("url", "https://" + domain + "/setup");
            return RespResult.success("HTTPS 已配置并验证成功", result);
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        } catch (SysConfigService.RefreshFailedException committed) {
            return RespResult.fail(committed.getMessage());
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException
                | IllegalStateException failure) {
            return RespResult.fail("初始化资料未能确认，请重新读取当前进度并核对配置");
        }
    }

    @PostMapping("/website")
    public RespResult website(@RequestBody SetupWebsiteRequest request, HttpServletRequest servletRequest) {
        try {
            Long adminId = requirePendingAdmin(servletRequest);
            if (request == null || request.getWebsiteName() == null || request.getWebsiteName().trim().isEmpty()) {
                return RespResult.fail("网站名称不能为空");
            }
            if (request.getDefaultFlowPrice() == null || request.getDefaultFlowPrice().compareTo(BigDecimal.ZERO) < 0) {
                return RespResult.fail("默认流量单价不能小于 0");
            }
            if (request.getMaxDomainCount() == null || request.getMaxDomainCount() < 1) {
                return RespResult.fail("普通用户域名数量必须大于 0");
            }
            if (!isSelectableDefaultRoute(request.getDefaultUserRoute())) {
                return RespResult.fail("默认厂商不在开源版支持范围内");
            }
            installationStateService.saveWebsite(adminId, () -> {
                WebsiteBaseConfigVo config = sysConfigService.getConfigContentVo(
                        WebsiteBaseConfigVo.class, ConfigBizTypeConstants.WEBSITE_BASE_CONFIG);
                if (config == null) {
                    config = new WebsiteBaseConfigVo();
                }
                config.setWebsiteName(request.getWebsiteName().trim());
                config.setWebsiteLogoImg(trimToNull(request.getWebsiteLogoImg()));
                config.setWebsiteIconImg(trimToNull(request.getWebsiteIconImg()));
                config.setIcpNumber(trimToNull(request.getIcpNumber()));
                config.setDefaultFlowPrice(request.getDefaultFlowPrice());
                config.setMaxDomainCount(request.getMaxDomainCount());
                config.setMaxDomainCountProxy(0);
                config.setDefaultUserRoute(request.getDefaultUserRoute());
                applyWebsiteDefaults(config);
                sysConfigService.saveConfig(config, ConfigBizTypeConstants.WEBSITE_BASE_CONFIG, adminId);
            });
            return RespResult.success("网站基础配置已保存");
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        } catch (SysConfigService.RefreshFailedException committed) {
            return RespResult.fail(committed.getMessage());
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException
                | IllegalStateException failure) {
            return RespResult.fail("初始化资料未能确认，请重新读取当前进度并核对配置");
        }
    }

    @PostMapping("/module/{module}/test")
    public RespResult testModule(@PathVariable String module, @RequestBody SetupModuleRequest request,
                                 HttpServletRequest servletRequest) {
        try {
            Long adminId = requirePendingAdmin(servletRequest);
            return RespResult.success(moduleService.test(module, request, adminId));
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        } catch (SysConfigService.RefreshFailedException committed) {
            return RespResult.fail(committed.getMessage());
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException
                | IllegalStateException failure) {
            return RespResult.fail("初始化资料未能确认，请重新读取当前进度并核对配置");
        }
    }

    @PostMapping("/module/{module}/save")
    public RespResult saveModule(@PathVariable String module, @RequestBody SetupModuleRequest request,
                                 HttpServletRequest servletRequest) {
        try {
            Long adminId = requirePendingAdmin(servletRequest);
            moduleService.save(module, request, adminId);
            return RespResult.success(Boolean.TRUE.equals(request.getEnabled()) ? "模块配置已保存" : "模块已跳过");
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        } catch (SysConfigService.RefreshFailedException committed) {
            return RespResult.fail(committed.getMessage());
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException
                | IllegalStateException failure) {
            return RespResult.fail("初始化资料未能确认，请重新读取当前进度并核对配置");
        }
    }

    @PostMapping("/complete")
    public RespResult complete(HttpServletRequest servletRequest) {
        try {
            Long adminId = requirePendingAdmin(servletRequest);
            JSONObject diagnostics = diagnosticsService.diagnose();
            for (String service : diagnostics.keySet()) {
                JSONObject item = diagnostics.getJSONObject(service);
                if (item == null || !item.getBooleanValue("ok")) {
                    String message = item == null ? "未检测" : item.getString("message");
                    return RespResult.fail("基础服务检查未通过：" + service + "（" + message + "）");
                }
            }
            String currentHost = servletRequest.getHeader("X-Forwarded-Host");
            if (Assert.isEmpty(currentHost)) {
                currentHost = servletRequest.getHeader("Host");
            }
            InstallationStateVo checked = installationStateService.getState();
            String configuredDomain = checked.getDomain();
            if (Assert.isEmpty(configuredDomain) || !Boolean.TRUE.equals(checked.getDomainVerified())
                    || !Boolean.TRUE.equals(checked.getProxyConfigured())) {
                return RespResult.fail("请先完成域名和 HTTPS 验证");
            }
            if (!domainService.normalizeHost(currentHost).equals(configuredDomain)) {
                return RespResult.fail("请先通过 https://" + configuredDomain + "/kuocaiadmin 登录，再完成初始化");
            }
            WebsiteBaseConfigVo website = sysConfigService.getConfigContentVo(
                    WebsiteBaseConfigVo.class, ConfigBizTypeConstants.WEBSITE_BASE_CONFIG);
            if (website == null || Assert.isEmpty(website.getDefaultUserRoute())) {
                return RespResult.fail("请先配置网站默认厂商");
            }
            if (!isSelectableDefaultRoute(website.getDefaultUserRoute())) {
                return RespResult.fail("网站默认厂商配置无效");
            }
            InstallationStateVo completed = installationStateService.complete(adminId, configuredDomain, checked.getRevision());
            JSONObject result = new JSONObject(true);
            result.put("redirect", "https://" + completed.getDomain() + "/dashboard");
            return RespResult.success("首次初始化已完成", result);
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        } catch (SysConfigService.RefreshFailedException committed) {
            return RespResult.fail(committed.getMessage());
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException
                | IllegalStateException failure) {
            return RespResult.fail("初始化资料未能确认，请重新读取当前进度并核对配置");
        }
    }

    private Long requirePendingAdmin(HttpServletRequest request) throws BusinessException {
        if (!installationStateService.isPending()) {
            throw new BusinessException("系统已经完成初始化");
        }
        Map<String, String> claims = JwtUtil.claimsFormRequest(request);
        if (Assert.isEmpty(claims) || !"admin".equals(claims.get("roleCode"))) {
            throw new BusinessException("只有管理员可以执行首次初始化");
        }
        String id = claims.get("userId");
        if (id == null || !id.matches("[1-9][0-9]{0,18}")) throw new BusinessException("请重新登录管理员账号");
        try {
            return Long.valueOf(id);
        } catch (NumberFormatException badId) {
            throw new BusinessException("请重新登录管理员账号");
        }
    }

    private String trimToNull(String value) {
        return Assert.isEmpty(value) ? null : value.trim();
    }

    private void applyWebsiteDefaults(WebsiteBaseConfigVo config) {
        if (Assert.isEmpty(config.getDefaultAvatarImg())) config.setDefaultAvatarImg("/common/default-avatar.png");
        if (Assert.isEmpty(config.getAdminPath())) config.setAdminPath("kuocaiadmin");
        if (config.getExpireTime() == null) config.setExpireTime(30);
        config.setMaxDomainCountProxy(0);
        config.setInviteRewardGb(0);
        config.setInvitedRewardGb(0);
        config.setMonthGiftGb(0);
        config.setEdgeoneDomainQuotaEnabled(false);
        config.setEdgeoneFreeDomainQuota(0);
        config.setEdgeoneDomainQuotaPrice(BigDecimal.ZERO);
        config.setEdgeoneDomainQuotaValidDays(0);
        if (config.getHttpsRequestFeeEnabled() == null) config.setHttpsRequestFeeEnabled(false);
        if (config.getHttpsRequestFeeUnitCount() == null) config.setHttpsRequestFeeUnitCount(10000L);
        if (config.getHttpsRequestFeeUnitPrice() == null) config.setHttpsRequestFeeUnitPrice(BigDecimal.ZERO);
    }

    private static boolean isSelectableDefaultRoute(String route) {
        return Assert.notEmpty(route)
                && SupportedVendorUtils.allVendorCodes().contains(route)
                && !CdnRoute.MULTI_CDN.getCode().equals(route)
                && !CdnRoute.SELF_HOSTED.getCode().equals(route);
    }
}
