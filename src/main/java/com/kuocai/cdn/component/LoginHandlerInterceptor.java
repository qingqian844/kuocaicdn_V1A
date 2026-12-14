package com.kuocai.cdn.component;

import com.kuocai.cdn.dto.resp.RespResult;
import com.kuocai.cdn.util.Assert;
import com.kuocai.cdn.util.AdminPathUtils;
import com.kuocai.cdn.util.JedisUtil;
import com.kuocai.cdn.util.JwtUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.annotation.Nonnull;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.util.Arrays;
import java.util.Map;

/**
 * 登录拦截器
 *
 * @author XUEW
 * @date 下午8:58 2023/2/12
 */
@Slf4j
@Component
public class LoginHandlerInterceptor implements HandlerInterceptor {

    /**
     * 在目标方式执行之前执行
     */
    @Override
    public boolean preHandle(HttpServletRequest request, @Nonnull HttpServletResponse response, @Nonnull Object handler) throws Exception {
        if (AdminPathUtils.isConfiguredRequestPath(request.getRequestURI())) {
            return true;
        }
        Map<String, String> userMap = JwtUtil.claimsFormRequest(request);
        if (Assert.isEmpty(userMap)) {
            // Auth Token To userMap 转换失败
            if (isAjaxRequest(request)) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                writeJson(response, RespResult.fail("登录已过期，请重新登录"));
                return false;
            }
            // getParameterMap also contains form parts. Never put a submitted form in a URL.
            String redirectUrl = "/user-login";
            if ("GET".equals(request.getMethod())) {
                String callback = request.getRequestURI();
                String query = request.getQueryString();
                if (Assert.notEmpty(query)) {
                    callback += "?" + query;
                }
                redirectUrl += "?callback=" + URLEncoder.encode(callback, "UTF-8");
            }
            response.sendRedirect(redirectUrl);
            return false;
        }
        // 封禁
        if (JedisUtil.exists(String.format("banned:%s", userMap.get("userId")))) {
            String[] bannedPassUris = {"/logout"};
            if (!Arrays.asList(bannedPassUris).contains(request.getRequestURI())) {
                response.sendRedirect("/banned");
                return false;
            }
        }
        // END 封禁
        // Token 验证通过 传递 userId
        request.setAttribute("userId", Long.valueOf(userMap.get("userId")));
        return true;
    }

    private boolean isAjaxRequest(HttpServletRequest request) {
        String requestedWith = request.getHeader("X-Requested-With");
        String accept = request.getHeader("Accept");
        return "XMLHttpRequest".equalsIgnoreCase(requestedWith)
                || (accept != null && accept.contains("application/json"));
    }

    private void writeJson(HttpServletResponse response, RespResult result) throws Exception {
        response.setContentType("application/json;charset=utf-8");
        response.getWriter().write(result.toString());
    }
}
