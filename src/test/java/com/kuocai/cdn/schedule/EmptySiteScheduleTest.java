package com.kuocai.cdn.schedule;

import cn.hutool.core.date.DateTime;
import cn.hutool.core.date.DateUtil;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.config.SystemConfig;
import com.kuocai.cdn.controller.rest.SysConfigController;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.enumeration.domainmerage.route.CdnOperationRoute;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.service.CdnDomainService;
import com.kuocai.cdn.service.CdnDomainStatisticsService;
import com.kuocai.cdn.service.SysUserService;
import com.kuocai.cdn.util.MergeRouteUtil;
import com.kuocai.cdn.vo.MergeCdnApiConfigVo;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import static com.kuocai.cdn.constant.StatisticsType.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EmptySiteScheduleTest {
    private final DateTime from = DateUtil.parse("2026-12-13 00:00:00");
    private final DateTime until = DateUtil.offsetDay(from, 1);

    @Test void missingScheduleDoesNotReadDomainOrContactDns() {
        MergeCdnApiConfigVo before = SystemConfig.mergeCdnApiConfig;
        try {
            MergeRouteTask task = new MergeRouteTask();
            CdnDomainService domains = mock(CdnDomainService.class);
            ReflectionTestUtils.setField(task, "cdnDomainService", domains);
            for (MergeCdnApiConfigVo bad : Arrays.asList(null, new MergeCdnApiConfigVo(),
                    new MergeCdnApiConfigVo("1;2", null), new MergeCdnApiConfigVo("0", "00"))) {
                SystemConfig.mergeCdnApiConfig = bad;
                task.doChange();
                assertNull(MergeRouteUtil.getCurrentRoute());
            }
            verifyNoInteractions(domains);
        } finally {
            SystemConfig.mergeCdnApiConfig = before;
        }
    }

    @Test void unconfiguredAndConflictingFormFieldsAreRejectedBeforeSaving() {
        SysConfigController controller = new SysConfigController();
        assertEquals("FAIL", controller.saveMergeCdnApiConfig(null).getCode());
        for (String bad : Arrays.asList(null, "", "00;", "0;;2", "24", "-1", "01", "1;3", " 2")) {
            MergeCdnApiConfigVo form = new MergeCdnApiConfigVo(bad, "1");
            assertEquals("FAIL", controller.saveMergeCdnApiConfig(form).getCode());
            assertNull(MergeRouteUtil.routeAt(form, 1));
        }
    }

    @Test void validScheduleUsesTheConfiguredHourAndNeverSwitchesInGaps() {
        MergeCdnApiConfigVo config = new MergeCdnApiConfigVo("00;09;12", "1;10;23");
        assertNull(MergeRouteUtil.validationError(config));
        for (int hour : new int[]{0,9,12}) assertEquals(CdnOperationRoute.HUAWEI, MergeRouteUtil.routeAt(config, hour));
        for (int hour : new int[]{1,10,23}) assertEquals(CdnOperationRoute.VOLCENGINE, MergeRouteUtil.routeAt(config, hour));
        for (int hour : new int[]{-1,2,11,22,24}) assertNull(MergeRouteUtil.routeAt(config, hour));
    }

    @Test void halfHourlyRefreshSkipsACompletelyEmptySite() {
        CdnDomainStatisticsService statistics = new CdnDomainStatisticsService();
        CdnDomainService domains = mock(CdnDomainService.class);
        SysUserService users = mock(SysUserService.class);
        when(domains.queryAll()).thenReturn(Collections.emptyList());
        ReflectionTestUtils.setField(statistics, "cdnDomainService", domains);
        ReflectionTestUtils.setField(statistics, "sysUserService", users);
        statistics.refreshStatisticsCache();
        verify(domains).queryAll();
        verifyNoInteractions(users);
    }

    @Test void adminWarmupReturnsBeforeThrottleWhenNoDomainsExist() throws Exception {
        CdnDomainStatisticsService statistics = mock(CdnDomainStatisticsService.class);
        CdnDomainService domains = mock(CdnDomainService.class);
        when(domains.countByWrapper(any())).thenReturn(0L);
        SysUserService users = mock(SysUserService.class);
        Executor executor = mock(Executor.class);
        DomainTask task = new DomainTask(null, null, statistics, users, executor);
        ReflectionTestUtils.setField(task, "cdnDomainService", domains);
        task.statisticalAdminData();
        verify(domains).countByWrapper(any());
        verifyNoInteractions(statistics, users, executor);
    }

    @Test void disappearingLastDomainIsSafeEvenAfterScheduling() throws Exception {
        CdnDomainStatisticsService statistics = mock(CdnDomainStatisticsService.class);
        CdnDomainService domains = mock(CdnDomainService.class);
        when(domains.queryAll()).thenReturn(Collections.emptyList());
        DomainTask task = new DomainTask(null, null, statistics, null, Runnable::run);
        ReflectionTestUtils.setField(task, "cdnDomainService", domains);
        task.warmAdminStatistics(3L, from, until);
        verify(domains).queryAll();
        verifyNoInteractions(statistics);
    }

    @Test void providerDenialCannotDeleteOrLookUpDomainsByErrorText() throws Exception {
        CdnDomainStatisticsService statistics = mock(CdnDomainStatisticsService.class);
        CdnDomainService domains = mock(CdnDomainService.class);
        List<CdnDomain> active = Collections.singletonList(CdnDomain.builder().id(7L).domainName("owned.invalid").build());
        when(domains.queryAll()).thenReturn(active);
        when(statistics.mergeAllPlatForm(active, from, until, RESOURCE, 3L))
                .thenThrow(new BusinessException("您没有权限操作域名: unrelated.invalid"));
        DomainTask task = new DomainTask(null, null, statistics, null, Runnable::run);
        ReflectionTestUtils.setField(task, "cdnDomainService", domains);
        task.warmAdminStatistics(3L, from, until);
        verify(statistics).mergeAllPlatForm(active, from, until, RESOURCE, 3L);
        verify(domains).queryAll();
        verifyNoMoreInteractions(domains);
    }

    @Test void emptySiteHasFourAlignedHttpSeriesAndRequestSummary() throws Exception {
        JSONObject result = new CdnDomainStatisticsService().mergeAllPlatForm(Collections.emptyList(), from, until, ALL, 3L);
        assertEquals(24, result.getJSONArray("labels").size());
        assertEquals(0L, result.getJSONObject(VISITS).getJSONObject("visits_summary").getLong("req_num").longValue());
        assertEquals(24, result.getJSONObject(VISITS).getJSONObject("visits_detail").getJSONArray("req_num").size());
        assertEquals(24, result.getJSONObject(RESOURCE).getJSONObject("resource_detail").getJSONObject("flux").getJSONArray("data").size());
        JSONObject status = result.getJSONObject(HTTP_CODE_STATUS);
        for (String prefix : Arrays.asList("", "bs_")) {
            assertEquals(4, status.getJSONArray(prefix+"status_summary").size());
            assertEquals(4, status.getJSONArray(prefix+"status_detail").size());
            for (int i=0;i<4;i++) {
                assertEquals(24, status.getJSONArray(prefix+"status_detail").getJSONArray(i).size());
                assertEquals(0, status.getJSONArray(prefix+"status_detail").getJSONArray(i).getIntValue(23));
            }
        }
        assertFalse(result.containsKey("finalThrough"));
    }

    @Test void singleChartRequestsKeepTheirOwnTypeAndDayBuckets() throws Exception {
        CdnDomainStatisticsService service = new CdnDomainStatisticsService();
        for (String key : new String[]{RESOURCE, VISITS, HTTP_CODE_STATUS}) {
            JSONObject result = service.mergeAllPlatForm(Collections.emptyList(), from, DateUtil.offsetDay(from, 7), key, 3L);
            assertEquals(7, result.getJSONArray("labels").size());
            assertNotNull(result.getJSONObject(key));
            assertEquals(2, result.size());
        }
    }

    @Test void nullSelectionAndEmptyFreshBillingWindowAreNeverZeroReceipts() {
        CdnDomainStatisticsService service = new CdnDomainStatisticsService();
        assertThrows(BusinessException.class, () -> service.mergeAllPlatForm(null, from, until, ALL, 3L));
        assertThrows(BusinessException.class, () -> service.mergeAllPlatFormFresh(Collections.emptyList(), from, until, RESOURCE, 3L));
        assertThrows(BusinessException.class, () -> service.mergeAllPlatFormFresh(Collections.emptyList(), from, until, VISITS, 3L));
    }
}
