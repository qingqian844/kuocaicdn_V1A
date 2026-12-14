package com.kuocai.cdn.plugin.adapter;
import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.api.huawei.cdn.dto.*;
import com.kuocai.cdn.service.factory.CdnPlatformFactory;
import com.kuocai.cdn.util.ConfigureRsaUtils;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.security.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Original self-hosted factory/owner; mock node persistence is the trusted boundary, never an OCI/vendor acceptance. */
class ProviderNativeHttpsOperationsTest {
    ProviderNativeDelegateTest nativeFixture;Object oldPrivate,oldPublic;
    @BeforeEach void setup()throws Exception{oldPrivate=ReflectionTestUtils.getField(ConfigureRsaUtils.class,"configuredPrivateKey");oldPublic=ReflectionTestUtils.getField(ConfigureRsaUtils.class,"configuredPublicKey");KeyPairGenerator generator=KeyPairGenerator.getInstance("RSA");generator.initialize(2048);KeyPair wrapping=generator.generateKeyPair();ConfigureRsaUtils.configure(Base64.getEncoder().encodeToString(wrapping.getPrivate().getEncoded()),Base64.getEncoder().encodeToString(wrapping.getPublic().getEncoded()));nativeFixture=new ProviderNativeDelegateTest();nativeFixture.setup();}
    @AfterEach void stop(){if(nativeFixture!=null)nativeFixture.stop();ReflectionTestUtils.setField(ConfigureRsaUtils.class,"configuredPrivateKey",oldPrivate);ReflectionTestUtils.setField(ConfigureRsaUtils.class,"configuredPublicKey",oldPublic);}
    @Test void originalNativeOwnerReceivesMaterialOnlyAtHostAndRevokedFlagStopsFurtherWrites()throws Exception{
        ProviderFactoryIntegrationTest f=nativeFixture.f;String alias=nativeFixture.register("native.https","self-hosted");JSONObject registration=f.registrations.get(0);List<String> operations=new ArrayList<>(registration.getJSONArray("operations").toJavaList(String.class));operations.addAll(Arrays.asList("config.httpsConfiguration","config.httpsConfigurationOther","config.forcedToJump"));registration.put("operations",operations);nativeFixture.configureAndBind(alias);
        CdnDomain domain=CdnPlatformFactory.getCdnPlatform(alias).create(9L,"https.example.com","web","mainland_china","domain","origin.example.com");ProviderCertificateOwner certificates=new ProviderCertificateOwner(f.store,f.dao,nativeFixture.users,f.nativePolicy,f.environment,f.transactionManager);certificates.createSchema();f.context.registerBean(ProviderCertificateOwner.class,()->certificates);JSONObject material=ProviderHttpsOperationsTest.certificate(domain.getDomainName(),false);AtomicInteger writes=new AtomicInteger();
        doAnswer(i->{assertTrue(Boolean.TRUE.equals(i.getArgument(1)));assertTrue(ProviderUsageStore.hash(material.getString("certificate")).equals(ProviderUsageStore.hash(i.getArgument(2))));assertTrue(ProviderUsageStore.hash(material.getString("privateKey")).equals(ProviderUsageStore.hash(i.getArgument(3))));writes.incrementAndGet();return null;}).when(nativeFixture.nodes).saveCertificate(any(),anyBoolean(),anyString(),anyString(),any());
        ProviderHttpsRequest form=new ProviderHttpsRequest();form.setDoMainId(domain.getId());form.setHttps(HttpPutBodyDTO.builder().https_status("on").certificate_name(material.getString("name")).certificate_value(material.getString("certificate")).private_key(material.getString("privateKey")).certificate_source(0).http2_status("on").build());certificates.prepare(9L,domain,form);assertEquals(alias,certificates.managedRoute(domain));assertNull(form.getHttps().getPrivate_key());CdnPlatformFactory.getCdnPlatform(nativeFixture.nativeRoute).httpsConfiguration(domain,form);assertEquals(1,writes.get());
        com.kuocai.cdn.vo.DomainHttpsSettingVo settings=new com.kuocai.cdn.vo.DomainHttpsSettingVo();settings.setHttps(HttpPutBodyDTO.builder().http2_status("off").tls_version("TLSv1.2,TLSv1.3").build());CdnPlatformFactory.getCdnPlatform(nativeFixture.nativeRoute).httpsConfigurationOther(domain,settings);settings.setForceRedirect(ForceRedirectConfigDTO.builder().status("on").type("https").redirect_code(302).build());CdnPlatformFactory.getCdnPlatform(nativeFixture.nativeRoute).forcedToJump(domain,settings,"302");assertEquals("on",nativeFixture.configs.get(domain.getId()).getForceRedirect());assertEquals(0,f.requests.size(),"Native delegation does not execute plugin package");String journal=JSON.toJSONString(f.jdbc.queryForList("SELECT * FROM kc_plugin_provider_operation"));assertFalse(journal.contains("PRIVATE KEY"));assertFalse(journal.contains("BEGIN CERTIFICATE"));
        f.environment.withProperty("plugin-platform.native-delegates-enabled","false");assertThrows(Exception.class,()->CdnPlatformFactory.getCdnPlatform(nativeFixture.nativeRoute).httpsConfiguration(domain,form));assertEquals(1,writes.get());
    }
}
