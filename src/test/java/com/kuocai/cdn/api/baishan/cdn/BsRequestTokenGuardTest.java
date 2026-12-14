package com.kuocai.cdn.api.baishan.cdn;

import com.kuocai.cdn.api.baishan.cdn.properties.BsCdn;
import com.kuocai.cdn.exception.BusinessException;
import okhttp3.Request;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BsRequestTokenGuardTest {
    private static final String URL = "https://example.invalid/baishan-test";
    private final AtomicInteger transportCalls = new AtomicInteger();

    @AfterEach
    void resetStatics() {
        BsRequest.resetRequestExecutorForTests();
        BsCdn.TOKEN = "";
    }

    @Test
    void missingOrBlankTokenKeepsBeanAvailableAndRejectsAllRequestMethodsBeforeTransport() {
        for (String token : new String[]{"", "   "}) {
            try (AnnotationConfigApplicationContext context = contextWithToken(token)) {
                assertNotNull(context.getBean(BsCdn.class));
                BsRequest.setRequestExecutorForTests(request -> {
                    transportCalls.incrementAndGet();
                    throw new IOException("fake transport");
                });

                assertThrows(BusinessException.class, () -> BsRequest.sendGetRequest(URL));
                assertThrows(BusinessException.class,
                        () -> BsRequest.sendGetRequest(URL, Collections.emptyMap()));
                assertThrows(BusinessException.class, () -> BsRequest.sendDeleteRequest(URL));
                assertThrows(BusinessException.class, () -> BsRequest.sendDeleteRequest(URL, Collections.emptyMap()));
                assertThrows(BusinessException.class, () -> BsRequest.sendPostRequest(URL, Collections.emptyMap()));
            }
        }
        assertEquals(0, transportCalls.get());
    }

    @Test
    void configuredTokenReachesFakeTransportWithoutOpeningANetworkConnection() {
        try (AnnotationConfigApplicationContext context = contextWithToken("INVALID_TEST_ONLY_BAISHAN_CDN_TOKEN")) {
            assertNotNull(context.getBean(BsCdn.class));
            AtomicReference<Request> capturedRequest = new AtomicReference<>();
            BsRequest.setRequestExecutorForTests(request -> {
                transportCalls.incrementAndGet();
                capturedRequest.set(request);
                throw new IOException("fake transport");
            });

            assertThrows(BusinessException.class, () -> BsRequest.sendGetRequest(URL));
            assertEquals(1, transportCalls.get());
            assertEquals(URL, capturedRequest.get().url().toString());
        }
    }

    private AnnotationConfigApplicationContext contextWithToken(String token) {
        Map<String, Object> properties = new HashMap<>();
        properties.put("baishan.cdn.token", token);
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
        context.register(BsCdn.class);
        context.refresh();
        return context;
    }
}