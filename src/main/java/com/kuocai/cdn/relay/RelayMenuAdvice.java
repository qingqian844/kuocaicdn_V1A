package com.kuocai.cdn.relay;

import com.kuocai.cdn.controller.base.BaseController;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;
import javax.servlet.http.HttpServletRequest;

/** Supply the shared Thymeleaf menu with this request's live module status. */
@ControllerAdvice(assignableTypes=BaseController.class)
public class RelayMenuAdvice {
    private final RelayRuntime runtime;
    public RelayMenuAdvice(RelayRuntime runtime){this.runtime=runtime;}
    @ModelAttribute("kcAiRelayEnabled")
    public boolean active(HttpServletRequest request){return runtime.visible(request.getServerName());}
}
