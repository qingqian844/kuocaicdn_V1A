package com.kuocai.cdn.controller.rest;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.annotation.AuthorLimiter;
import com.kuocai.cdn.annotation.RateLimiter;
import com.kuocai.cdn.annotation.SysLog;
import com.kuocai.cdn.controller.base.BaseController;
import com.kuocai.cdn.dto.SelfHostedGroupSaveRequest;
import com.kuocai.cdn.dto.SelfHostedNodeSaveRequest;
import com.kuocai.cdn.dto.resp.RespResult;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.util.JwtUtil;
import java.util.Map;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.service.SelfHostedCdnService;
import com.kuocai.cdn.service.SshHostKeyTrustService;
import com.kuocai.cdn.service.SshHostKeyCsrfGuard;
import com.kuocai.cdn.service.SelfHostedNodeInstallService;
import com.kuocai.cdn.service.SelfHostedNodeTelemetryService;
import org.springframework.context.annotation.Scope;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;

@RestController
@RequestMapping("SelfHostedNode")
@Scope("request")
public class SelfHostedNodeController extends BaseController {
    private final SelfHostedCdnService selfHostedCdnService;
    private final SshHostKeyTrustService sshHostKeyTrustService;
    private final SelfHostedNodeInstallService installService;
    private final SelfHostedNodeTelemetryService telemetryService;

    public SelfHostedNodeController(SelfHostedCdnService selfHostedCdnService,
                                    SelfHostedNodeInstallService installService,
                                    SelfHostedNodeTelemetryService telemetryService,
                                    SshHostKeyTrustService sshHostKeyTrustService) {
        this.selfHostedCdnService = selfHostedCdnService;
        this.sshHostKeyTrustService = sshHostKeyTrustService;
        this.installService = installService;
        this.telemetryService = telemetryService;
    }

    @AuthorLimiter
    @GetMapping("list")
    public RespResult list() {
        return RespResult.success("查询成功", selfHostedCdnService.listNodeViews());
    }

    @AuthorLimiter
    @GetMapping("groups")
    public RespResult groups() {
        return RespResult.success("查询成功", selfHostedCdnService.listGroups());
    }

    @AuthorLimiter
    @GetMapping("history")
    public RespResult history(Long id, String range) {
        if (id == null) {
            return RespResult.fail("节点 ID 不能为空");
        }
        try {
            JSONObject data = telemetryService.history(selfHostedCdnService.getNode(id), range);
            data.put("node", selfHostedCdnService.nodeView(id));
            return RespResult.success("查询成功", data);
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }

    @AuthorLimiter
    @RateLimiter
    @PostMapping("save")
    @SysLog(module = "系统设置", describe = "保存自建CDN节点")
    public RespResult save(@RequestBody SelfHostedNodeSaveRequest request, HttpServletRequest current) {
        if (sshAdminId(current)==null || !validSshCsrf(current)) return RespResult.fail("SSH 安全校验失败，请刷新后重试");
        if (request==null) return RespResult.fail("请求无效");
        try {
            return RespResult.success("节点保存成功", selfHostedCdnService.saveNode(request));
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }

    @AuthorLimiter
    @RateLimiter
    @PostMapping("saveGroup")
    @SysLog(module = "系统设置", describe = "保存自建CDN节点组")
    public RespResult saveGroup(@RequestBody SelfHostedGroupSaveRequest request) {
        try {
            return RespResult.success("节点组保存成功", selfHostedCdnService.saveGroup(request));
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }

    @AuthorLimiter
    @RateLimiter
    @PostMapping("status")
    @SysLog(module = "系统设置", describe = "修改自建CDN节点状态")
    public RespResult status(@RequestParam(value="id", required=false) Long id, @RequestParam(value="enabled", required=false) Boolean enabled, HttpServletRequest current) {
        if (sshAdminId(current)==null || !validSshCsrf(current)) return RespResult.fail("SSH 安全校验失败，请刷新后重试");
        if (id==null || enabled==null) return RespResult.fail("请求无效");
        try {
            selfHostedCdnService.setNodeEnabled(id, Boolean.TRUE.equals(enabled));
            return RespResult.success("节点状态已更新");
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }

    @AuthorLimiter
    @RateLimiter
    @PostMapping("delete")
    @SysLog(module = "系统设置", describe = "删除自建CDN节点")
    public RespResult delete(@RequestParam(value="id", required=false) Long id, HttpServletRequest current) {
        if (sshAdminId(current)==null || !validSshCsrf(current)) return RespResult.fail("SSH 安全校验失败，请刷新后重试");
        if (id==null) return RespResult.fail("请求无效");
        try {
            selfHostedCdnService.deleteNode(id);
            return RespResult.success("节点已删除");
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }

    @AuthorLimiter
    @RateLimiter
    @PostMapping("syncDns")
    @SysLog(module = "系统设置", describe = "同步自建CDN节点组DNS")
    public RespResult syncDns(Long groupId) {
        try {
            selfHostedCdnService.syncGroupDns(groupId);
            return RespResult.success("节点组 DNS 已同步");
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }

    private Long sshAdminId(HttpServletRequest current) {
        if (current==null || current.getSession(false)==null) return null;
        Map<String,String> claims=JwtUtil.claimsFormRequest(current);
        if (claims==null || claims.get("userId")==null) return null;
        try {
            Long id=Long.valueOf(claims.get("userId"));
            SysUser user=sysUserService.queryById(id);
            return user!=null && Long.valueOf(1L).equals(user.getRoleId()) ? id : null;
        } catch (NumberFormatException e) { return null; }
    }
    @AuthorLimiter
    @GetMapping("host-key/csrf")
    public RespResult hostKeyCsrf(HttpServletRequest current, javax.servlet.http.HttpServletResponse currentResponse) {
        if (sshAdminId(current)==null || !SshHostKeyCsrfGuard.sameOrigin(current)) return RespResult.fail("SSH 安全校验失败，请刷新后重试");
        currentResponse.setHeader("Cache-Control", "no-store");
        JSONObject data=new JSONObject(); data.put("csrfToken",SshHostKeyCsrfGuard.issue(current.getSession(false)));
        return RespResult.success("安全校验令牌已就绪",data);
    }
    private boolean validSshCsrf(HttpServletRequest current) {
        return current!=null && SshHostKeyCsrfGuard.sameOrigin(current) &&
               SshHostKeyCsrfGuard.verify(current.getSession(false),current.getHeader("X-Kuocai-CSRF"));
    }

    @AuthorLimiter
    @RateLimiter
    @PostMapping("host-key/probe")
    public RespResult probeHostKey(@RequestBody JSONObject input, HttpServletRequest current) {
        Long actor=sshAdminId(current);
        if (actor==null || !validSshCsrf(current)) return RespResult.fail("SSH 安全校验失败，请刷新后重试");
        try {
            Long id=input.getLong("id");
            if (id==null) return RespResult.fail("请求无效");
            return RespResult.success("请通过独立可信渠道核对",sshHostKeyTrustService.probe(id,actor,current.getSession(false).getId()));
        } catch (BusinessException e) { return RespResult.fail(e.getMessage()); }
    }

    @AuthorLimiter
    @RateLimiter
    @PostMapping("host-key/confirm")
    public RespResult confirmHostKey(@RequestBody JSONObject input, HttpServletRequest current) {
        Long actor=sshAdminId(current);
        if (actor==null || !validSshCsrf(current)) return RespResult.fail("SSH 安全校验失败，请刷新后重试");
        try {
            Long id=input.getLong("id");
            if (id==null) return RespResult.fail("请求无效");
            sshHostKeyTrustService.confirm(id,actor,current.getSession(false).getId(),input.getString("challenge"),input.getString("fingerprint"));
            return RespResult.success("主机密钥已确认");
        } catch (BusinessException e) { return RespResult.fail(e.getMessage()); }
    }

    @AuthorLimiter
    @RateLimiter
    @PostMapping("host-key/status")
    public RespResult hostKeyOperationStatus(@RequestBody JSONObject input, HttpServletRequest current) {
        Long actor=sshAdminId(current);
        if (actor==null || !validSshCsrf(current)) return RespResult.fail("SSH 安全校验失败，请刷新后重试");
        try {
            Long id=input.getLong("id");
            if (id==null) return RespResult.fail("请求无效");
            JSONObject status = sshHostKeyTrustService.operationStatus(id);
            if ("idle".equals(status.getString("state")) && status.getString("endpointRef") != null) {
                try {
                    status.put("installPlan",installService.describeInstall(id,status.getString("endpointRef")));
                } catch (BusinessException unavailable) {
                    status.put("installBlocked",unavailable.getMessage());
                }
            }
            return RespResult.success("操作状态仅供人工核查，不代表实例或目标已停止",status);
        } catch (BusinessException e) { return RespResult.fail(e.getMessage()); }
    }

    @AuthorLimiter
    @RateLimiter
    @PostMapping("host-key/recover")
    public RespResult recoverHostKeyOperation(@RequestBody JSONObject input, HttpServletRequest current) {
        Long actor=sshAdminId(current);
        if (actor==null || !validSshCsrf(current)) return RespResult.fail("SSH 安全校验失败，请刷新后重试");
        try {
            Long id=input.getLong("id");
            if (id==null) return RespResult.fail("请求无效");
            sshHostKeyTrustService.recoverOrphan(id,actor,current.getSession(false).getId(),input.getString("operationRef"),input.getString("evidence"),input.getString("acknowledgement"),input.getString("activeAcknowledgement"));
            return RespResult.success("已记录人工核查并解除异常状态");
        } catch (BusinessException e) { return RespResult.fail(e.getMessage()); }
    }

    @AuthorLimiter
    @RateLimiter
    @PostMapping("test")
    public RespResult test(@RequestParam(value="id", required=false) Long id, HttpServletRequest current) {
        if (sshAdminId(current)==null || !validSshCsrf(current)) return RespResult.fail("SSH 安全校验失败，请刷新后重试");
        if (id==null) return RespResult.fail("请求无效");
        try {
            return RespResult.success(installService.test(id));
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }

    @AuthorLimiter
    @RateLimiter
    @PostMapping("install")
    public RespResult install(@RequestParam(value="id", required=false) Long id, HttpServletRequest request) {
        Long actor=sshAdminId(request);
        if (actor==null || !validSshCsrf(request)) return RespResult.fail("SSH 安全校验失败，请刷新后重试");
        if (id==null) return RespResult.fail("请求无效");
        try {
            String transientPassword = request.getParameter("sshPassword");
            return RespResult.success(installService.install(
                    id, request.getParameter("installRef"), transientPassword, request.getParameter("endpointRef"),
                    actor,request.getSession(false).getId()));
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }


}
