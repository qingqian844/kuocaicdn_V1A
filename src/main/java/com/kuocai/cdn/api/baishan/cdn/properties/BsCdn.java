package com.kuocai.cdn.api.baishan.cdn.properties;

import com.kuocai.cdn.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class BsCdn {

    public static volatile String TOKEN = "";

    public static String API = "https://cdn.api.baishan.com";

    @Value("${baishan.cdn.token:}")
    public void configureToken(String token) {
        TOKEN = token;
    }

    public static void requireTokenConfigured() throws BusinessException {
        String token = TOKEN;
        if (token == null || token.trim().isEmpty()) {
            throw new BusinessException("Baishan CDN token is not configured");
        }
    }
}