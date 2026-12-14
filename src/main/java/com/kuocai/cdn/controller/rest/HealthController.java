package com.kuocai.cdn.controller.rest;

import com.kuocai.cdn.service.CaddyProvisioningService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;

@RestController
public class HealthController {
    @Value("${installation.id:}")
    private String installationId = "";

    @GetMapping("/health")
    public ResponseEntity<?> health(@RequestHeader(value = CaddyProvisioningService.CHALLENGE, required = false) String check) {
        ResponseEntity.BodyBuilder response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        if (!installationId.isEmpty()) response.header("X-Kuocai-Installation", installationId);
        String answer = CaddyProvisioningService.respondToHealthCheck(check);
        if (answer != null) response.header(CaddyProvisioningService.ANSWER, answer);
        return response.body(Collections.singletonMap("status", "UP"));
    }
}
