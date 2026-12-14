package com.kuocai.cdn.plugin;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.api.DomainConfig;
import com.kuocai.cdn.api.DomainBasicInfo;
import com.kuocai.cdn.entity.CdnDomain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import javax.servlet.http.Cookie;
import java.util.*;
import java.net.URI;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PluginNativeBrokerTest {
    @Test void preparationUsesOriginalPageAndOnlyExtractsFreshnessCode() throws Exception {
        PluginNativeBroker broker=new PluginNativeBroker(mock(PluginNativeRoutePolicy.class)){
            @Override protected String invokeNativeText(NativeSession session,String method,String path,Map<String,String> fields,JSONObject json){assertEquals("GET",method);assertEquals("/domain-create",path);return "<html>private original page<span style=\"display: none\" id=\"verifyCode\">123456</span></html>";}
        };
        JSONObject prepared=broker.execute("cdn.domain.create","domain.prepare",new JSONObject(),null,null);assertEquals("123456",prepared.getString("verifyCode"));assertFalse(prepared.toJSONString().contains("private original"));assertEquals(300,prepared.getIntValue("expiresInSeconds"));
    }
    CdnDomain domain(){CdnDomain d=new CdnDomain();d.setId(11L);d.setUserId(5L);d.setDomainName("owned.example.com");d.setRoute("self_hosted");return d;}
    @Test void fixedNativeCreatePreservesOriginalFormAndStripsResponseSecrets() throws Exception {
        final List<String> called=new ArrayList<>();PluginNativeBroker broker=new PluginNativeBroker(mock(PluginNativeRoutePolicy.class)){
            @Override protected JSONObject invokeNative(NativeSession session,String method,String path,Map<String,String> form,JSONObject body){called.add(method+" "+path);assertEquals("page-freshness",form.get("verifyCode"));assertFalse(form.containsKey("route"));assertFalse(form.containsKey("userId"));assertEquals("owned.example.com",form.get("domainName"));return JSONObject.parseObject("{\"code\":\"SUCCESS\",\"data\":{\"privateKey\":\"never-forward\"}}");}
        };
        JSONObject input=JSONObject.parseObject("{\"domainName\":\"owned.example.com\",\"businessType\":\"web\",\"serviceArea\":\"mainland_china\",\"originType\":\"ipaddr\",\"originAddr\":\"192.0.2.1\",\"verifyCode\":\"page-freshness\",\"confirmMutation\":true}");
        JSONObject result=broker.execute("cdn.domain.create","domain.create",input,null,null);assertEquals("ACCEPTED",result.getString("status"));assertFalse(result.toJSONString().contains("never-forward"));assertEquals(Collections.singletonList("POST /CdnDomain/create"),called);
        input.put("route","huawei");assertThrows(IllegalArgumentException.class,()->broker.execute("cdn.domain.create","domain.create",input,null,null));assertEquals(1,called.size());
    }
    @Test void rangeUsesActualNativeDatabaseIdAndOriginalControllerOnly() throws Exception {
        final List<String> called=new ArrayList<>();PluginNativeBroker broker=new PluginNativeBroker(mock(PluginNativeRoutePolicy.class)){
            @Override protected JSONObject invokeNative(NativeSession session,String method,String path,Map<String,String> form,JSONObject body){called.add(path);assertEquals(11L,body.getLongValue("doMainId"));assertEquals("on",body.getString("status"));assertEquals(2,body.size());return JSONObject.parseObject("{\"code\":\"SUCCESS\"}");}
        };
        assertEquals("CONFIGURING",broker.execute("cdn.config.write","origin.range.set",JSONObject.parseObject("{\"domainId\":\"11\",\"status\":\"on\",\"confirmMutation\":true}"),domain(),null).getString("status"));assertEquals(Collections.singletonList("/CdnDomainOriginHost/saveRangeSwitch"),called);
        assertThrows(IllegalArgumentException.class,()->broker.execute("cdn.config.write","origin.range.set",JSONObject.parseObject("{\"domainId\":\"11\",\"status\":\"on\"}"),domain(),null));
    }
    @Test void usageKeepsNativeUnitsAndNeverMakesMissingDataZeroOrReturnsPrivateFields() throws Exception {
        JSONObject data=JSONObject.parseObject("{\"Resource\":{\"resource_summary\":{\"access_flux_byte\":9007199254740993},\"resource_detail\":{\"flux\":{\"unit\":\"GB\",\"data\":[1,2]}},\"labels\":[\"12:00\",\"12:05\"],\"credential\":\"private\"}}");
        JSONObject safe=PluginNativeBroker.usage(data,"bytes","11","2026-01-01 00:00:00","2026-01-01 01:00:00");assertEquals("9007199254740993",safe.getString("value"));assertEquals("byte",safe.getString("unit"));assertEquals("GB",safe.getJSONObject("series").getString("unit"));assertFalse(safe.toJSONString().contains("private"));
        assertThrows(IllegalStateException.class,()->PluginNativeBroker.usage(new JSONObject(),"bytes","11","s","e"));
        assertThrows(Exception.class,()->PluginNativeBroker.parseTime("2026-02-30 00:00:00"));
        PluginNativeBroker broker=new PluginNativeBroker(mock(PluginNativeRoutePolicy.class));assertThrows(IllegalArgumentException.class,()->broker.execute("cdn.usage.read","usage.query",JSONObject.parseObject("{\"domainId\":\"11\",\"metric\":\"bytes\",\"startTime\":\"2026-01-01 00:00:00\",\"endTime\":\"2026-01-10 00:00:00\"}"),domain(),null));
    }
    @Test void providerStatusUsesNativeBindingsAndProjectsOnlyStatus() throws Exception {
        PluginNativeRoutePolicy routes=mock(PluginNativeRoutePolicy.class);CdnDomain domain=domain();when(routes.require(domain,"self-hosted")).thenReturn(Collections.singletonList(domain));
        PluginNativeBroker broker=new PluginNativeBroker(routes){@Override protected DomainConfig readConfig(CdnDomain d){DomainConfig config=new DomainConfig();DomainBasicInfo info=new DomainBasicInfo();info.setDomainStatus("online");config.setDomainBasicInfo(info);return config;}};
        JSONObject result=broker.execute("provider.self-hosted.invoke","domain.status",JSONObject.parseObject("{\"domainId\":\"11\"}"),domain,null);assertEquals("online",result.getJSONArray("statuses").getJSONObject(0).getString("status"));verify(routes).require(domain,"self-hosted");assertFalse(result.containsKey("domainBackSourceInfo"));
    }
    @Test void nativeSessionRetainsOnlyOriginalCookiesInsideJavaAndRejectsExternalOrigin() {
        MockHttpServletRequest request=new MockHttpServletRequest();request.setLocalPort(8080);request.setCookies(new Cookie("kuocai_cdn_token","signed-original-token"),new Cookie("JSESSIONID","original-session"),new Cookie("unrelated","private"));
        PluginNativeBroker.NativeSession session=PluginNativeBroker.session(request,"http://127.0.0.1:8080/","cdn.example.com");assertEquals(URI.create("http://127.0.0.1:8080/"),session.endpoint);assertFalse(session.cookies.contains("unrelated"));assertTrue(session.cookies.contains("signed-original-token"));
        assertThrows(IllegalArgumentException.class,()->PluginNativeBroker.session(request,"https://vendor.example","cdn.example.com"));assertThrows(IllegalArgumentException.class,()->PluginNativeBroker.session(new MockHttpServletRequest(),"http://127.0.0.1:8080/","cdn.example.com"));
    }
}
