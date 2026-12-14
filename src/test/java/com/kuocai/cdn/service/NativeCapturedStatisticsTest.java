package com.kuocai.cdn.service;
import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.service.usage.*;
import com.kuocai.cdn.service.usage.NativeUsageCaptureRequest.*;
import com.kuocai.cdn.service.usage.CapturedUsageMember.*;
import org.junit.jupiter.api.*;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Central original projection only; the real JDBC read/warehouse/consumption tests live with their owners. */
class NativeCapturedStatisticsTest {
    GenericApplicationContext context; CdnDomainStatisticsService statistics; NativeUsageCaptureService warehouse;
    NativeUsageCaptureSource source; Target target; RawDtos raw; NativeUsageCaptureRequest request;
    @BeforeEach void setup() throws Exception {
        statistics=new CdnDomainStatisticsService();warehouse=mock(NativeUsageCaptureService.class);source=mock(NativeUsageCaptureSource.class);
        context=new GenericApplicationContext();context.getBeanFactory().registerSingleton("source",source);context.refresh();ReflectionTestUtils.setField(statistics,"nativeUsageCaptures",warehouse);ReflectionTestUtils.setField(statistics,"nativeUsageSources",context.getDefaultListableBeanFactory().getBeanProvider(NativeUsageCaptureSource.class));
        CdnDomain d=CdnDomain.builder().id(11L).userId(9L).domainName("capture.example.test").route("self_hosted").build();
        NativeResourceIdentity identity=new NativeResourceIdentity("generation-1",NativeResourceIdentity.SourceKind.SELF_HOSTED,9L,"self_hosted",11L,21L,null,null,"birth-1",0,"active");
        target=new Target("one",11L,null,"self_hosted",null,d.getDomainName(),identity,"binding",d);
        raw=new RawDtos(JSON.parseObject("{resource_summary:{flux:1000000000,bs_flux:2000000000,bw:2400,bs_bw:800},resource_detail:{flux:[1000000000],bs_flux:[2000000000],bw:[2400],bs_bw:[800]}}"),JSON.parseObject("{visits_summary:{req_num:7,hit_flux:500000000,hit_num:3},visits_detail:{req_num:[7],hit_flux:[500000000],hit_num:[3]}}"));
        request=request(Collections.singletonList(target),Arrays.asList(new Selection("resource:self_hosted",Projection.RESOURCE,Collections.singletonList("one")),new Selection("https:self_hosted",Projection.VISITS,Collections.singletonList("one"))));
        when(source.supports(any())).thenReturn(true);when(source.capture(any(),any())).thenAnswer(call->{NativeUsageCaptureRequest r=call.getArgument(0);Target t=call.getArgument(1);return new CapturedUsageMember("member-"+t.memberKey,r.requestId,t,raw,new FactReadRef("read-"+t.memberKey,"digest"),new JSONObject());});
        when(warehouse.sealBatch(any(),anyList(),anyMap(),anyString())).thenAnswer(call->{NativeUsageCaptureRequest r=call.getArgument(0);Map<String,JSONObject> p=call.getArgument(2);JSONObject projections=new JSONObject();projections.putAll(p);assertTrue(call.getArgument(3,String.class).matches("[a-f0-9]{64}"));return new CapturedBillingStatistics("batch",r,"capture","projection",Collections.singletonList("member-one"),projections);});
    }
    NativeUsageCaptureRequest request(List<Target> targets,List<Selection> selections){return new NativeUsageCaptureRequest(UUID.randomUUID().toString(),9L,3600000,7200000,"snapshot",targets,selections);}
    @AfterEach void close(){context.close();}
    void assertOnlyReplayLookups(){verify(warehouse,atLeastOnce()).findSealedForRequest(any());verifyNoMoreInteractions(warehouse);}
    @Test void sealedCurrentOwnerInputIsReusedWithoutFreshSourceReadOrSecondProjection() throws Exception {
        CapturedBillingStatistics sealed=new CapturedBillingStatistics("prior-batch",request,"prior-capture","prior-projection",Collections.singletonList("prior-member"),JSON.parseObject("{resource:{Resource:{resource_summary:{access_flux_byte:123}}}}"));
        when(warehouse.findSealedForRequest(request)).thenReturn(sealed);
        assertSame(sealed,statistics.captureForBilling(request));
        verifyNoInteractions(source);verify(warehouse).findSealedForRequest(request);verifyNoMoreInteractions(warehouse);
    }
    @Test void sealedInputWithChangedCurrentAuthorizationCannotFallBackToFreshCapture() {
        when(warehouse.findSealedForRequest(request)).thenThrow(new IllegalStateException("NATIVE_CAPTURE_CURRENT_AUTHORIZATION_FAILED"));
        IllegalStateException failure=assertThrows(IllegalStateException.class,()->statistics.captureForBilling(request));
        assertEquals("NATIVE_CAPTURE_CURRENT_AUTHORIZATION_FAILED",failure.getMessage());
        verifyNoInteractions(source);assertOnlyReplayLookups();
    }
    @Test void onePhysicalCaptureProjectsResourceAndHttpsRequestsTogetherWithOriginalSiUnits() throws Exception {
        CapturedBillingStatistics batch=statistics.captureForBilling(request);JSONObject resource=batch.projection("resource:self_hosted").getJSONObject("Resource"),visits=batch.projection("https:self_hosted").getJSONObject("Visits");
        JSONObject summary=resource.getJSONObject("resource_summary");assertEquals(1000000000L,summary.getLongValue("access_flux_byte"));assertEquals(2000000000L,summary.getLongValue("bs_flux_byte"));assertEquals(3000000000L,summary.getLongValue("total_flux_byte"));assertEquals(1000000000L,summary.getLongValue("flux_byte"));assertEquals("1.00GB",summary.getString("flux"));assertEquals("GB",resource.getJSONObject("resource_detail").getJSONObject("flux").getString("unit"));assertEquals(7,visits.getJSONObject("visits_summary").getIntValue("req_num"));
        verify(source,times(1)).capture(request,target);verify(source,times(2)).requireCurrent(target);verify(warehouse).sealBatch(eq(request),anyList(),anyMap(),anyString());assertEquals(1000000000L,raw.resource().getJSONObject("resource_summary").getLongValue("flux"));
        summary.put("access_flux_byte",0);assertEquals(1000000000L,batch.projection("resource:self_hosted").getJSONObject("Resource").getJSONObject("resource_summary").getLongValue("access_flux_byte"));
    }
    @Test void aliasCannotCauseSecondCaptureOfSameCanonicalGeneration() {
        Target alias=new Target("alias",12L,51L,"plugin:alias:cdn",55L,target.domainName,target.identity,"binding-2",target.domain());
        assertThrows(BusinessException.class,()->statistics.captureForBilling(request(Arrays.asList(target,alias),request.selections)));verifyNoInteractions(source);assertOnlyReplayLookups();
    }
    @Test void missingOrAmbiguousOwnerIsNotAnEmptyUsageSuccess() throws Exception {
        when(source.supports(any())).thenReturn(false);assertThrows(BusinessException.class,()->statistics.captureForBilling(request));assertOnlyReplayLookups();
        when(source.supports(any())).thenReturn(true);NativeUsageCaptureSource duplicate=mock(NativeUsageCaptureSource.class);when(duplicate.supports(any())).thenReturn(true);context.getBeanFactory().registerSingleton("duplicate",duplicate);assertThrows(BusinessException.class,()->statistics.captureForBilling(request));verify(source,never()).capture(any(),any());
    }
    @Test void staleScopeAfterReadCannotSealBatch() throws Exception {
        doNothing().doThrow(new BusinessException("changed source")).when(source).requireCurrent(target);assertThrows(BusinessException.class,()->statistics.captureForBilling(request));verify(source).capture(request,target);assertOnlyReplayLookups();
    }
    @Test void emptyDuplicateAndUnknownSelectionMembersCannotSealPartialBatch() {
        for(List<String> keys:Arrays.asList(Collections.<String>emptyList(),Arrays.asList("one","one"),Collections.singletonList("missing")))assertThrows(BusinessException.class,()->statistics.captureForBilling(request(Collections.singletonList(target),Collections.singletonList(new Selection("invalid",Projection.RESOURCE,keys)))));
        assertOnlyReplayLookups();
    }
    @Test void overflowOrMismatchedCapturedRequestCannotBecomeBillableProjection() throws Exception {
        raw=new RawDtos(JSON.parseObject("{resource_summary:{flux:9223372036854775807,bs_flux:1,bw:0,bs_bw:0},resource_detail:{flux:[9223372036854775807],bs_flux:[1],bw:[0],bs_bw:[0]}}"),raw.visits());assertThrows(BusinessException.class,()->statistics.captureForBilling(request));assertOnlyReplayLookups();
        doReturn(new CapturedUsageMember("bad","different-request",target,raw,new FactReadRef("read","digest"),new JSONObject())).when(source).capture(any(),any());assertThrows(BusinessException.class,()->statistics.captureForBilling(request));assertOnlyReplayLookups();
    }
    @Test void mixedLegacyMemberUsesOriginalRawOnlyForSelectedProjectionAndMergesBeforeOneVirtualization() throws Exception {
        CdnDomainStatisticsService actual=spy(statistics);
        CdnDomain old=CdnDomain.builder().id(12L).userId(9L).domainName("legacy.example.test").route("self_hosted").build();
        NativeResourceIdentity unproven=new NativeResourceIdentity(null,NativeResourceIdentity.SourceKind.SELF_HOSTED,9L,"self_hosted",12L,null,null,null,null,-1,"LEGACY_UNPROVEN");
        Target legacy=new Target("legacy",12L,null,"self_hosted",null,old.getDomainName(),unproven,"legacy-binding",old);
        doNothing().when(actual).requireLegacyCurrent(legacy); // Scope here is central projection, not a native license claim.
        java.lang.reflect.Field account=org.springframework.util.ReflectionUtils.findField(CdnDomainStatisticsService.class,"vendorAccountService");
        if(account!=null)ReflectionTestUtils.setField(actual,"vendorAccountService",mock(account.getType()));
        JSONObject oldRaw=JSON.parseObject("{Resource:{resource_summary:{flux:100,bs_flux:5,bw:0,bs_bw:0},resource_detail:{flux:[100],bs_flux:[5],bw:[0],bs_bw:[0]}}}");
        doReturn(oldRaw).when(actual).queryStatisticsNoVirtual(eq(old.getDomainName()),eq("self_hosted"),any(),any(),eq("Resource"),eq(9L));
        when(warehouse.recordLegacyRead(any(),eq(legacy),any(),eq("original-native-statistics-legacy-v1"),anyString())).thenAnswer(call->new LegacyUsageMember("legacy-member",call.getArgument(0,NativeUsageCaptureRequest.class).requestId,legacy,call.getArgument(2),new FactReadRef("legacy-read","digest"),JSON.parseObject("{sourceState:'LEGACY_UNPROVEN'}")));
        when(warehouse.publishLegacyMember(any())).thenAnswer(call->new CapturedUsageMember(call.getArgument(0,LegacyUsageMember.class)));
        NativeUsageCaptureRequest mixed=request(Arrays.asList(target,legacy),Arrays.asList(new Selection("resource:mixed",Projection.RESOURCE,Arrays.asList("one","legacy")),new Selection("https:exact",Projection.VISITS,Collections.singletonList("one"))));
        CapturedBillingStatistics out=actual.captureForBilling(mixed);assertEquals(1000000100L,out.projection("resource:mixed").getJSONObject("Resource").getJSONObject("resource_summary").getLongValue("access_flux_byte"));assertEquals(7,out.projection("https:exact").getJSONObject("Visits").getJSONObject("visits_summary").getIntValue("req_num"));
        verify(actual,times(1)).queryStatisticsNoVirtual(eq(old.getDomainName()),eq("self_hosted"),any(),any(),eq("Resource"),eq(9L));verify(actual,never()).queryStatisticsNoVirtual(eq(old.getDomainName()),anyString(),any(),any(),eq("Visits"),anyLong());verify(source,times(1)).capture(mixed,target);verify(warehouse).recordLegacyRead(eq(mixed),eq(legacy),argThat(dto->dto.resource().getJSONObject("resource_summary").getLongValue("flux")==100&&dto.visits()==null),anyString(),anyString());
        assertEquals(100,oldRaw.getJSONObject("Resource").getJSONObject("resource_summary").getIntValue("flux"));
    }
    @Test void legacyCurrentAuthorizationFailureNeverReadsOriginalStatisticsOrSealsABatch() throws Exception {
        CdnDomain old=target.domain();NativeResourceIdentity i=new NativeResourceIdentity(null,NativeResourceIdentity.SourceKind.SELF_HOSTED,9L,"self_hosted",11L,null,null,null,null,-1,"LEGACY_UNPROVEN");Target legacy=new Target("legacy",11L,null,"self_hosted",null,old.getDomainName(),i,"binding",old);CdnDomainStatisticsService actual=spy(statistics);doThrow(new BusinessException("current license or account changed")).when(actual).requireLegacyCurrent(legacy);assertThrows(BusinessException.class,()->actual.captureForBilling(request(Collections.singletonList(legacy),Collections.singletonList(new Selection("resource:legacy",Projection.RESOURCE,Collections.singletonList("legacy"))))));verify(actual,never()).queryStatisticsNoVirtual(anyString(),anyString(),any(),any(),anyString(),anyLong());verifyNoInteractions(source);assertOnlyReplayLookups();
    }
}
