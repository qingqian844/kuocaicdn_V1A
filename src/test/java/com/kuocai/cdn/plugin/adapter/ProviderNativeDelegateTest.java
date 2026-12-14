package com.kuocai.cdn.plugin.adapter;

import cn.hutool.extra.spring.SpringUtil;
import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.*;
import com.kuocai.cdn.service.*;
import com.kuocai.cdn.service.base.BaseService;
import com.kuocai.cdn.service.domain.operation.SelfHostedDomainServiceImpl;
import com.kuocai.cdn.service.factory.CdnPlatformFactory;
import com.kuocai.cdn.plugin.PluginProductPolicy;
import com.kuocai.cdn.api.tencent.dns.*;
import com.kuocai.cdn.api.tencent.dns.dto.CreateRecordDTO;
import com.kuocai.cdn.api.tencent.dns.properties.TencentDns;
import com.tencentcloudapi.common.exception.TencentCloudSDKException;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Field;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Original controller and native SelfHostedDomainServiceImpl; only node/DNS readiness is a trusted fixture. */
class ProviderNativeDelegateTest {
    ProviderFactoryIntegrationTest f;ProviderNativeDelegate delegate;SysUserService users;SelfHostedCdnService nodes;
    Map<Long,SelfHostedDomainConfig> configs=new HashMap<>();SysUser actor,user;
    boolean nativeLicenseAllowed=true;
    DnspodClient nativeDns;Object previousDnsFactory;String previousDnsZone;boolean dnsFailure;
    List<CreateRecordDTO> nativeDnsCreates=new ArrayList<>();int nativeDnsDeletes;
    final String reference="native-self-primary",nativeRoute="self_hosted_mainland";
    @BeforeEach void setup()throws Exception{
        f=new ProviderFactoryIntegrationTest();f.setup();
        previousDnsFactory=ReflectionTestUtils.getField(TencentApi.class,"clientFactory");previousDnsZone=TencentDns.LOCAL_DOMAIN_NAME;TencentDns.LOCAL_DOMAIN_NAME="native-dns.fixture.test";
        nativeDns=mock(DnspodClient.class);
        when(nativeDns.createRecord(any())).thenAnswer(i->{CreateRecordDTO dto=i.getArgument(0);nativeDnsCreates.add(dto);assertEquals(TencentDns.LOCAL_DOMAIN_NAME,dto.getDomain());assertEquals("native-group.example.net",dto.getValue());assertEquals("CNAME",dto.getRecordType());assertEquals("默认",dto.getRecordLine());assertEquals(600L,dto.getTTL());if(dnsFailure)throw new TencentCloudSDKException("fixture native DNS unavailable");return new CreateRecordResponse(501L,"native-dns-create-fixture");});
        when(nativeDns.deleteRecord(any())).thenAnswer(i->{com.kuocai.cdn.api.tencent.dns.dto.DeleteRecordDTO dto=i.getArgument(0);assertEquals(501L,dto.getRecordId());assertEquals(TencentDns.LOCAL_DOMAIN_NAME,dto.getDomain());nativeDnsDeletes++;return new DeleteRecordResponse("native-dns-delete-fixture");});
        ReflectionTestUtils.setField(TencentApi.class,"clientFactory",(java.util.function.Supplier<DnspodClient>)()->nativeDns);
        f.environment.withProperty("plugin-platform.native-delegates-enabled","true").withProperty("plugin-platform.site-host","site.example").withProperty("plugin-platform.native-delegates."+reference+".route",nativeRoute);
        actor=SysUser.builder().id(1L).roleId(1L).status("normal").build();user=SysUser.builder().id(9L).roleId(2L).status("normal").build();users=mock(SysUserService.class);when(users.queryById(1L)).thenAnswer(i->actor);when(users.queryById(9L)).thenAnswer(i->user);
        // Open has no commercial LicenseService. Channel/pro verify the original native license owner here.
        try{Class<?> license=Class.forName("com.kuocai.cdn.license.LicenseService");Object fixture=mock(license,i->{if("requireVendorAuthorized".equals(i.getMethod().getName())&&!nativeLicenseAllowed)throw new IllegalArgumentException("fixture native license revoked");return org.mockito.Answers.RETURNS_DEFAULTS.answer(i);});f.context.getBeanFactory().registerSingleton("nativeLicenseFixture",fixture);}catch(ClassNotFoundException ignored){}
        nodes=mock(SelfHostedCdnService.class);
        doAnswer(i->{CdnDomain d=i.getArgument(0);configs.put(d.getId(),SelfHostedDomainConfig.builder().cdnDomainId(d.getId()).nodeGroupId(5L).status("enabled").originType(i.getArgument(1)).originAddress(i.getArgument(2)).originProtocol(i.getArgument(3)).httpPort(i.getArgument(4)).httpsPort(i.getArgument(5)).originHost(i.getArgument(6)).build());return null;}).when(nodes).createDomainConfig(any(),anyString(),anyString(),anyString(),anyInt(),anyInt(),anyString());
        when(nodes.getDomainConfig(anyLong())).thenAnswer(i->configs.get(i.getArgument(0)));when(nodes.listGroups()).thenReturn(Collections.singletonList(SelfHostedNodeGroup.builder().id(5L).build()));when(nodes.groupCname(any())).thenReturn("native-group.example.net");when(nodes.waitForDomainConfigurationApplied(anyLong(),anyLong())).thenReturn(true);when(nodes.isDomainConfigurationApplied(anyLong())).thenReturn(true);doAnswer(i->{configs.remove(i.getArgument(0));return null;}).when(nodes).deleteDomainConfig(anyLong());
        SelfHostedDomainServiceImpl owner=new SelfHostedDomainServiceImpl(nodes,users);Field dao=BaseService.class.getDeclaredField("dao");dao.setAccessible(true);dao.set(owner,f.dao);f.context.registerBean(SelfHostedDomainServiceImpl.class,()->owner);f.context.registerBean(CdnDomainService.class,()->f.domains);
        delegate=new ProviderNativeDelegate(f.store,f.nativePolicy,f.environment,f.dao,users,new ProviderOperationJournal(f.store,f.transactionManager),f.transactionManager);f.context.registerBean(ProviderNativeDelegate.class,()->delegate);
    }
    @AfterEach void stop(){try{if(previousDnsFactory!=null)ReflectionTestUtils.setField(TencentApi.class,"clientFactory",previousDnsFactory);if(previousDnsZone!=null)TencentDns.LOCAL_DOMAIN_NAME=previousDnsZone;}finally{if(f!=null)f.stop();}}
    String register(String id,String kind){JSONObject r=f.registrationAsJson(kind);String route="plugin:"+id+":primary";r.put("routeId",route);r.put("pluginId",id);r.put("operations",Arrays.asList("domain.create","domain.config.get","domain.enable","domain.disable","domain.delete","config.saveRangeSwitch","cache.refresh","cache.task","usage.query"));f.registrations.add(r);return route;}
    JSONObject configureAndBind(String route)throws Exception{ProviderHostController host=new ProviderHostController(f.environment,mock(PluginProductPolicy.class),f.registry,f.store,users);JSONObject body=new JSONObject();body.put("actorId","1");body.put("routeId",route);body.put("credentialRef",reference);JSONObject account=host.configure(request(body));body.put("accountId",account.getString("accountId"));body.put("userId","9");body.put("setDefaultRoute",true);host.bind(request(body));assertEquals(route,user.getRoute());return account;}
    MockHttpServletRequest request(JSONObject body){MockHttpServletRequest r=new MockHttpServletRequest();r.setServerName("site.example");r.setRemoteAddr("127.0.0.1");r.setContentType("application/json");r.addHeader("Authorization","Bearer "+String.join("",Collections.nCopies(40,"a")));r.setContent(body.toJSONString().getBytes(StandardCharsets.UTF_8));return r;}
    @Test void originalControllerUsesRealNativeCreateDnsReadyAndDeleteWithoutRunningPackage()throws Exception{
        String alias=register("native.self","self-hosted");configureAndBind(alias);
        com.kuocai.cdn.controller.rest.CdnDomainController controller=f.controller(alias);
        assertEquals("SUCCESS",controller.create("self.example.com","web","mainland_china","domain","origin.example.com","http",80,443,"origin.example.com",100,"ticket").getCode());
        CdnDomain d=f.domains.queryByDomainName("self.example.com");assertEquals(nativeRoute,d.getRoute());assertEquals("online",d.getDomainStatus());assertEquals(1,nativeDnsCreates.size());assertTrue(nativeDnsCreates.get(0).getSubDomain().matches("self\\.example\\.com\\.[a-z0-9]{8}"));assertEquals(nativeDnsCreates.get(0).getSubDomain()+"."+TencentDns.LOCAL_DOMAIN_NAME,d.getCname());assertEquals(501L,d.getTencentDnsId());assertEquals(d.getCname(),f.dao.selectById(d.getId()).getCname());assertEquals("SUCCESS",controller.configReady(d.getId()).getCode());assertEquals(1,f.store.refs(alias).getLongValue("resources"));assertEquals(0,f.requests.size());
        assertTrue(CdnPlatformFactory.getCdnPlatform(nativeRoute) instanceof SelfHostedDomainServiceImpl);
        assertEquals("SUCCESS",controller.disable(d.getId()).getCode());assertEquals("disabled",configs.get(d.getId()).getStatus());assertEquals("SUCCESS",controller.enable(d.getId()).getCode());assertEquals("enabled",configs.get(d.getId()).getStatus());
        assertEquals("SUCCESS",controller.delete(d.getId()).getCode());assertFalse(configs.containsKey(d.getId()));assertEquals(0,f.store.refs(alias).getLongValue("resources"));assertNull(f.dao.selectById(d.getId()));assertEquals(1,nativeDnsDeletes);assertEquals(0,f.requests.size());
        dnsFailure=true;assertEquals("SUCCESS",controller.create("dns-failure.example.com","web","mainland_china","domain","origin.example.com","http",80,443,"origin.example.com",100,"ticket").getCode());CdnDomain failed=f.domains.queryByDomainName("dns-failure.example.com");assertEquals("configure_failed",failed.getDomainStatus());assertNull(failed.getTencentDnsId());assertNull(failed.getCname());assertNotEquals("SUCCESS",controller.configReady(failed.getId()).getCode());assertEquals(2,nativeDnsCreates.size());assertEquals(1,nativeDnsDeletes);assertEquals(0,f.requests.size());
    }
    @Test void kindTargetAdminAndCurrentAccountMappingAreRequired()throws Exception{
        String alias=register("native.guard","self-hosted");configureAndBind(alias);f.environment.withProperty("plugin-platform.native-delegates."+reference+".route","tencent");assertThrows(Exception.class,()->CdnPlatformFactory.getCdnPlatform(alias).create(9L,"denied.example.com","web","mainland_china","domain","origin.example.com"));assertEquals(0,f.dao.selectCount(null));assertEquals(0,f.requests.size());
        f.environment.withProperty("plugin-platform.native-delegates."+reference+".route",nativeRoute);String wrong=register("native.wrong","upstream");assertThrows(Exception.class,()->delegate.configure(1L,f.registry.resolve(wrong),reference));
        actor.setRoleId(2L);assertThrows(Exception.class,()->configureAndBind(alias));
    }
    @Test void originalNativeRouteCannotBypassDrainOrRevocationAndLicenseIsRechecked()throws Exception{
        String alias=register("native.drain","self-hosted");configureAndBind(alias);CdnDomain d=CdnPlatformFactory.getCdnPlatform(alias).create(9L,"drain.example.com","web","mainland_china","domain","origin.example.com");
        f.registrations.get(0).put("status","draining");assertThrows(Exception.class,()->CdnPlatformFactory.getCdnPlatform(nativeRoute).enable(d));CdnPlatformFactory.getCdnPlatform(nativeRoute).disable(d);assertEquals("disabled",configs.get(d.getId()).getStatus());
        f.environment.withProperty("plugin-platform.native-delegates-enabled","false");assertThrows(Exception.class,()->CdnPlatformFactory.getCdnPlatform(nativeRoute).enable(d));assertThrows(Exception.class,()->CdnPlatformFactory.getCdnPlatform(nativeRoute).saveRangeSwitch(d,new com.kuocai.cdn.vo.DomainOriginSettingVo()));f.environment.withProperty("plugin-platform.native-delegates-enabled","true");
        f.registrations.clear();assertThrows(Exception.class,()->CdnPlatformFactory.getCdnPlatform(nativeRoute).getDomainConfig(d.getDomainName()));assertEquals(0,f.requests.size());
    }
    @Test void aliasCannotBeConsolidatedIntoMultiCdnAndRewriteTheNativeOwner()throws Exception{
        String alias=register("native.multi","self-hosted");configureAndBind(alias);
        com.kuocai.cdn.service.domain.operation.MultiCdnDomainServiceImpl multi=new com.kuocai.cdn.service.domain.operation.MultiCdnDomainServiceImpl(f.domains,mock(CdnDomainRouteBindingService.class),nodes);
        com.kuocai.cdn.vo.ResolvedAreaRouteVo plan=com.kuocai.cdn.vo.ResolvedAreaRouteVo.builder().targets(Collections.singletonList(com.kuocai.cdn.vo.AreaRouteTargetVo.builder().route(alias).build())).build();
        assertThrows(Exception.class,()->multi.create(plan,9L,"multi.example.com","web","mainland_china","domain","origin.example.com","http",80,443,"origin.example.com",100));assertEquals(0,f.dao.selectCount(null));verify(nodes,never()).createDomainConfig(any(),any(),any(),any(),any(),any(),any());
    }
    @Test void nativeLicenseIsFreshAndAccountChangeAfterNativeSideEffectRemainsPending()throws Exception{
        String alias=register("native.fence","self-hosted");configureAndBind(alias);
        try{Class.forName("com.kuocai.cdn.license.LicenseService");nativeLicenseAllowed=false;assertThrows(Exception.class,()->CdnPlatformFactory.getCdnPlatform(alias).create(9L,"license.example.com","web","mainland_china","domain","origin.example.com"));assertEquals(0,f.dao.selectCount(null));}catch(ClassNotFoundException ignored){}nativeLicenseAllowed=true;
        JSONObject second=delegate.configure(1L,f.registry.resolve(alias),reference);
        doAnswer(i->{CdnDomain d=i.getArgument(0);configs.put(d.getId(),SelfHostedDomainConfig.builder().cdnDomainId(d.getId()).build());f.store.bind(9L,alias,second.getLong("accountId"));return null;}).when(nodes).createDomainConfig(any(),anyString(),anyString(),anyString(),anyInt(),anyInt(),anyString());
        assertThrows(Exception.class,()->CdnPlatformFactory.getCdnPlatform(alias).create(9L,"fence.example.com","web","mainland_china","domain","origin.example.com"));assertEquals(1,f.dao.selectCount(null));assertEquals(0,f.jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_provider_resource",Integer.class));assertEquals(1,f.store.refs(alias).getLongValue("unresolvedOperations"));assertThrows(Exception.class,()->CdnPlatformFactory.getCdnPlatform(alias).create(9L,"fence.example.com","web","mainland_china","domain","origin.example.com"));verify(nodes,times(1)).createDomainConfig(any(),anyString(),anyString(),anyString(),anyInt(),anyInt(),anyString());assertEquals(0,f.requests.size());
    }
}
