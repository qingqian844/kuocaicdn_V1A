package com.kuocai.cdn.controller.system;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kuocai.cdn.entity.SysRole;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.vo.WebsiteAgreementConfigVo;
import com.kuocai.cdn.vo.WebsiteBaseConfigVo;
import com.kuocai.cdn.vo.WebsitePermissionConfigVo;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring5.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Template-level regression only. No login, license, remote API or captcha request. */
class Qa013EntryPagesTest {
    private final SpringTemplateEngine engine = new SpringTemplateEngine();

    Qa013EntryPagesTest() {
        ClassLoaderTemplateResolver templates = new ClassLoaderTemplateResolver();
        templates.setPrefix("templates/");
        templates.setSuffix(".html");
        templates.setTemplateMode("HTML");
        templates.setCharacterEncoding("UTF-8");
        engine.setTemplateResolver(templates);
    }

    private String render(String page, boolean agent, boolean agreement) {
        MockServletContext servlet = new MockServletContext();
        MockHttpServletRequest request = new MockHttpServletRequest(servlet, "GET", "/" + page);
        WebContext ctx = new WebContext(request, new MockHttpServletResponse(), servlet, Locale.SIMPLIFIED_CHINESE);
        String image = "/common/default-avatar.png";
        ctx.setVariable("dashboardIcon", image);
        ctx.setVariable("dashboardLogo", image);
        ctx.setVariable("openAgent", agent);
        ctx.setVariable("channelEdition", false);
        ctx.setVariable("weChatLoginEnabled", false);
        Map<String,String> config = new HashMap<>();
        config.put("websiteName","QA013 Agent");
        config.put("icon",image);
        config.put("logoDashboard",image);
        ctx.setVariable("agentConfig", agent ? config : null);
        ctx.setVariable("websiteBaseConfig", WebsiteBaseConfigVo.builder().websiteName("QA013")
                .websiteLogoImg(image).websiteIconImg(image).build());
        ctx.setVariable("websitePermissionConfig", new WebsitePermissionConfigVo());
        if (agreement) {
            ctx.setVariable("websiteAgreementConfig",
                    WebsiteAgreementConfigVo.builder().agreementInfo("QA013 terms").build());
        }
        if (page.startsWith("admin/")) {
            SysUser actor = SysUser.builder().id(13001L).roleId(1L).userName("qa013operator")
                    .email("qa013operator@example.invalid").build();
            request.getSession().setAttribute("loginUser",actor);
            request.getSession().setAttribute("loginUserRoleCode","admin");
            ctx.setVariable("loginUser",actor);
            ctx.setVariable("loginUserRoleCode","admin");
            ctx.setVariable("roles",Arrays.asList(
                    SysRole.builder().id(1L).roleCode("admin").roleName("管理员").build(),
                    SysRole.builder().id(2L).roleCode("user").roleName("普通用户").build()));
            ctx.setVariable("countWaitingWorkOrder",0L);
            ctx.setVariable("countWaitingAuthentication",0L);
            for (String key : Arrays.asList("mainLevel1Menus","mainLevel2Menus","proxyLevel2Menus",
                    "unReadMessages","agentLevelList","purchasedFlows")) {
                ctx.setVariable(key,Collections.emptyList());
            }
            ctx.setVariable("selfHostedPortForwardEnabled",false);
            ctx.setVariable("scdnIntegrationEnabled",false);
        }
        String html = engine.process(page,ctx);
        assertTrue(html.trim().endsWith("</html>"),page);
        if (page.startsWith("user/")) {
            int index = html.indexOf("id=\"agent\"");
            assertTrue(index>0 && index<html.indexOf("</body>"),page);
            assertEquals(index,html.lastIndexOf("id=\"agent\""));
        }
        return html;
    }

    @Test void loginAndRegistrationHonorAgreementAcrossSiteAndAgentViews() {
        for (String page : Arrays.asList("user/login","user/register","user/register-email")) {
            for (boolean agent : new boolean[]{false,true}) {
                for (boolean agreement : new boolean[]{false,true}) {
                    String html = render(page,agent,agreement);
                    assertTrue(html.contains("id=\"userAccount\""),page);
                    assertEquals(agreement,html.contains("id=\"readme\""),page);
                    assertEquals(agreement,html.contains("QA013 terms"),page);
                }
            }
        }
    }

    @Test void passwordVisibilityHasBothTargetsAndStartsHidden() throws Exception {
        String html = render("user/login",false,false);
        assertTrue(html.contains("type=\"password\""));
        assertTrue(html.contains("aria-controls=\"userPassword\""));
        assertTrue(html.contains("aria-pressed=\"false\""));
        assertFalse(html.contains("console.log(code)"));
        Matcher toggle = Pattern.compile("data-hs-toggle-password-options='([^']*)'").matcher(html);
        assertTrue(toggle.find());
        Map<?,?> settings = new ObjectMapper().readValue(toggle.group(1),Map.class);
        for (String key : Arrays.asList("target","classChangeTarget")) {
            String selector = settings.get(key).toString();
            assertTrue(selector.startsWith("#"));
            String attribute = "id=\"" + selector.substring(1) + "\"";
            assertTrue(html.contains(attribute));
            assertEquals(html.indexOf(attribute),html.lastIndexOf(attribute));
        }
    }

    @Test void addUserPickersParseWithStrictJsonAndRequireAChoice() throws Exception {
        String html = render("admin/user/user-add",false,false);
        assertTrue(html.contains("id=\"roleSelect\""));
        assertTrue(html.contains("请选择用户角色"));
        assertTrue(html.contains("value=\"2\">普通用户</option>"));
        assertTrue(html.contains("id=\"autoBalance\""));
        assertTrue(html.contains("if (!role)"));
        Matcher picker = Pattern.compile("data-hs-tom-select-options='([^']*)'").matcher(html);
        ObjectMapper json = new ObjectMapper();
        int count=0;
        while (picker.find()) {
            assertTrue(json.readTree(picker.group(1)).has("placeholder"));
            count++;
        }
        assertEquals(html.contains("id=\"agentLevel\"") ? 3 : 2, count);
    }

    @Test void loginContactsNeverSilentlyClipAPastedAddress() throws Exception {
        String[][] fields = {
            {"admin/user/user-add","email"}, {"admin/user/user-update","email"},
            {"admin/user/user-info","userEmail"}, {"user/register-email","emailString"},
            {"user/forget","userAccount"}, {"user/login","userAccount"}, {"admin/login","userAccount"}
        };
        for (String[] field : fields) {
            String path = "/templates/" + field[0] + ".html";
            try (java.io.InputStream input = getClass().getResourceAsStream(path)) {
                assertNotNull(input, path);
                String html = new Scanner(input, "UTF-8").useDelimiter("\\A").next();
                Matcher tag = Pattern.compile("<input\\b[^>]*\\bid=\"" + field[1] + "\"[^>]*>").matcher(html);
                assertTrue(tag.find(), path);
                assertFalse(tag.group().contains("maxlength"), path);
                assertFalse(tag.find(), path);
            }
        }
    }

    @Test void accountEmailAcceptsPlusAliasesAndChecksTheColumnBoundary() {
        String local = String.join("", Collections.nCopies(46, "x"));
        String label = String.join("", Collections.nCopies(63, "s"));
        String address = local + "+site@" + label + "." + label + "." + label + ".example.net";
        assertEquals(255,address.length());
        assertTrue(com.kuocai.cdn.util.ValidatorUtils.isEmail(address));
        assertTrue(com.kuocai.cdn.util.ValidatorUtils.isEmail("qa+alpha@example.invalid"));
        assertFalse(com.kuocai.cdn.util.ValidatorUtils.isEmail("x"+address));
        assertFalse(com.kuocai.cdn.util.ValidatorUtils.isEmail("name @example.invalid"));
        assertFalse(com.kuocai.cdn.util.ValidatorUtils.isEmail(null));
    }

    @Test void accountScriptVersionsFollowTheShippedBytes() throws Exception {
        List<String> pages = Arrays.asList("admin/user/user-add","admin/user/user-update",
                "admin/user/user-info","user/login","user/register-email","user/forget","admin/login");
        for (String name : Arrays.asList("util/reg.js","custom_ceo.js","custom_cto.js")) {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            try (java.io.InputStream resource = getClass().getResourceAsStream("/static/common/" + name)) {
                assertNotNull(resource, name);
                byte[] buf = new byte[8192];
                for (int n; (n=resource.read(buf))!=-1;) digest.update(buf,0,n);
            }
            StringBuilder version = new StringBuilder();
            for (byte b: digest.digest()) version.append(String.format(Locale.ROOT,"%02x",b & 0xff));
            String ref = "th:src=\"@{common/"+name+"(v='"+version.substring(0,16)+"')}\"";
            for (String page : pages) {
                try (java.io.InputStream resource = getClass().getResourceAsStream("/templates/"+page+".html")) {
                    assertNotNull(resource, page);
                    String text = new Scanner(resource, "UTF-8").useDelimiter("\\A").next();
                    assertTrue(text.contains(ref),page+" "+name);
                    assertEquals(text.indexOf("common/"+name),text.lastIndexOf("common/"+name),page);
                }
            }
        }
    }

}
