package com.kuocai.cdn.component;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.config.SystemConfig;
import com.kuocai.cdn.aspect.AuditArguments;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import com.kuocai.cdn.dto.resp.RespError;
import com.kuocai.cdn.exception.AuthorityException;
import com.kuocai.cdn.exception.ServerBusyException;
import com.kuocai.cdn.util.Assert;
import com.kuocai.cdn.util.TraceIdUtil;
import io.sentry.Sentry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.ui.Model;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.ModelAndView;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.Map;

@Slf4j
@ControllerAdvice
public class GlobalExceptionHandler {
    @ModelAttribute
    public void addErrorPageBranding(Map<String, Object> model) {
        if (!model.containsKey("websiteBaseConfig")) {
            model.put("websiteBaseConfig", SystemConfig.websiteBaseConfig);
        }
        if (!model.containsKey("dashboardLogo")
                && Assert.notEmpty(SystemConfig.websiteBaseConfig)
                && Assert.notEmpty(SystemConfig.websiteBaseConfig.getWebsiteLogoImg())) {
            model.put("dashboardLogo", SystemConfig.websiteBaseConfig.getWebsiteLogoImg());
        }
        if (!model.containsKey("dashboardIcon")
                && Assert.notEmpty(SystemConfig.websiteBaseConfig)
                && Assert.notEmpty(SystemConfig.websiteBaseConfig.getWebsiteIconImg())) {
            model.put("dashboardIcon", SystemConfig.websiteBaseConfig.getWebsiteIconImg());
        }
    }

    /** Binding errors can carry entire rejected configuration fields in the exception message. */
    static boolean privateRequest(HttpServletRequest request) {
        Object handler = request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE);
        if (handler instanceof HandlerMethod
                && AuditArguments.requiresRedaction(((HandlerMethod) handler).getMethod())) return true;
        String uri = request.getRequestURI();
        String prefix = request.getContextPath();
        if (uri == null) return true;
        if (prefix != null && uri.startsWith(prefix)) uri = uri.substring(prefix.length());
        return uri.startsWith("/SysConfig/") || uri.startsWith("/api/setup/")
                || uri.startsWith("/SysUser/") || uri.startsWith("/VendorAccount/")
                || uri.startsWith("/RealNameAuthentication/") || uri.startsWith("/FaceCertifyVerify/")
                || uri.startsWith("/authentication-real-name") || uri.startsWith("/alipay-authentication");
    }

    /** A URL can contain path parameters, including verification identifiers. */
    static String reportUrl(HttpServletRequest request) {
        if (privateRequest(request)) return "[protected]";
        return request.getRequestURL() != null ? request.getRequestURL().toString() : "unknown";
    }

    private static void recordFailure(HttpServletRequest request, Exception error) {
        if (privateRequest(request)) {
            log.error("受保护请求处理失败，异常类型[{}]", error.getClass().getName());
            return;
        }
        Sentry.captureException(error);
        log.error("发生错误：", error);
    }

    private static boolean isAjax(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        if (accept != null && accept.contains(MediaType.APPLICATION_JSON_VALUE)) {
            return true;
        }
        String xRequestedWith = request.getHeader("X-Requested-With");
        if (null == xRequestedWith) {
            return false;
        }
        return xRequestedWith.contains("XMLHttpRequest");
        // return request.getHeader("Accept").contains(MediaType.APPLICATION_JSON_VALUE) || (null != request.getHeader("X-Requested-With") && request.getHeader("X-Requested-With").contains("XMLHttpRequest"));
    }

    @ResponseBody
    @ExceptionHandler(value = HttpRequestMethodNotSupportedException.class)
    public RespError handleMethodNotSupported(HttpRequestMethodNotSupportedException e,
                                               HttpServletRequest request,
                                               HttpServletResponse response) {
        RespError error = new RespError();
        response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
        error.setCode("METHOD_NOT_ALLOWED");
        Object traceId = request.getAttribute(TraceIdUtil.KEY);
        error.setMessage("页面脚本已过期，请刷新页面后重新提交 (" + (traceId != null ? traceId.toString() : "none") + ")");
        String requestUrl = "unknown";
        try {
            requestUrl = reportUrl(request);
        } catch (Exception ex) {
            log.warn("请求地址不可用");
        }
        error.setRequestUrl(requestUrl);
        error.setException("");
        log.error("请求方式不正确，异常类型[{}]", e.getClass().getName());
        return error;
    }

    @ExceptionHandler(value = Exception.class)
    public Object handleException(Exception e, HttpServletRequest request, HttpServletResponse response, Model model) {
        try {
            // An undeclared checked exception from an authorization aspect is wrapped by the proxy.
            if (e instanceof UndeclaredThrowableException && e.getCause() instanceof AuthorityException) {
                e = (AuthorityException) e.getCause();
            }
            if (isAjax(request) || e instanceof AuthorityException) {
                RespError error = new RespError();
                String message;
                if (e instanceof ServerBusyException) {
                    error.setCode("SERVER_BUSY");
                    message = "服务器繁忙，请稍后再试";
                    response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                    log.error("服务器繁忙，异常类型[{}]", e.getClass().getName());
                } else if (e instanceof AuthorityException) {
                    error.setCode("NO_AUTHORITY");
                    message = "当前用户无权限访问";
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    log.error("操作权限不足，异常类型[{}]", e.getClass().getName());
                } else if (e instanceof HttpRequestMethodNotSupportedException) {
                    error.setCode("METHOD_NOT_ALLOWED");
                    message = "页面脚本已过期，请刷新页面后重新提交";
                    response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
                    log.error("请求方式不正确，异常类型[{}]", e.getClass().getName());
                } else {
                    error.setCode("INTERNAL_SERVER_ERROR");
                    message = "请求发生错误，请稍后再试";
                    response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
                    recordFailure(request, e);
                }
                Object traceId = request.getAttribute(TraceIdUtil.KEY);
                message += " (" + (traceId != null ? traceId.toString() : "none") + ")";
                error.setMessage(message);

                String requestUrl = "unknown";
                try {
                    requestUrl = reportUrl(request);
                } catch (Exception ex) {
                    log.warn("请求地址不可用");
                }
                error.setRequestUrl(requestUrl);

                error.setException("");
                response.setContentType("application/json;charset=utf-8");
                response.getWriter().write(JSONObject.toJSONString(error));
                response.flushBuffer();
                return new ModelAndView();
            } else {
                if (e instanceof HttpRequestMethodNotSupportedException) {
                    RespError error = new RespError();
                    response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
                    error.setCode("METHOD_NOT_ALLOWED");
                    Object traceId = request.getAttribute(TraceIdUtil.KEY);
                    error.setMessage("页面脚本已过期，请刷新页面后重新提交 (" + (traceId != null ? traceId.toString() : "none") + ")");
                    String requestUrl = "unknown";
                    try {
                        requestUrl = reportUrl(request);
                    } catch (Exception ex) {
                        log.warn("请求地址不可用");
                    }
                    error.setRequestUrl(requestUrl);
                    error.setException("");
                    response.setContentType("application/json;charset=utf-8");
                    response.getWriter().write(JSONObject.toJSONString(error));
                    response.flushBuffer();
                    log.error("请求方式不正确，异常类型[{}]", e.getClass().getName());
                    return new ModelAndView();
                }
                recordFailure(request, e);
                ModelAndView modelAndView = new ModelAndView();
                modelAndView.setViewName("error/500");
                modelAndView.setStatus(HttpStatus.INTERNAL_SERVER_ERROR);
                return modelAndView;
            }
        } catch (Exception handlerEx) {
            log.error("异常处理器失败，异常类型[{}]", handlerEx.getClass().getName());
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            return null;
        }
    }
}
