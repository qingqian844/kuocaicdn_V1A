package com.kuocai.cdn.dto;
import lombok.Data;
@Data public class SelfHostedUriMetricDelta {
    private String domainName;private Long bucketStart;private String uri;private Long requestCount;private Long edgeBytes;
}
