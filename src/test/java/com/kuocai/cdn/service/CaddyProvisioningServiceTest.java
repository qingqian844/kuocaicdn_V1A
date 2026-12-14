package com.kuocai.cdn.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class CaddyProvisioningServiceTest {

    @Test
    void generatedConfigServesDomainAppAndMinioBucket() {
        CaddyProvisioningService service = new CaddyProvisioningService(
                "http://caddy:2019/", "app:8000", "http://minio:9000/", "uploads");

        String caddyfile = service.buildCaddyfile("cdn.example.com");

        assertTrue(caddyfile.contains("cdn.example.com {"));
        assertTrue(caddyfile.contains("handle /uploads/*"));
        assertTrue(caddyfile.contains("reverse_proxy http://minio:9000"));
        assertTrue(caddyfile.contains("reverse_proxy app:8000"));
        assertTrue(caddyfile.contains(":80 {"));
    }

    @Test void strictHealthShapeRejectsInvalidOrAmbiguousDocument() {
        CaddyProvisioningService app=new CaddyProvisioningService("http://127.0.0.1:1", "app:8000", "http://minio:9000", "uploads");
        assertTrue(app.healthResponseMatches(null,"{\n \"status\" : \"UP\" \r\n}"));
        for (String bad : new String[]{null, "", "<html></html>", "{}", "{\"status\":\"DOWN\"}",
                        "{\"status\":\"DOWN\",\"status\":\"UP\"}", "{\"status\":\"UP\"}junk",
                        "{\"status\":true}", "{\"status\":\"UP\",\"different\":1}"}) {
            org.junit.jupiter.api.Assertions.assertFalse(app.healthResponseMatches(null,bad));
        }
        org.junit.jupiter.api.Assertions.assertFalse(app.healthResponseMatches(null,
                String.join("",java.util.Collections.nCopies(4096," "))+"{\"status\":\"UP\"}"));
    }

    @Test void ordinaryHealthIsNotAReusableSetupCheck() {
        com.kuocai.cdn.controller.rest.HealthController controller=new com.kuocai.cdn.controller.rest.HealthController();
        for (String check : new String[]{null,"",java.util.UUID.randomUUID().toString()}) {
            org.springframework.http.ResponseEntity<?> reply=controller.health(check);
            org.junit.jupiter.api.Assertions.assertEquals(200,reply.getStatusCodeValue());
            org.junit.jupiter.api.Assertions.assertEquals(java.util.Collections.singletonMap("status","UP"),reply.getBody());
            org.junit.jupiter.api.Assertions.assertEquals("no-store",reply.getHeaders().getCacheControl());
            org.junit.jupiter.api.Assertions.assertNull(reply.getHeaders().getFirst(CaddyProvisioningService.ANSWER));
        }
    }
}
