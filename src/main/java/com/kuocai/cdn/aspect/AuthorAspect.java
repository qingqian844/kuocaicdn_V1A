package com.kuocai.cdn.aspect;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.kuocai.cdn.annotation.AuthorLimiter;
import com.kuocai.cdn.controller.base.BaseController;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.exception.AuthorityException;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * @author xiaobo
 * @date 2023/4/18
 */
@Slf4j
@Aspect
@Component
public class AuthorAspect {

    @Resource
    private HttpServletResponse response;

    public static final String ADMIN = "admin";

    public static final String REST = "rest";

    /**
     * description: 权限验证
     *
     * @param joinPoint     切入点
     * @param authorLimiter 注解
     * @author bo
     */
    @Before("@annotation(authorLimiter)")
    public void checkAdminPermission(JoinPoint joinPoint, AuthorLimiter authorLimiter) throws AuthorityException {
        // 获取请求的类名
        String className = joinPoint.getTarget().getClass().getName();
        // 获取目标方法所在的类
        Object target = joinPoint.getTarget();
        // 获取类中的字段
        String loginUserRoleCode = (String) BeanUtil.getFieldValue(target, "loginUserRoleCode");
        if (!ADMIN.equals(loginUserRoleCode)) {
            // Never format the full user object: it includes credentials and personal fields.
            SysUser actor = target instanceof BaseController ? ((BaseController) target).getLoginUser() : null;
            String actorId = actor == null || actor.getId() == null ? "unknown" : actor.getId().toString();
            String denied = "当前用户[" + actorId + "]无权限访问[" + joinPoint.getSignature() + "]";
            if (StrUtil.contains(className, REST)) {
                throw new AuthorityException(denied).log();
            }
            try {
                response.sendRedirect("401");
            } catch (IOException e) {
                throw new AuthorityException(denied).log();
            }
        }
    }
}
