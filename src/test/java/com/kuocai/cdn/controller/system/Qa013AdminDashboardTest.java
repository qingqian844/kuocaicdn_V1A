package com.kuocai.cdn.controller.system;

import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.vo.WebsiteBaseConfigVo;
import com.kuocai.cdn.vo.WebsitePermissionConfigVo;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring5.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import java.math.BigDecimal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class Qa013AdminDashboardTest {
    private static String adminPage(Long count) {
        MockServletContext app=new MockServletContext();
        MockHttpServletRequest request=new MockHttpServletRequest(app,"GET","/dashboard");
        WebContext ctx=new WebContext(request,new MockHttpServletResponse(),app,Locale.SIMPLIFIED_CHINESE);
        SysUser admin=SysUser.builder().id(1L).roleId(1L).userName("qa013admin")
                .email("qa013admin@example.invalid").status("certified").build();
        for(String key:Arrays.asList("loginUser","loginUserRoleCode")) {
            Object value=key.equals("loginUser")?admin:"admin";
            request.getSession().setAttribute(key,value);
            ctx.setVariable(key,value);
        }
        ctx.setVariable("websiteBaseConfig",WebsiteBaseConfigVo.builder().websiteName("QA013").build());
        ctx.setVariable("websitePermissionConfig",new WebsitePermissionConfigVo());
        for(String key:Arrays.asList("openAgent","selfHostedPortForwardEnabled","scdnIntegrationEnabled"))ctx.setVariable(key,false);
        for(String key:Arrays.asList("unReadMessages","queryRankingList"))ctx.setVariable(key,Collections.emptyList());
        for(String key:Arrays.asList("orderCount","certificateCount","userCount"))ctx.setVariable(key,0L);
        ctx.setVariable("domainCount",count);
        Map<String,BigDecimal> balances=new HashMap<>();
        balances.put("totalRecharge",BigDecimal.ZERO);
        balances.put("difference",BigDecimal.ZERO);
        ctx.setVariable("allAccountInfo",balances);
        for(String suffix:Arrays.asList("Login","Register")){
            Map<String,List<String>> week=new HashMap<>();
            for(String prefix:Arrays.asList("thisWeek","lastWeek"))week.put(prefix+suffix,Collections.nCopies(7,"0"));
            ctx.setVariable("week"+suffix+"Count",week);
        }
        ClassLoaderTemplateResolver resolver=new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode("HTML");
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine engine=new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        String html=engine.process("admin/dashboard",ctx);
        assertTrue(html.contains("id=\"loginUserName\">qa013admin<") && html.trim().endsWith("</html>"));
        assertTrue(html.contains("id=\"ecommerce-overview-1\"") && html.contains("id=\"ecommerce-overview-10\""));
        int init=html.indexOf("if (!document.getElementById('dashboardStatisticsCard'))");
        assertTrue(init>html.indexOf("cb();") && init<html.indexOf("cbFlux(start, end);"));
        return html;
    }
    @Test void noDomainsHasAnExplanationAndNoTrafficCanvases() {
        String html=adminPage(0L);
        assertTrue(html.contains("暂无加速域名"));
        assertFalse(html.contains("id=\"fluxChart\"") || html.contains("id=\"bwChart\"") || html.contains("id=\"dashboardStatisticsCard\""));
    }
    @Test void missingCountIsNotPresentedAsZero() {
        String html=adminPage(null);
        assertTrue(html.contains("暂时无法读取域名数量"));
        assertFalse(html.contains("暂无加速域名")||html.contains("id=\"dashboardStatisticsCard\""));
    }
    @Test void populatedAccountsKeepBothChartsAndDatePicker() {
        String html=adminPage(1L);
        for(String id:Arrays.asList("fluxChart","bwChart","dashboardStatisticsCard","flux-daterangepicker-predefined"))
            assertTrue(html.contains("id=\""+id+"\""));
        assertFalse(html.contains("id=\"adminTrafficEmpty\""));
    }
}
