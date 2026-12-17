package com.kuocai.cdn.relay;

import com.kuocai.cdn.controller.base.BaseController;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.servlet.ModelAndView;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Native page, like DashboardPageController. BaseController restores the site,
 * agent, user, message counts, navigation permissions and account context.
 * Its request-specific fields must never be shared with the API or scheduler.
 */
@Controller
@Scope("request")
public class AiRelayPageController extends BaseController {
    private final AiRelayController bridge;
    private static final SecureRandom RANDOM=new SecureRandom();

    public AiRelayPageController(AiRelayController bridge) {
        this.bridge=bridge;
    }

    @GetMapping({"/ai-relay","/ai-relay/"})
    public ModelAndView dashboard(HttpServletRequest req,HttpServletResponse res) throws IOException {
        if(res.isCommitted())return null; // e.g. the native phone-binding redirect
        res.setHeader("Cache-Control","no-store, private");
        res.setHeader("X-Content-Type-Options","nosniff");
        res.setHeader("X-Frame-Options","SAMEORIGIN");
        res.setHeader("Referrer-Policy","no-referrer");
        if(!bridge.allowPage(req,res,loginUserId,loginUserRoleCode))return null;
        if(req.getRequestURI().endsWith("/")) {
            // Relative links in the shared header/aside resolve at the site root.
            res.sendRedirect(req.getContextPath()+"/ai-relay");
            return null;
        }
        byte[] bytes=new byte[24];
        RANDOM.nextBytes(bytes);
        String nonce=Base64.getEncoder().encodeToString(bytes);
        res.setHeader("Content-Security-Policy",
            "default-src 'none'; script-src 'self' 'nonce-"+nonce+"'; script-src-attr 'unsafe-hashes'"+handlers(loginUserId)+
            "; style-src 'self' 'unsafe-inline'; font-src 'self' data:; img-src 'self' https: data:; "+
            "connect-src 'self'; frame-src 'self'; frame-ancestors 'self'; base-uri 'none'; form-action 'self'");
        res.setHeader("X-Kuocai-Settlement","simulation");
        return new ModelAndView("relay/console","kcRelayNonce",nonce).addObject("kcAiRelayEnabled",true);
    }

    // The pinned, shared CDN template contains a few native button handlers.
    // Allow their exact text only. Third party and arbitrary inline JS stay off.
    private static String handlers(Long id) {
        StringBuilder result=new StringBuilder();
        try {
            MessageDigest sha=MessageDigest.getInstance("SHA-256");
            for(String code:new String[]{
                "readAllMessage()","logout(event)","claimMonthlyFreePackage()","giftExchange()",
                "this.onerror=null;this.src='/common/default-avatar.png';",
                "showOperationLog(\""+id+"\")","hideOperationLog(\""+id+"\")"
            }) {
                result.append(" 'sha256-").append(Base64.getEncoder().encodeToString(
                    sha.digest(code.getBytes(StandardCharsets.UTF_8)))).append("'");
            }
        } catch(NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
        return result.toString();
    }
}
