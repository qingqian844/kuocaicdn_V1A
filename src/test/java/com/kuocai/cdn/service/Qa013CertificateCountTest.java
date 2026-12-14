package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.vo.CertificateVo;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class Qa013CertificateCountTest {
    private final CdnDomainService domains = mock(CdnDomainService.class);
    private final HttpsCertificateService certificates = mock(HttpsCertificateService.class);

    private Map<String,Long> query(List<CdnDomain> rows) throws BusinessException {
        CdnDomainStatisticsService stats = new CdnDomainStatisticsService();
        ReflectionTestUtils.setField(stats, "cdnDomainService", domains);
        ReflectionTestUtils.setField(stats, "httpsCertificateService", certificates);
        ReflectionTestUtils.setField(stats, "sysUserService", mock(SysUserService.class));
        ReflectionTestUtils.setField(stats, "workOrderService", mock(WorkOrderService.class));
        when(domains.queryByUserId(9013L)).thenReturn(rows);
        return stats.queryCountStatistics(9013L);
    }

    @Test void aFreshUserNeverNeedsProviderCertificates() throws Exception {
        Map<String,Long> result = query(Collections.emptyList());
        assertEquals(Long.valueOf(0), result.get("domainCount"));
        assertEquals(Long.valueOf(0), result.get("certificateCount"));
        verifyNoInteractions(certificates);
    }

    @Test void domainsWithoutProviderIdsStillCountAsDomains() throws Exception {
        Map<String,Long> result = query(Collections.singletonList(new CdnDomain()));
        assertEquals(Long.valueOf(1), result.get("domainCount"));
        assertEquals(Long.valueOf(0), result.get("certificateCount"));
        verifyNoInteractions(certificates);
    }

    @Test void countOnlyOwnedMatchesAndSkipIncompleteRows() throws Exception {
        when(certificates.queryCertificateInfosByPage(any(CertificateVo.class))).thenReturn(JSON.parseObject(
                "{\"https\":[{},null,{\"domainId\":90},{\"domainId\":\"other\"},{\"domainId\":\"ours\"}]}"));
        Map<String,Long> result = query(Arrays.asList(CdnDomain.builder().domainId("ours").build(),
                CdnDomain.builder().domainId("90").build()));
        assertEquals(Long.valueOf(2), result.get("certificateCount"));
        verify(certificates).queryCertificateInfosByPage(any(CertificateVo.class));
    }

    @Test void unavailableOrIncompleteCertificateResponsesDoNotBlockDashboard() throws Exception {
        List<CdnDomain> rows = Collections.singletonList(CdnDomain.builder().domainId("ours").build());
        when(certificates.queryCertificateInfosByPage(any(CertificateVo.class)))
                .thenThrow(new BusinessException("test-only unavailable"))
                .thenReturn(null).thenReturn(new JSONObject()).thenReturn(JSON.parseObject("{\"https\":{}}"));
        for (int i=0; i<4; i++) {
            assertEquals(Long.valueOf(0), query(rows).get("certificateCount"));
        }
    }
}
