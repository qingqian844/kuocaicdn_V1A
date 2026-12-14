package com.kuocai.cdn.service;

import cn.hutool.core.date.DateTime;
import cn.hutool.core.date.DateUtil;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ReflectionUtils;
import java.lang.reflect.Field;
import java.util.Collections;
import static com.kuocai.cdn.constant.StatisticsType.RESOURCE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Actual native aggregation, with only external provider/account lookup replaced. */
class NativeStatisticsFreshTest {
    private CdnDomainStatisticsService service;
    private final DateTime start=DateUtil.parse("2026-10-01 17:00:00");
    private final DateTime end=DateUtil.offsetHour(start,1);
    private CdnDomain domain;
    @BeforeEach void setup() throws Exception {
        service=spy(new CdnDomainStatisticsService());
        Field field=ReflectionUtils.findField(CdnDomainStatisticsService.class,"vendorAccountService");
        if(field!=null){Object accounts=mock(field.getType());when(field.getType().getMethod("supportedVendorCodes").invoke(accounts)).thenReturn(Collections.emptyList());ReflectionTestUtils.setField(service,"vendorAccountService",accounts);}
        domain=CdnDomain.builder().id(1L).userId(9L).route("self_hosted_mainland").domainName("late.example.com").domainStatus("offline").build();
    }
    private JSONObject sample(long bytes){return JSONObject.parseObject("{\"Resource\":{\"resource_summary\":{\"flux\":"+bytes+"},\"resource_detail\":{\"flux\":["+bytes+"]}}}");}
    private JSONObject fresh() throws Exception {return service.mergeAllPlatFormFresh(Collections.singletonList(domain),start,end,RESOURCE,9L);}
    private void source(JSONObject... values) throws Exception {doReturn(values[0],(Object[])java.util.Arrays.copyOfRange(values,1,values.length)).when(service).queryStatisticsNoVirtual("late.example.com","self_hosted_mainland",start,end,RESOURCE,9L);}
    @Test void readsLateValuesThroughOriginalAggregationWithoutDisplayCache() throws Exception {
        source(sample(100),sample(200));
        assertEquals(100L,fresh().getJSONObject(RESOURCE).getJSONObject("resource_summary").getLongValue("flux_byte"));
        assertEquals(200L,fresh().getJSONObject(RESOURCE).getJSONObject("resource_summary").getLongValue("flux_byte"));
        verify(service,times(2)).queryStatisticsNoVirtual("late.example.com","self_hosted_mainland",start,end,RESOURCE,9L);
    }
    @Test void missingSummaryCannotBecomeZero() throws Exception {source(JSONObject.parseObject("{\"Resource\":{\"resource_detail\":{\"flux\":[0]}}}"));assertThrows(BusinessException.class,this::fresh);}
    @Test void missingDetailCannotBecomeZeroDuringMerge() throws Exception {source(JSONObject.parseObject("{\"Resource\":{\"resource_summary\":{\"flux\":200}}}"));assertThrows(BusinessException.class,this::fresh);}
    @Test void failedNativeBatchIsNotSilentlySkipped() throws Exception {doThrow(new BusinessException("账号下无此域名")).when(service).queryStatisticsNoVirtual("late.example.com","self_hosted_mainland",start,end,RESOURCE,9L);assertThrows(BusinessException.class,this::fresh);}
    @Test void filteredMemberCannotProduceSyntheticEmptyCompleteResult() throws Exception {domain.setDomainStatus("deleted");assertThrows(BusinessException.class,this::fresh);verify(service,never()).queryStatisticsNoVirtual(anyString(),anyString(),any(),any(),anyString(),anyLong());}
    @Test void explicitZeroProjectionRemainsZeroWithoutClaimingFinality() throws Exception {source(sample(0));JSONObject result=fresh();assertEquals(0L,result.getJSONObject(RESOURCE).getJSONObject("resource_summary").getLongValue("flux_byte"));assertFalse(result.containsKey("finalThrough"));assertFalse(result.containsKey("settledThrough"));}
}
