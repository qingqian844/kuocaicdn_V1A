package com.kuocai.cdn.controller.system;

import com.kuocai.cdn.entity.LoginDevice;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.vo.WebsiteBaseConfigVo;
import com.kuocai.cdn.vo.WebsitePermissionConfigVo;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring5.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Ordinary HTML comments can still be inlined by Thymeleaf. Exercise the entire view and its real fragments. */
class Qa013DashboardRenderTest {
    String render(LoginDevice device, String status) {
        return render(device, status, 0L);
    }

    String render(LoginDevice device, String status, long domains) {
        return render(device, status, domains, null, false);
    }

    String render(LoginDevice device, String status, long domains, String intro, boolean announcement) {
        return renderView(device, status, domains, intro, announcement, null, null, null);
    }

    private String renderView(LoginDevice device, String status, long domains, String intro,
                              boolean announcement, Boolean submit, Boolean personalReady, String view) {
        MockServletContext servlet = new MockServletContext();
        MockHttpServletRequest request = new MockHttpServletRequest(servlet, "GET", "/dashboard");
        SysUser user = SysUser.builder().id(9013L).roleId(2L).status(status).userName("qa013render")
                .email("qa013render@example.invalid").build();
        if ("certified".equals(status) && submit != null) {
            user.setIdCardNum("synthetic");
            user.setRealName("x");
        }
        request.getSession().setAttribute("loginUser", user);
        request.getSession().setAttribute("loginUserRoleCode", "user");
        WebContext ctx = new WebContext(request, new MockHttpServletResponse(), servlet, Locale.SIMPLIFIED_CHINESE);
        ctx.setVariable("loginUser", user);
        ctx.setVariable("loginUserRoleCode", "user");
        // Use a real bundled image to exercise the configured-brand path in the second fixture.
        String logo = device == null ? null : "/common/default-avatar.png";
        ctx.setVariable("dashboardLogo", logo);
        ctx.setVariable("dashboardIcon", logo);
        ctx.setVariable("websiteBaseConfig", WebsiteBaseConfigVo.builder().websiteName("QA013")
                .websiteAnnouncement(intro).websiteLogoImg(logo).websiteIconImg(logo).build());
        if (announcement) {
            Map<String, Object> record = new HashMap<>();
            record.put("title", "QA013-change");
            record.put("content", "<p>QA013-notice</p>");
            record.put("updateTime", new Date(1000L));
            ctx.setVariable("announcement", record);
        }
        ctx.setVariable("websitePermissionConfig", new WebsitePermissionConfigVo());
        ctx.setVariable("openAgent", false);
        ctx.setVariable("selfHostedPortForwardEnabled", false);
        ctx.setVariable("scdnIntegrationEnabled", false);
        ctx.setVariable("unReadMessages", Collections.emptyList());
        ctx.setVariable("mainLevel1Menus", Collections.emptyList());
        ctx.setVariable("mainLevel2Menus", Collections.emptyList());
        ctx.setVariable("proxyLevel2Menus", Collections.emptyList());
        ctx.setVariable("purchasedFlows", Collections.emptyList());
        ctx.setVariable("recommendCode", "example.invalid/register");
        ctx.setVariable("loginDevice", device);
        Map<String,Long> counts = new HashMap<>();
        counts.put("domainCount", domains);
        counts.put("orderCount", 0L);
        counts.put("certificateCount", 0L);
        ctx.setVariable("countStatistics", counts);

        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode("HTML");
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        if (submit != null) {
            ctx.setVariable("canSubmit", submit);
            if (personalReady != null) ctx.setVariable("faceCertificationReady", personalReady);
            ctx.setVariable("workOrderTypes", Collections.emptyList());
            String output = engine.process(view, ctx);
            assertTrue(output.contains("<html lang=\"zh-CN\""), view);
            assertTrue(output.trim().endsWith("</html>"), view);
            assertTrue(output.contains("id=\"loginUserName\">qa013render<"), view);
            assertFalse(output.contains("/dist/Chart.min.js"), view);
            assertFalse(output.contains("HSChartJS.init("), view);
            assertFalse(output.contains("vendor/chartjs-"), view);
            return output;
        }
        String html = engine.process("user/dashboard", ctx);
        assertTrue(html.contains("服务概览"));
        assertTrue(html.contains("id=\"loginUserName\">qa013render<"));
        assertTrue(html.contains("user.dashboard.widget"));
        assertTrue(html.contains("</main>") && html.contains("</body>") && html.contains("</html>"));
        return html;
    }

    private String identityPage(String state, boolean submit, Boolean configured) {
        String html = renderView(null, state, 0, null, false, submit, configured, "user/account/authentication-real-name");
        assertTrue(html.contains("</html>"));
        return html.substring(html.indexOf("<main"), html.indexOf("</main>"));
    }

    @Test void enterprisePageDoesNotCollectDataWhenPendingOrCertified() {
        String view = "user/account/authentication-real-name-manual-check";
        for (String state : new String[]{"register_not_certified", "certified"}) {
            for (boolean canSubmit : new boolean[]{false, true}) {
                String page = renderView(null, state, 0, null, false, canSubmit, false, view);
                String main = page.substring(page.indexOf("<main"), page.indexOf("</main>"));
                boolean allowed = canSubmit && !"certified".equals(state);
                assertEquals(allowed, main.contains("id=\"enterpriseForm\""));
                assertEquals(allowed, main.contains("id=\"authFileUploader\""));
                assertEquals(allowed, main.contains("id=\"logoUploaderFront\""));
                assertEquals(allowed, main.contains("submitAuthenticationRecord()"));
                assertEquals(allowed, main.contains("填写营业执照上的企业名称"));
                assertFalse(main.contains("本人认证填写"));
                assertEquals(!canSubmit && !"certified".equals(state), main.contains("id=\"enterprisePending\""));
                assertTrue(main.contains("href=\"authentication-real-name-list\""));
            }
        }
    }

    @Test void recordsAndTicketHaveCompleteMarkupWithoutChartDependencies() {
        for (String view : new String[]{"user/account/authentication-real-name-list", "user/work-order/order-create"}) {
            String html = renderView(null, "register_not_certified", 0, null, false, true, false, view);
            assertTrue(html.contains("</main>") && html.contains("</body>"), view);
        }
    }

    private void personalFields(String page, boolean present) {
        for (String id : new String[]{"realNameLabel", "idCardNumLabel", "phoneLabel", "codeBtn", "faceVerifyDiv", "qrCode"}) {
            assertEquals(present, page.contains("id=\"" + id + "\""), id);
        }
        assertEquals(present, page.contains("getAuthCode()"));
    }

    @Test void absentOrUnreadablePersonalSettingsDoNotCollectIdentityFields() {
        for (Boolean ready : new Boolean[]{null, false}) {
            String page = identityPage("register_not_certified", true, ready);
            personalFields(page, false);
            assertTrue(page.contains("个人认证服务暂不可用"));
            assertTrue(page.contains("href=\"authentication-real-name-manual-check\""));
            assertFalse(page.contains("2024年10月25日"));
        }
    }

    @Test void personalAndEnterpriseActionsRemainAvailableWhenConfigured() {
        String page = identityPage("register_not_certified", true, true);
        personalFields(page, true);
        assertTrue(page.contains("href=\"authentication-real-name-manual-check\""));
        assertTrue(page.contains("for=\"phoneLabel\""));
        assertFalse(page.contains("个人认证服务暂不可用"));
    }

    @Test void pendingReviewKeepsRecordsWithoutDuplicateSubmission() {
        for (Boolean configured : new Boolean[]{true, false}) {
            String page = identityPage("register_not_certified", false, configured);
            personalFields(page, false);
            assertTrue(page.contains("申请正在审核中"));
            assertTrue(page.contains("href=\"authentication-real-name-list\""));
            assertFalse(page.contains("去企业认证"));
        }
    }

    @Test void verifiedUserDoesNotReceiveAFormOrShortDocumentInFull() {
        String page = identityPage("certified", true, true);
        personalFields(page, false);
        assertTrue(page.contains("已认证") && page.contains("已隐藏"));
        assertFalse(page.contains("synthetic"));
        assertFalse(page.contains("个人认证服务暂不可用"));
    }

    @Test void emptySiteTextDoesNotReserveASideColumn() {
        for (String text : new String[]{null, "", "   \t "}) {
            String html = render(null, "register_not_certified", 0L, text, false);
            assertTrue(html.contains("id=\"dashboardOverview\" class=\"col-12\""));
            assertFalse(html.contains("id=\"dashboardNotices\""));
            assertFalse(html.contains("网站介绍"));
        }
    }

    @Test void announcementWithoutIntroductionKeepsJustTheNotice() {
        String html = render(null, "certified", 0L, " ", true);
        assertTrue(html.contains("id=\"dashboardOverview\" class=\"col-sm-8\""));
        assertTrue(html.contains("id=\"dashboardNotices\""));
        assertTrue(html.contains("QA013-change") && html.contains("QA013-notice"));
        assertFalse(html.contains("id=\"dashboardSiteIntro\""));
    }

    @Test void configuredIntroductionIsEscapedWithOrWithoutAnAnnouncement() {
        for (boolean announced : new boolean[]{false, true}) {
            String html = render(null, "certified", 2L, "<em>QA013-site</em>", announced);
            assertTrue(html.contains("id=\"dashboardOverview\" class=\"col-sm-8\""));
            assertTrue(html.contains("id=\"dashboardSiteIntro\""));
            assertTrue(html.contains("&lt;em&gt;QA013-site&lt;/em&gt;"));
            assertFalse(html.contains("<em>QA013-site</em>"));
            assertEquals(announced, html.contains("QA013-change"));
            assertTrue(html.contains("id=\"fluxChart\""));
        }
    }

    @Test void noDeviceRendersTheFirstPageThroughTheFooter() {
        String html = render(null, "register_not_certified");
        assertFalse(html.contains("loginDevice."));
        assertTrue(html.contains("暂无登录设备记录"));
    }

    @Test void noDomainsShowsAnActionWithoutRequestingUnavailableTraffic() {
        String html = render(null, "register_not_certified");
        assertTrue(html.contains("id=\"dashboardNoDomains\""));
        assertTrue(html.contains("href=\"/domain-list\""));
        assertFalse(html.contains("id=\"fluxChart\""));
        assertFalse(html.contains("queryMyResourceStatistics("));
    }

    @Test void existingDomainsKeepBothChartsAndDateSelection() {
        String html = render(null, "certified", 2L);
        assertFalse(html.contains("id=\"dashboardNoDomains\""));
        assertTrue(html.contains("id=\"fluxChart\""));
        assertTrue(html.contains("id=\"bwChart\""));
        assertTrue(html.contains("queryMyResourceStatistics("));
        assertTrue(html.contains("flux-daterangepicker-predefined"));
    }

    @Test void hiddenCardNeverOutputsDeviceDataEvenInComments() {
        LoginDevice device = LoginDevice.builder().userId(9013L).device("qa013-device-marker")
                .browser("qa013-browser-marker").loginIp("192.0.2.222").location("qa013-place-marker")
                .loginTime(new Date(1000L)).build();
        String html = render(device, "certified");
        assertFalse(html.contains("暂无登录设备记录"));
        assertFalse(html.contains("qa013-device-marker"));
        assertFalse(html.contains("qa013-browser-marker"));
        assertFalse(html.contains("qa013-place-marker"));
        assertFalse(html.contains("192.0.2.222"));
    }
}
