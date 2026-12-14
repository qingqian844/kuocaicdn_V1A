package com.kuocai.cdn.aspect;


import cn.hutool.core.util.IdUtil;
import com.kuocai.cdn.annotation.SysLog;
import com.kuocai.cdn.dao.OperationLogDao;
import com.kuocai.cdn.dto.resp.RespResult;
import com.kuocai.cdn.entity.OperationLog;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.service.SysUserService;
import com.kuocai.cdn.util.JwtUtil;
import java.util.Map;
import com.kuocai.cdn.util.Assert;
import com.kuocai.cdn.util.BrowserUtils;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.annotation.AfterReturning;
import org.aspectj.lang.annotation.AfterThrowing;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.Method;


/**
 * @author xiaobo
 * @date 2022/12/5
 */
@Slf4j
@Aspect
@Component
@SuppressWarnings("all")
public class LogAspect {

    @Resource
    private OperationLogDao operationLogDao;
    @Resource
    private SysUserService sysUserService;

    /**
     * 设置操作日志切入点 记录操作日志 在注解的位置切入代码
     */
    @Pointcut("@annotation(com.kuocai.cdn.annotation.SysLog)")
    public void operLogPointCut() {

    }

    /**
     * 正常返回通知，拦截用户操作日志，连接点正常执行完成后执行， 如果连接点抛出异常，则不会执行
     *
     * @param joinPoint 切入点
     * @param keys      返回结果
     */
    @AfterReturning(value = "operLogPointCut()", returning = "keys")
    public void saveOperLog(JoinPoint joinPoint, Object keys) {
        OperationLog sysOperationLog = new OperationLog();
        boolean safeNodeOperation = false;
        boolean redactedOperation = false;
        try {
            RequestAttributes requestAttributes = RequestContextHolder.getRequestAttributes();
            if (requestAttributes == null) return;
            Object requestReference = requestAttributes.resolveReference(RequestAttributes.REFERENCE_REQUEST);
            if (!(requestReference instanceof HttpServletRequest)) return;
            HttpServletRequest request = (HttpServletRequest) requestReference;
            // 从切面织入点处通过反射机制获取织入点处的方法
            MethodSignature signature = (MethodSignature) joinPoint.getSignature();
            // 获取切入点所在的方法
            Method method = signature.getMethod();
            // The user, account and successful creation event have already committed together.
            // Keep rejected attempts on this independent, redacted failure path.
            if (AuditArguments.adminCreation(method) && keys instanceof RespResult
                    && "SUCCESS".equals(((RespResult) keys).getCode())) return;
            redactedOperation = AuditArguments.requiresRedaction(method);
            safeNodeOperation = NodeOperationAuditFormatter.applies(joinPoint.getTarget(),method);
            SysUser loginUser;
            if (safeNodeOperation) {
                Map<String,String> claims=JwtUtil.claimsFormRequest(request);
                String actor=claims==null?null:claims.get("userId");
                loginUser=actor==null?null:sysUserService.queryById(Long.valueOf(actor));
            } else {
                loginUser=(SysUser)request.getSession().getAttribute("loginUser");
            }
            // 获取操作
            SysLog opLog = method.getAnnotation(SysLog.class);
            if (opLog != null) {
                sysOperationLog.setOpDescribe(opLog.describe());
                sysOperationLog.setModule(opLog.module());
            }
            // 获取请求的类名
            String className = joinPoint.getTarget().getClass().getName();
            // 获取请求的方法名
            String methodName = method.getName();
            methodName = className + "." + methodName;
            sysOperationLog.setId(IdUtil.getSnowflake().nextId());
            sysOperationLog.setMethod(methodName);
            sysOperationLog.setRequest(safeNodeOperation
                    ? NodeOperationAuditFormatter.format(method,joinPoint.getArgs(),keys)
                    : AuditArguments.serialize(method, joinPoint.getArgs()));
            if (redactedOperation && ("addUser".equals(method.getName()) || AuditArguments.configuration(method)
                    || AuditArguments.identity(method) || AuditArguments.profile(method))
                    && keys instanceof RespResult) {
                // Only a fixed outcome code belongs in the audit row, never the response body.
                String code = ((RespResult) keys).getCode();
                if ("SUCCESS".equals(code) || "FAIL".equals(code)) {
                    sysOperationLog.setResponse(code);
                }
            }
            // Only the two known identity writes have an audit route. Never copy URL parameters.
            String route = request.getRequestURI();
            if (AuditArguments.identity(method)) {
                route = "/RealNameAuthentication/" + method.getName();
            }
            sysOperationLog.setUrl(route);
            // For node writes, record the transport peer; forwarded headers are untrusted claims.
            sysOperationLog.setIp(safeNodeOperation ? request.getRemoteAddr() : BrowserUtils.getIp(request));
            if (Assert.isEmpty(loginUser)) {
                if (redactedOperation) log.error("记录受保护的操作日志失败");
                else log.error("记录操作日志失败，{}", sysOperationLog);
                return;
            }
            sysOperationLog.setUserId(loginUser.getId());
            sysOperationLog.setUserName(loginUser.getUserName());
            operationLogDao.insert(sysOperationLog);
        } catch (Exception e) {
            if (safeNodeOperation) log.error("记录节点操作日志失败");
            else if (redactedOperation) log.error("记录受保护的操作日志失败");
            else log.error("存储操作日志异常：{}", e.getMessage());
        }
    }

    /** Node write exceptions are recorded without serializing throwable or request objects. */
    @AfterThrowing(value = "operLogPointCut()", throwing = "failure")
    public void saveNodeFailure(JoinPoint joinPoint, Throwable failure) {
        try {
            MethodSignature signature=(MethodSignature)joinPoint.getSignature();
            if (NodeOperationAuditFormatter.applies(joinPoint.getTarget(),signature.getMethod()))
                saveOperLog(joinPoint,null);
        } catch (Exception ignored) {
            log.error("记录节点异常操作日志失败");
        }
    }
}
