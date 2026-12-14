package com.kuocai.cdn.plugin;

import com.alibaba.fastjson.*;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.kuocai.cdn.dao.MessageDao;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.plugin.message.NativeInboxService;
import com.kuocai.cdn.service.*;
import com.kuocai.cdn.service.base.BaseService;
import com.kuocai.cdn.util.JwtUtil;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.*;
import java.io.*;
import java.lang.reflect.Field;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Actual central Controller -> actual NativeInboxService -> H2/MyBatis original owner.
 * HTTP agent transport, authenticated request claims and product policy are explicit fixtures.
 * Tickets are minted only by gateway, and callbacks occur during its real transport lifetime. */
class PluginInboxHostTest {
    static final String TOKEN="isolated-inbox-host-test-key-at-least-thirty-two-bytes",HOST="site.example";
    JdbcTemplate jdbc;MessageService messages;NativeInboxService inbox;PluginPlatformController controller;
    MockEnvironment env;SysUserService users;CdnDomainService domains;PluginProductPolicy policy;
    JSONObject context;DuringAgent during;MockHttpServletRequest sessionRequest;String latestTicket;
    interface DuringAgent { void accept(JSONObject body,JSONObject context)throws Exception; }
    @BeforeEach void setup()throws Exception{
        DriverManagerDataSource ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");ds.setDriverClassName("org.h2.Driver");jdbc=new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE sys_user(id BIGINT PRIMARY KEY,role_id BIGINT,status VARCHAR(64),user_name VARCHAR(128))");jdbc.execute("CREATE TABLE message(id BIGINT PRIMARY KEY,send_user_id BIGINT,receive_user_id BIGINT,title VARCHAR(512),message TEXT,status VARCHAR(16),create_time TIMESTAMP,update_time TIMESTAMP)");
        jdbc.update("INSERT INTO sys_user VALUES(1,1,'certified','管理员'),(9,2,'certified','甲'),(10,2,'certified','乙')");jdbc.update("INSERT INTO message VALUES(101,1,9,'本人消息','<script>只是文本</script>','unread',NULL,NULL),(201,1,10,'他人消息','不可泄漏','unread',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        MybatisConfiguration config=new MybatisConfiguration();config.setMapUnderscoreToCamelCase(true);config.addMapper(MessageDao.class);MybatisSqlSessionFactoryBean factory=new MybatisSqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(config);MessageDao dao=new SqlSessionTemplate(factory.getObject()).getMapper(MessageDao.class);messages=new MessageService();for(Class<?> type:new Class<?>[]{BaseService.class,MessageService.class}){Field f=type.getDeclaredField("dao");f.setAccessible(true);f.set(messages,dao);}
        users=mock(SysUserService.class);when(users.queryById(anyLong())).thenAnswer(i->currentUser(i.getArgument(0)));when(users.queryByIds(anyList())).thenAnswer(i->{List<Long> ids=i.getArgument(0);List<SysUser> result=new ArrayList<>();for(Long id:ids){SysUser user=id==null?null:currentUser(id);if(user!=null)result.add(user);}return result;});Field uf=MessageService.class.getDeclaredField("sysUserService");uf.setAccessible(true);uf.set(messages,users);
        domains=mock(CdnDomainService.class);when(domains.queryByUserId(anyLong())).thenReturn(Collections.emptyList());when(domains.queryAll()).thenReturn(Collections.emptyList());policy=mock(PluginProductPolicy.class);when(policy.edition()).thenReturn("open-source");when(policy.productBuild()).thenReturn("2.2.1.0");
        env=new MockEnvironment().withProperty("plugin-platform.agent-url","http://127.0.0.1:8092").withProperty("plugin-platform.agent-token",TOKEN).withProperty("plugin-platform.site-host",HOST).withProperty("plugin-platform.message-inbox-enabled","true").withProperty("plugin-platform.native-business-enabled","false");inbox=new NativeInboxService(messages,jdbc,env,new DataSourceTransactionManager(ds));inbox.initialize();
        controller=new PluginPlatformController(env,users,domains,policy){@Override protected HttpURLConnection openConnection(URI uri)throws Exception{
            assertEquals("127.0.0.1",uri.getHost());HttpURLConnection agent=mock(HttpURLConnection.class);when(agent.getOutputStream()).thenReturn(new ByteArrayOutputStream());when(agent.getInputStream()).thenAnswer(i->new ByteArrayInputStream("{\"agentTransport\":\"fixture\"}".getBytes(StandardCharsets.UTF_8)));
            doAnswer(i->{context=JSONObject.parseObject(new String(Base64.getUrlDecoder().decode(i.getArgument(1,String.class)),StandardCharsets.UTF_8));return null;}).when(agent).setRequestProperty(eq("X-Kuocai-Context"),anyString());
            when(agent.getResponseCode()).thenAnswer(i->{String ticket=context.getString("hostTicket");if(ticket!=null){latestTicket=ticket;if(during!=null)during.accept(callbackBody(ticket),context);}return 200;});return agent;
        }};controller.setNativeInbox(inbox);
    }
    JSONObject submitted;
    SysUser currentUser(Long id){List<Map<String,Object>> rows=jdbc.queryForList("SELECT id,role_id,status,user_name FROM sys_user WHERE id=?",id);if(rows.isEmpty())return null;Map<String,Object> r=rows.get(0);return SysUser.builder().id(((Number)r.get("ID")).longValue()).roleId(((Number)r.get("ROLE_ID")).longValue()).status(String.valueOf(r.get("STATUS"))).userName(String.valueOf(r.get("USER_NAME"))).build();}
    JSONObject copy(JSONObject value){return JSONObject.parseObject(value.toJSONString());}
    JSONObject invocation(String action,JSONObject input){JSONObject body=new JSONObject();body.put("capability","inbox.mark-read".equals(action)?"message.inbox.mark-read":"message.inbox.read");body.put("action",action);body.put("resource","self");body.put("input",input);return body;}
    JSONObject callbackBody(String ticket){JSONObject body=copy(submitted);body.put("hostTicket",ticket);return body;}
    MockHttpServletRequest userRequest(String method,String path,long actor){MockHttpServletRequest request=new MockHttpServletRequest(method,path);request.addHeader("Host",HOST);Map<String,String> claims=new HashMap<>();claims.put("userId",String.valueOf(actor));claims.put("role","admin");request.setAttribute(JwtUtil.CLAIMS_KEY,claims);return request;}
    void issue(JSONObject invocation,DuringAgent callback)throws Exception{issueAs(9,invocation,callback);}
    void issueAs(long actor,JSONObject invocation,DuringAgent callback)throws Exception{
        during=null;sessionRequest=userRequest("GET","/plugin-platform/v1/view/state",actor);MockHttpServletResponse initial=new MockHttpServletResponse();controller.gateway(sessionRequest,initial);assertEquals(200,initial.getStatus(),initial.getContentAsString());
        submitted=copy(invocation);during=callback;MockHttpServletRequest request=userRequest("POST","/plugin-platform/v1/view/installations/com.kuocai.native-inbox/invoke",actor);request.setSession(sessionRequest.getSession());request.addHeader("X-CSRF-Token",sessionRequest.getSession().getAttribute("pluginPlatformCsrf"));request.addHeader("Idempotency-Key",UUID.randomUUID().toString());request.addParameter("view","extension");request.setContentType("application/json");request.setContent(submitted.toJSONString().getBytes(StandardCharsets.UTF_8));MockHttpServletResponse response=new MockHttpServletResponse();controller.gateway(request,response);assertEquals(200,response.getStatus(),response.getContentAsString());during=null;
    }
    MockHttpServletRequest hostRequest(JSONObject body){MockHttpServletRequest request=new MockHttpServletRequest("POST","/api/plugin-platform-host/v1/execute");request.setRemoteAddr("127.0.0.1");request.addHeader("Host",HOST);request.addHeader("Authorization","Bearer "+TOKEN);request.setContentType("application/json");request.setContent(body.toJSONString().getBytes(StandardCharsets.UTF_8));return request;}
    MockHttpServletResponse execute(JSONObject body)throws Exception{MockHttpServletResponse response=new MockHttpServletResponse();controller.executeHost(hostRequest(body),response);return response;}
    MockHttpServletResponse roundTrip(String action,JSONObject input)throws Exception{final MockHttpServletResponse[] result={null};issue(invocation(action,input),(body,ctx)->result[0]=execute(body));assertNotNull(result[0]);return result[0];}
    JSONObject success(String action,JSONObject input)throws Exception{MockHttpServletResponse response=roundTrip(action,input);assertEquals(200,response.getStatus(),response.getContentAsString());return JSONObject.parseObject(response.getContentAsString());}
    JSONObject getInput(String id){JSONObject out=new JSONObject();out.put("messageId",id);return out;}
    JSONObject markInput(String revision,String operation){JSONObject out=getInput("101");out.put("expectedRevision",revision);out.put("confirmRead",true);out.put("operationId",operation);return out;}
    String code(MockHttpServletResponse response)throws Exception{return JSONObject.parseObject(response.getContentAsString()).getString("code");}
    @Test void realGatewayTicketsWorkForSelfInboxWhileCdnFlagOffAndLegacyHeaderReadsSameCommittedRow()throws Exception{
        JSONObject list=success("inbox.list",JSONObject.parseObject("{\"status\":\"all\",\"limit\":20}"));assertEquals(1,list.getJSONArray("items").size());assertEquals("101",list.getJSONArray("items").getJSONObject(0).getString("id"));assertTrue(context.getJSONArray("actorCapabilities").contains("message.inbox.read"));assertFalse(context.getJSONArray("actorCapabilities").contains("cdn.config.write"));assertFalse(context.getBooleanValue("admin"));assertTrue(context.getJSONArray("routeIds").isEmpty());
        JSONObject detail=success("inbox.get",getInput("101"));assertEquals("<script>只是文本</script>",detail.getString("text"));assertEquals(1,messages.queryUnReadMessagesVo(9L).size());JSONObject marked=success("inbox.mark-read",markInput(detail.getJSONObject("message").getString("revision"),"controller:read"));assertEquals("read",marked.getString("status"));assertEquals("read",messages.queryById(101L).getStatus());assertEquals(0,messages.queryUnReadMessagesVo(9L).size());assertEquals(1,messages.queryUnReadMessagesVo(10L).size());assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_receipt",Integer.class));assertEquals("read",success("inbox.get",getInput("101")).getJSONObject("message").getString("status"));verify(policy,atLeastOnce()).requireValid(HOST);
    }
    @Test void actualControllerJsonKeepsRequiredNullFieldsAndMintedMessageTicketHasNoNativeSession()throws Exception{
        issue(invocation("inbox.get",getInput("101")),(body,ctx)->{Field tickets=PluginPlatformController.class.getDeclaredField("hostTickets");tickets.setAccessible(true);Object ticket=((Map<?,?>)tickets.get(controller)).get(body.getString("hostTicket"));for(String key:Arrays.asList("session","domainScope")){Field field=ticket.getClass().getDeclaredField(key);field.setAccessible(true);assertNull(field.get(ticket));}MockHttpServletResponse out=execute(body);assertEquals(200,out.getStatus());assertTrue(out.getContentAsString().contains("\"createdAt\":null"));assertTrue(out.getContentAsString().contains("\"nextCursor\":null"));});
    }
    @Test void ticketIsOneUseAndGatewayAlwaysDropsUnusedTicketAfterTransportReturns()throws Exception{
        issue(invocation("inbox.get",getInput("101")),(body,ctx)->{assertEquals(200,execute(body).getStatus());MockHttpServletResponse again=execute(body);assertEquals(403,again.getStatus());assertEquals("HOST_TICKET_INVALID",code(again));});
        issue(invocation("inbox.get",getInput("101")),(body,ctx)->{});MockHttpServletResponse late=execute(callbackBody(latestTicket));assertEquals(403,late.getStatus());assertEquals("HOST_TICKET_INVALID",code(late));
    }
    @Test void changingAnyExactCapabilityActionResourceOrInputConsumesAndRejectsTicket()throws Exception{
        for(String field:Arrays.asList("capability","action","resource","input"))issue(invocation("inbox.get",getInput("101")),(body,ctx)->{if("capability".equals(field))body.put(field,"message.inbox.mark-read");if("action".equals(field))body.put(field,"inbox.mark-read");if("resource".equals(field))body.put(field,"assigned-routes");if("input".equals(field))body.put(field,getInput("201"));MockHttpServletResponse denied=execute(body);assertEquals(403,denied.getStatus());assertEquals("HOST_MUTATION_SCOPE",code(denied));assertEquals("HOST_TICKET_INVALID",code(execute(body)));});assertEquals("unread",messages.queryById(101L).getStatus());
    }
    @Test void expiredMintedTicketIsRejectedWithoutWallClockSleep()throws Exception{
        issue(invocation("inbox.get",getInput("101")),(body,ctx)->{Field tickets=PluginPlatformController.class.getDeclaredField("hostTickets");tickets.setAccessible(true);Object ticket=((Map<?,?>)tickets.get(controller)).get(body.getString("hostTicket"));Field expires=ticket.getClass().getDeclaredField("expires");expires.setAccessible(true);expires.setLong(ticket,System.currentTimeMillis()-1);MockHttpServletResponse out=execute(body);assertEquals(403,out.getStatus());assertEquals("HOST_TICKET_INVALID",code(out));});
    }
    @Test void currentDatabaseRoleOrAccountStateChangeBetweenTicketAndCallbackIsRejected()throws Exception{
        for(String change:Arrays.asList("role_id=1","status='banned'","status='cancellation'")){jdbc.update("UPDATE sys_user SET role_id=2,status='certified' WHERE id=9");issue(invocation("inbox.get",getInput("101")),(body,ctx)->{jdbc.update("UPDATE sys_user SET "+change+" WHERE id=9");MockHttpServletResponse denied=execute(body);assertEquals(403,denied.getStatus());assertEquals("HOST_ACTOR_CHANGED",code(denied));});}assertEquals("unread",messages.queryById(101L).getStatus());
    }
    @Test void foreignRowsAndForgedActorOrRecipientNeverOverrideTicketActorAndAdminRemainsSelf()throws Exception{
        MockHttpServletResponse foreign=roundTrip("inbox.get",getInput("201"));assertEquals(404,foreign.getStatus());assertEquals("INBOX_MESSAGE_NOT_FOUND",code(foreign));
        issue(invocation("inbox.get",getInput("201")),(body,ctx)->{body.put("actorId","10");body.put("userId","10");MockHttpServletResponse denied=execute(body);assertEquals(404,denied.getStatus());assertEquals("INBOX_MESSAGE_NOT_FOUND",code(denied));});
        JSONObject forged=getInput("101");forged.put("recipientId","10");MockHttpServletResponse bad=roundTrip("inbox.get",forged);assertEquals(400,bad.getStatus());assertEquals("INBOX_INPUT_INVALID",code(bad));
        issueAs(1,invocation("inbox.get",getInput("101")),(body,ctx)->{assertTrue(ctx.getBooleanValue("admin"));assertEquals(404,execute(body).getStatus());});
    }
    @Test void actionCapabilityMismatchAndNonSelfScopeAreDeniedEvenIfGatewaySignedExactRequest()throws Exception{
        JSONObject swapped=invocation("inbox.mark-read",markInput(String.join("",Collections.nCopies(64,"a")),"bad"));swapped.put("capability","message.inbox.read");issue(swapped,(body,ctx)->{MockHttpServletResponse denied=execute(body);assertEquals(403,denied.getStatus());assertEquals("NATIVE_INBOX_SCOPE",code(denied));});JSONObject broad=invocation("inbox.get",getInput("101"));broad.put("resource","assigned-routes");issue(broad,(body,ctx)->assertEquals("NATIVE_INBOX_SCOPE",code(execute(body))));
    }
    @Test void independentFlagIsRecheckedAfterTicketAndBadServerAuthenticationCannotConsumeIt()throws Exception{
        issue(invocation("inbox.get",getInput("101")),(body,ctx)->{MockHttpServletRequest external=hostRequest(body);external.setRemoteAddr("203.0.113.1");MockHttpServletResponse out=new MockHttpServletResponse();controller.executeHost(external,out);assertEquals("HOST_AUTH_REQUIRED",code(out));MockHttpServletRequest badToken=hostRequest(body);badToken.removeHeader("Authorization");badToken.addHeader("Authorization","Bearer wrong");out=new MockHttpServletResponse();controller.executeHost(badToken,out);assertEquals("HOST_AUTH_REQUIRED",code(out));assertEquals(200,execute(body).getStatus());});
        issue(invocation("inbox.get",getInput("101")),(body,ctx)->{env.withProperty("plugin-platform.message-inbox-enabled","false");MockHttpServletResponse denied=execute(body);assertEquals(503,denied.getStatus());assertEquals("NATIVE_INBOX_DISABLED",code(denied));});
    }
    @Test void controllerReportsFailureAndOriginalUnreadRowPlusReceiptRollBackTogether()throws Exception{
        String revision=success("inbox.get",getInput("101")).getJSONObject("message").getString("revision");JSONObject input=markInput(revision,"rollback:controller");jdbc.execute("ALTER TABLE kc_plugin_message_receipt ADD CONSTRAINT reject_controller_receipt CHECK(operation_id <> X'726f6c6c6261636b3a636f6e74726f6c6c6572')");MockHttpServletResponse failed=roundTrip("inbox.mark-read",input);assertEquals(503,failed.getStatus());assertEquals("NATIVE_INBOX_UNAVAILABLE",code(failed));assertEquals("unread",messages.queryById(101L).getStatus());assertEquals(1,messages.queryUnReadMessagesVo(9L).size());assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_receipt",Integer.class));jdbc.execute("ALTER TABLE kc_plugin_message_receipt DROP CONSTRAINT reject_controller_receipt");assertEquals("read",success("inbox.mark-read",input).getString("status"));assertEquals(0,messages.queryUnReadMessagesVo(9L).size());
    }
}
