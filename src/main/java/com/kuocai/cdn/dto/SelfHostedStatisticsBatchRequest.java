package com.kuocai.cdn.dto;

import lombok.Data;

import java.util.List;

@Data
public class SelfHostedStatisticsBatchRequest {
    private String batchId;
    private Integer uriProtocol;
    private List<SelfHostedUriMetricDelta> uriMetrics;
    private SelfHostedUriCoverage uriCoverage;
    private List<SelfHostedDomainMetricDelta> metrics;
}
