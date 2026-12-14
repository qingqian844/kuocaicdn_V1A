package com.kuocai.cdn.controller.login;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.kuocai.cdn.async.SmsAsync;
import com.kuocai.cdn.config.SystemConfig;
import com.kuocai.cdn.controller.base.BaseController;
import com.kuocai.cdn.controller.system.DashboardPageController;
import com.kuocai.cdn.dao.LoginDeviceDao;
import com.kuocai.cdn.dao.SysUserDao;
import com.kuocai.cdn.entity.*;
import com.kuocai.cdn.service.*;
import com.kuocai.cdn.service.base.BaseService;
import com.kuocai.cdn.util.JedisUtil;
import com.kuocai.cdn.util.JwtUtil;
import com.kuocai.cdn.util.PasswordUtils;
import com.kuocai.cdn.vo.WebsiteBaseConfigVo;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import redis.clients.jedis.*;
import javax.servlet.http.Cookie;
import java.lang.reflect.*;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real original mappings/services/password/JWT + MyBatis/H2. Redis and optional geo are isolated transports. */
class Qa013OrdinaryDashboardTest {
    JdbcTemplate jdbc;SysUserService users;SysUserDao userDao;NativeDevices devices;LoginDeviceDao deviceDao;
    DashboardPageController dashboard;MockMvc mvc;SysUser ordinary;Object previousPool;WebsiteBaseConfigVo previousWebsite;
    final Map<String,Object> previousJwt=new HashMap<>();final Map<String,String> redis=new HashMap<>();
    final String password="Qa013Fixture8!",address="198.51.100.7";

    static class NativeDevices extends LoginDeviceService {
        RuntimeException geoFailure;Map<String,Object> geo;
        @Override protected Map<String,Object> queryIpInfo(String ip){if(geoFailure!=null)throw geoFailure;return geo;}
    }
    @BeforeEach void setup()throws Exception{
        previousPool=ReflectionTestUtils.getField(JedisUtil.class,"jedisPool");previousWebsite=SystemConfig.websiteBaseConfig;
        for(String name:Arrays.asList("rsaPublicKey","rsaPrivateKey","algorithm","verifier")){Field f=JwtUtil.class.getDeclaredField(name);f.setAccessible(true);previousJwt.put(name,f.get(null));}
        KeyPairGenerator generator=KeyPairGenerator.getInstance("RSA");generator.initialize(2048);KeyPair pair=generator.generateKeyPair();JwtUtil.configure(Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()),Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
        SystemConfig.websiteBaseConfig=WebsiteBaseConfigVo.builder().websiteName("QA013 local fixture").defaultUserRoute("self_hosted_mainland").build();
        JedisPool pool=mock(JedisPool.class);Jedis client=mock(Jedis.class);when(pool.getResource()).thenReturn(client);when(client.get(anyString())).thenAnswer(i->redis.get(i.getArgument(0)));when(client.setex(anyString(),anyInt(),anyString())).thenAnswer(i->{redis.put(i.getArgument(0),i.getArgument(2));return "OK";});when(client.set(anyString(),anyString())).thenAnswer(i->{redis.put(i.getArgument(0),i.getArgument(1));return "OK";});when(client.del(anyString())).thenAnswer(i->redis.remove(i.getArgument(0))==null?0L:1L);new JedisUtil().setJedisPool(pool);
        DriverManagerDataSource ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");ds.setDriverClassName("org.h2.Driver");jdbc=new JdbcTemplate(ds);table("sys_user",SysUser.class);table("login_device",LoginDevice.class);
        MybatisConfiguration configuration=new MybatisConfiguration();configuration.setMapUnderscoreToCamelCase(true);configuration.addMapper(SysUserDao.class);configuration.addMapper(LoginDeviceDao.class);MybatisSqlSessionFactoryBean factory=new MybatisSqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(configuration);SqlSessionTemplate sql=new SqlSessionTemplate(factory.getObject());userDao=sql.getMapper(SysUserDao.class);deviceDao=sql.getMapper(LoginDeviceDao.class);
        users=new SysUserService();injectDao(users,SysUserService.class,userDao);devices=new NativeDevices();injectDao(devices,LoginDeviceService.class,deviceDao);devices.geo=new HashMap<>();devices.geo.put("country","中国");devices.geo.put("city","哈尔滨");devices.geo.put("districts","南岗");ReflectionTestUtils.setField(users,"loginDeviceService",devices);SysRoleService roles=mock(SysRoleService.class);when(roles.queryById(2L)).thenReturn(SysRole.builder().id(2L).roleCode("user").build());ReflectionTestUtils.setField(users,"roleService",roles);ReflectionTestUtils.setField(users,"sysUserBannedService",mock(SysUserBannedService.class));
        ordinary=SysUser.builder().id(9L).roleId(2L).userName("qa013ordinary").userPwd(PasswordUtils.hash(password)).route("self_hosted_mainland").status("register_not_certified").phone("13000000009").build();userDao.insert(ordinary);userDao.insert(SysUser.builder().id(10L).roleId(1L).userName("adminonly").phone("13000000010").userPwd(PasswordUtils.hash(password)).route("self_hosted_mainland").status("normal").build());
        LoginController login=new LoginController(users,mock(SmsAsync.class),mock(InstallationStateService.class));dashboard=new DashboardPageController();wireBase(login);wireBase(dashboard);CdnDomainStatisticsService stats=mock(CdnDomainStatisticsService.class);Map<String,Long> counts=new HashMap<>();counts.put("domainCount",0L);counts.put("orderCount",0L);when(stats.queryCountStatistics(9L)).thenReturn(counts);ReflectionTestUtils.setField(dashboard,"statisticsService",stats);mvc=MockMvcBuilders.standaloneSetup(login,dashboard).build();
    }
    @AfterEach void restore()throws Exception{
        ReflectionTestUtils.setField(JedisUtil.class,"jedisPool",previousPool);SystemConfig.websiteBaseConfig=previousWebsite;
        // Do not log or write signing keys; restore the exact previous in-memory configuration.
        for(Map.Entry<String,Object> item:previousJwt.entrySet()){Field f=JwtUtil.class.getDeclaredField(item.getKey());f.setAccessible(true);f.set(null,item.getValue());}
    }
    void table(String name,Class<?> type){List<String> fields=new ArrayList<>();for(Field f:type.getDeclaredFields()){TableField annotation=f.getAnnotation(TableField.class);if(Modifier.isStatic(f.getModifiers())||(annotation!=null&&!annotation.exist()))continue;String column=f.getName().replaceAll("([a-z0-9])([A-Z])","$1_$2").toLowerCase(Locale.ROOT);String sqlType=f.getType()==Long.class?"BIGINT":f.getType()==Integer.class?"INTEGER":f.getType()==Boolean.class?"BOOLEAN":f.getType()==Date.class?"TIMESTAMP":f.getType()==BigDecimal.class?"DECIMAL(28,8)":"VARCHAR(2048)";fields.add(column+" "+sqlType+("id".equals(column)?" PRIMARY KEY":""));}jdbc.execute("CREATE TABLE "+name+"("+String.join(",",fields)+")");}
    void injectDao(Object service,Class<?> declared,Object mapper)throws Exception{Field own=declared.getDeclaredField("dao");own.setAccessible(true);own.set(service,mapper);Field base=BaseService.class.getDeclaredField("dao");base.setAccessible(true);base.set(service,mapper);}
    void wireBase(BaseController controller)throws Exception{for(Field f:BaseController.class.getDeclaredFields()){Package p=f.getType().getPackage();if(p!=null&&(p.getName().startsWith("com.kuocai.cdn.service")||f.getName().equals("licenseService")||f.getName().equals("channelSales"))){f.setAccessible(true);f.set(controller,mock(f.getType()));}}ReflectionTestUtils.setField(controller,"sysUserService",users);ReflectionTestUtils.setField(controller,"loginDeviceService",devices);}
    MvcResult form(String account,String suppliedPassword)throws Exception{return mvc.perform(post("/login/loginUser").param("userAccount",account).param("userPwd",suppliedPassword).param("roleId","1").param("remember","false").header("User-Agent","Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36").with(r->{r.setRemoteAddr(address);return r;})).andExpect(status().isOk()).andReturn();}
    String token(MvcResult login)throws Exception{assertEquals("SUCCESS",JSON.parseObject(login.getResponse().getContentAsString()).getString("code"));String cookie=login.getResponse().getHeader("Set-Cookie");assertNotNull(cookie);String token=cookie.substring("kuocai_cdn_token=".length(),cookie.indexOf(';'));Map<String,String> claims=JwtUtil.getValidationsObjects(token);assertEquals("9",claims.get("userId"));assertEquals("user",claims.get("roleCode"));assertEquals("self_hosted_mainland",claims.get("route"));assertEquals("9",redis.get("token:"+token));assertEquals(2L,((SysUser)login.getRequest().getSession().getAttribute("loginUser")).getRoleId());return token;}
    MvcResult page(String token,MockHttpSession session)throws Exception{return mvc.perform(get("/dashboard").session(session).cookie(new Cookie("kuocai_cdn_token",token)).requestAttr(JwtUtil.CLAIMS_KEY,JwtUtil.getValidationsObjects(token))).andExpect(status().isOk()).andExpect(view().name("user/dashboard")).andReturn();}
    @Test void emptyAndNullDeviceLookupUseTheOriginalDefaultUserViewWithoutSyntheticRows()throws Exception{
        mvc.perform(get("/user-login")).andExpect(status().isOk()).andExpect(view().name("user/login"));org.springframework.mock.web.MockHttpServletRequest request=new org.springframework.mock.web.MockHttpServletRequest();String signed=users.getUserSignToken(ordinary,false,request);MvcResult first=page(signed,(MockHttpSession)request.getSession());assertNull(first.getModelAndView().getModel().get("loginDevice"));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM login_device",Integer.class));
        LoginDeviceService nullResult=mock(LoginDeviceService.class);when(nullResult.queryUserLastLoginDevice(9L,1)).thenReturn(null);ReflectionTestUtils.setField(dashboard,"loginDeviceService",nullResult);assertNull(page(signed,(MockHttpSession)request.getSession()).getModelAndView().getModel().get("loginDevice"));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM login_device",Integer.class));
    }
    @Test void refusedGeoDependencyStillPersistsRealNativeDeviceAndOriginalFormLoginReachesDashboard()throws Exception{
        devices.geoFailure=new IllegalStateException(new ConnectException("isolated geo transport refused"));MvcResult login=form("13000000009",password);String signed=token(login);assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM login_device",Integer.class));LoginDevice row=devices.queryUserLastLoginDevice(9L,1).get(0);assertEquals("特殊地址-未知-未知",row.getLocation());assertEquals(address,row.getLoginIp());assertNotNull(row.getLoginTime());assertNotNull(row.getBrowser());assertNotNull(row.getDevice());assertEquals(9L,row.getUserId());LoginDevice shown=(LoginDevice)page(signed,(MockHttpSession)login.getRequest().getSession()).getModelAndView().getModel().get("loginDevice");assertEquals(row.getId(),shown.getId());assertNotNull(userDao.selectById(9L).getLastLoginTime());
    }
    @Test void existingNewestDeviceBelongsToCurrentUserAndSuccessfulGeoEnrichmentIsPreserved()throws Exception{
        deviceDao.insert(LoginDevice.builder().id(1L).userId(9L).location("previous").loginTime(new Date(1000)).build());deviceDao.insert(LoginDevice.builder().id(2L).userId(10L).location("foreign").loginTime(new Date(System.currentTimeMillis()+60000)).build());MvcResult login=form("13000000009",password);LoginDevice shown=(LoginDevice)page(token(login),(MockHttpSession)login.getRequest().getSession()).getModelAndView().getModel().get("loginDevice");assertEquals(9L,shown.getUserId());assertEquals("中国-哈尔滨-南岗",shown.getLocation());assertNotEquals(1L,shown.getId());assertNotEquals(2L,shown.getId());assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM login_device",Integer.class));
    }
    @Test void deviceInsertDatabaseFailureKeepsExistingNativeLoginCatchAndEmptyDashboard()throws Exception{
        jdbc.execute("ALTER TABLE login_device ADD CONSTRAINT deny_fixture_insert CHECK(user_id<>9)");MvcResult login=form("13000000009",password);String signed=token(login);assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM login_device",Integer.class));assertNull(page(signed,(MockHttpSession)login.getRequest().getSession()).getModelAndView().getModel().get("loginDevice"));assertNotNull(userDao.selectById(9L).getLastLoginTime());
    }
    @Test void unavailableDeviceTableDoesNotBreakLoginOrOriginalDefaultDashboard()throws Exception{
        jdbc.execute("DROP TABLE login_device");MvcResult login=form("13000000009",password);String signed=token(login);assertTrue(devices.queryUserLastLoginDevice(9L,1).isEmpty());assertNull(page(signed,(MockHttpSession)login.getRequest().getSession()).getModelAndView().getModel().get("loginDevice"));assertNotNull(userDao.selectById(9L).getLastLoginTime());
    }
    @Test void absentOptionalGeoDataStoresUnknownLocationRatherThanInventingDeviceOrLocation()throws Exception{
        devices.geo=null;MvcResult login=form("13000000009",password);String signed=token(login);LoginDevice row=(LoginDevice)page(signed,(MockHttpSession)login.getRequest().getSession()).getModelAndView().getModel().get("loginDevice");assertEquals("特殊地址-未知-未知",row.getLocation());assertEquals(address,row.getLoginIp());assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM login_device",Integer.class));
    }
    @Test void badPasswordUnknownAccountAndAdminAccountCannotBecomeOrdinaryAuthenticatedSessions()throws Exception{
        for(String[] attempt:new String[][]{{"13000000009","incorrect"},{"missing-user",password},{"13000000010",password}}){MvcResult result=form(attempt[0],attempt[1]);JSONObject body=JSON.parseObject(result.getResponse().getContentAsString());assertNotEquals("SUCCESS",body.getString("code"));assertNull(result.getResponse().getHeader("Set-Cookie"));assertNull(result.getRequest().getSession().getAttribute("loginUser"));}assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM login_device",Integer.class));assertTrue(redis.keySet().stream().noneMatch(k->k.startsWith("token:")));assertNull(userDao.selectById(9L).getLastLoginTime());
    }
}
