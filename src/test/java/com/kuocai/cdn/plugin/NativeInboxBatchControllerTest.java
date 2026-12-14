package com.kuocai.cdn.plugin;

import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.plugin.message.NativeInboxBatchService;
import com.kuocai.cdn.plugin.message.NativeInboxMessageStore;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.*;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Actual gateway -> minted ticket -> executeHost -> native batch service -> H2/MyBatis MessageService.
 * Reuses only package-local fixture setup/helpers; no inherited tests or changed legacy assertions.
 * JWT request attributes, product policy and HttpURLConnection agent are explicit local fixtures.
 * No real JWT, network agent, MySQL/Redis, original site startup, browser or OCI claim. */
class NativeInboxBatchControllerTest {
    PluginInboxHostTest f;NativeInboxMessageStore store;
    @BeforeEach void setup()throws Exception{
        f=new PluginInboxHostTest();f.setup();
        f.jdbc.update("INSERT INTO message VALUES(102,1,9,'本人第二条','原消息正文','unread',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        f.env.withProperty("plugin-platform.message-inbox-batch-enabled","true");
        DataSourceTransactionManager manager=new DataSourceTransactionManager(f.jdbc.getDataSource());
        store=new NativeInboxMessageStore(f.jdbc,f.env,manager);store.initialize();
        f.messages.setNativeInboxStore(store);f.inbox.setNativeInboxStore(store);
        f.controller.setNativeInboxBatch(new NativeInboxBatchService(f.messages,store,f.env,manager));
    }
    JSONObject json(String text){return JSONObject.parseObject(text);}
    String capability(String action){switch(action){case "inbox.list":case "inbox.get":return "message.inbox.read";case "inbox.mark-read":return "message.inbox.mark-read";case "inbox.mark-read-batch":return "message.inbox.bulk-mark-read";case "inbox.delete":return "message.inbox.delete";case "inbox.delete-batch":return "message.inbox.bulk-delete";default:return "message.inbox.mark-all-read";}}
    JSONObject invocation(String action,JSONObject input){JSONObject body=new JSONObject(true);body.put("capability",capability(action));body.put("action",action);body.put("resource","self");body.put("input",input);return body;}
    MockHttpServletResponse roundTrip(String action,JSONObject input)throws Exception{final MockHttpServletResponse[] out={null};f.issue(invocation(action,input),(body,context)->out[0]=f.execute(body));assertNotNull(out[0],"gateway must actually mint a ticket and invoke the host callback");return out[0];}
    JSONObject success(String action,JSONObject input)throws Exception{MockHttpServletResponse response=roundTrip(action,input);assertEquals(200,response.getStatus(),response.getContentAsString());return JSONObject.parseObject(response.getContentAsString());}
    JSONObject target(long id)throws Exception{JSONObject detail=success("inbox.get",json("{\"messageId\":\""+id+"\"}")),target=new JSONObject(true);target.put("messageId",String.valueOf(id));target.put("expectedRevision",detail.getJSONObject("message").getString("revision"));return target;}
    JSONObject batch(String operation,boolean deleting,long...ids)throws Exception{JSONObject input=new JSONObject(true);JSONArray targets=new JSONArray();for(long id:ids)targets.add(target(id));input.put("targets",targets);input.put(deleting?"confirmDelete":"confirmRead",true);input.put("operationId",operation);return input;}
    JSONObject delete(String operation,long id)throws Exception{JSONObject input=target(id);input.put("confirmDelete",true);input.put("operationId",operation);return input;}
    JSONObject planInput(JSONObject plan,String operation,boolean step){JSONObject input=new JSONObject(true);input.put("planId",plan.get("planId"));input.put("expectedPlanRevision",plan.get("planRevision"));input.put("operationId",operation);if(step)input.put("confirmRead",true);return input;}
    void error(MockHttpServletResponse response,int status,String code)throws Exception{assertEquals(status,response.getStatus(),response.getContentAsString());assertEquals(code,f.code(response));}
    int commands(){return f.jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_command",Integer.class);}
    long mailbox(){return store.transaction(()->store.mailbox(9));}
    @Test void ordinaryUserHasSevenBatchActionsWithoutCdnDomainsOrNativeSessionAndLegacyHeaderReadsOriginalTable()throws Exception{
        JSONObject marked=success("inbox.mark-read-batch",batch("controller:mark",false,102,101));assertEquals(2,marked.getIntValue("updatedCount"));assertEquals("102",marked.getJSONArray("items").getJSONObject(0).getString("messageId"));assertFalse(f.context.getBooleanValue("admin"));assertEquals("9",f.context.getString("actorId"));assertTrue(f.context.getJSONArray("routeIds").isEmpty());assertFalse(f.context.getJSONArray("actorCapabilities").contains("cdn.config.write"));assertFalse(f.context.getJSONArray("actorCapabilities").contains("cdn.domain.create"));for(String cap:Arrays.asList("message.inbox.read","message.inbox.bulk-mark-read","message.inbox.mark-all-read","message.inbox.delete","message.inbox.bulk-delete"))assertTrue(f.context.getJSONArray("actorCapabilities").contains(cap));assertEquals(0,f.messages.queryUnReadMessagesVo(9L).size());assertEquals(1,f.messages.queryUnReadMessagesVo(10L).size());assertTrue(mailbox()>0);
        success("inbox.delete",delete("controller:single-delete",101));success("inbox.delete-batch",batch("controller:delete-batch",true,102));assertNull(f.messages.queryById(101L));assertNull(f.messages.queryById(102L));
        for(int i=0;i<53;i++)f.messages.sendMessage(1L,9L,"计划目标 "+i,"正文");JSONObject p=success("inbox.read-all.prepare",json("{\"operationId\":\"controller:prepare\"}"));assertEquals(53,p.getIntValue("targetCount"));p=success("inbox.read-all.state",json("{\"planId\":\""+p.getString("planId")+"\"}"));assertEquals(53,f.messages.queryUnReadMessagesVo(9L).size());p=success("inbox.read-all.step",planInput(p,"controller:step",true));assertEquals(50,p.getIntValue("updatedInStep"));assertEquals(3,p.getIntValue("remainingCount"));JSONObject cancelled=success("inbox.read-all.cancel",planInput(p,"controller:cancel",false));assertEquals("CANCELLED",cancelled.getString("state"));assertEquals(3,f.messages.queryUnReadMessagesVo(9L).size());assertEquals(1,f.messages.queryUnReadMessagesVo(10L).size());verify(f.policy,atLeastOnce()).requireValid(PluginInboxHostTest.HOST);
    }
    @Test void messageTicketHasNoCdnSessionOrDomainScopeAndJsonPreservesNativeNullableFields()throws Exception{
        JSONObject input=batch("controller:null-session",false,101);f.issue(invocation("inbox.mark-read-batch",input),(body,context)->{Field tickets=PluginPlatformController.class.getDeclaredField("hostTickets");tickets.setAccessible(true);Object ticket=((Map<?,?>)tickets.get(f.controller)).get(body.getString("hostTicket"));for(String field:Arrays.asList("session","domainScope")){Field value=ticket.getClass().getDeclaredField(field);value.setAccessible(true);assertNull(value.get(ticket));}assertEquals(200,f.execute(body).getStatus());});
        MockHttpServletResponse detail=roundTrip("inbox.get",json("{\"messageId\":\"101\"}"));assertTrue(detail.getContentAsString().contains("\"createdAt\":null"));assertTrue(detail.getContentAsString().contains("\"nextCursor\":null"));
    }
    @Test void bothInboxFlagsAreRecheckedBetweenGatewayTicketAndCallbackBeforeAnyNativeWrite()throws Exception{
        JSONObject input=batch("controller:flag",false,101,102);for(String flag:Arrays.asList("plugin-platform.message-inbox-enabled","plugin-platform.message-inbox-batch-enabled")){f.env.withProperty("plugin-platform.message-inbox-enabled","true").withProperty("plugin-platform.message-inbox-batch-enabled","true");f.issue(invocation("inbox.mark-read-batch",input),(body,context)->{f.env.withProperty(flag,"false");error(f.execute(body),503,flag.endsWith("batch-enabled")?"NATIVE_INBOX_BATCH_DISABLED":"NATIVE_INBOX_DISABLED");error(f.execute(body),403,"HOST_TICKET_INVALID");});}assertEquals("unread",f.messages.queryById(101L).getStatus());assertEquals(0,commands());
    }
    @Test void disabledBatchFlagDoesNotMintNewAuthorityButOriginalThreeActionsRemainAvailable()throws Exception{
        f.env.withProperty("plugin-platform.message-inbox-batch-enabled","false");AtomicBoolean called=new AtomicBoolean();f.issue(invocation("inbox.mark-read-batch",batch("controller:no-batch",false,101)),(body,context)->called.set(true));assertFalse(called.get());assertNull(f.context.get("hostTicket"));assertFalse(f.context.getJSONArray("actorCapabilities").contains("message.inbox.bulk-mark-read"));assertTrue(f.context.getJSONArray("actorCapabilities").contains("message.inbox.read"));assertEquals("101",success("inbox.get",json("{\"messageId\":\"101\"}")).getJSONObject("message").getString("id"));assertEquals(0,commands());
    }
    @Test void mismatchedCapabilityOrCdnActionNeverReceivesAMessageHostTicket()throws Exception{
        JSONObject input=batch("controller:cap-swap",false,101);for(String action:Arrays.asList("inbox.delete-batch","domain.enable")){JSONObject swapped=invocation("inbox.mark-read-batch",f.copy(input));swapped.put("action",action);AtomicBoolean called=new AtomicBoolean();f.issue(swapped,(body,context)->called.set(true));assertFalse(called.get());assertNull(f.context.get("hostTicket"));}assertEquals("unread",f.messages.queryById(101L).getStatus());assertEquals(0,commands());
    }
    @Test void mintedBatchTicketBindsExactCapabilityActionResourceAndFullInputAndIsConsumedOnMismatch()throws Exception{
        JSONObject input=batch("controller:exact",false,102,101);for(String field:Arrays.asList("capability","action","resource","input"))f.issue(invocation("inbox.mark-read-batch",input),(body,context)->{if("capability".equals(field))body.put(field,"cdn.config.write");if("action".equals(field))body.put(field,"inbox.delete-batch");if("resource".equals(field))body.put(field,"domain:some-cdn-domain");if("input".equals(field)){JSONObject changed=f.copy(body.getJSONObject("input"));changed.getJSONArray("targets").getJSONObject(0).put("messageId","201");body.put(field,changed);}error(f.execute(body),403,"HOST_MUTATION_SCOPE");error(f.execute(body),403,"HOST_TICKET_INVALID");});assertEquals(2,f.messages.queryUnReadMessages(9L).size());assertEquals(0,commands());
    }
    @Test void foreignDomainScopeAndCallerRecipientFieldsCannotExpandSelf()throws Exception{
        JSONObject input=batch("controller:scope",false,101),broad=invocation("inbox.mark-read-batch",f.copy(input));broad.put("resource","domain:101");f.issue(broad,(body,context)->error(f.execute(body),403,"NATIVE_INBOX_SCOPE"));JSONObject withDomain=f.copy(input);withDomain.put("domainId","101");error(roundTrip("inbox.mark-read-batch",withDomain),400,"INBOX_INPUT_INVALID");JSONObject withActor=f.copy(input);withActor.put("actorId","10");error(roundTrip("inbox.mark-read-batch",withActor),400,"INBOX_INPUT_INVALID");assertEquals("unread",f.messages.queryById(101L).getStatus());assertEquals(0,commands());
    }
    @Test void evenCurrentlyOwnedCdnDomainPageCannotLendItsDomainTicketToMessageBatch()throws Exception{
        JSONObject input=batch("controller:domain-page",false,101);CdnDomain domain=new CdnDomain();domain.setDomainId("owned-cdn");domain.setDomainName("owned.example");domain.setRoute("self_hosted");domain.setUserId(9L);when(f.domains.queryByUserId(9L)).thenReturn(Collections.singletonList(domain));
        f.during=null;MockHttpServletRequest initial=f.userRequest("GET","/plugin-platform/v1/view/state",9);initial.addParameter("domainId","owned-cdn");MockHttpServletResponse page=new MockHttpServletResponse();f.controller.gateway(initial,page);assertEquals(200,page.getStatus());
        AtomicBoolean called=new AtomicBoolean();f.submitted=invocation("inbox.mark-read-batch",input);f.during=(body,context)->{called.set(true);assertEquals("owned-cdn",context.getString("domainId"));error(f.execute(body),403,"NATIVE_INBOX_SCOPE");};MockHttpServletRequest request=f.userRequest("POST","/plugin-platform/v1/view/installations/com.kuocai.native-inbox/invoke",9);request.setSession(initial.getSession());request.addParameter("view","extension");request.addParameter("domainId","owned-cdn");request.addHeader("X-CSRF-Token",initial.getSession().getAttribute("pluginPlatformCsrf"));request.setContentType("application/json");request.setContent(f.submitted.toJSONString().getBytes(java.nio.charset.StandardCharsets.UTF_8));MockHttpServletResponse response=new MockHttpServletResponse();f.controller.gateway(request,response);assertEquals(200,response.getStatus(),response.getContentAsString());f.during=null;assertTrue(called.get(),"test must reach a genuinely gateway-minted domain-scoped ticket");assertEquals("unread",f.messages.queryById(101L).getStatus());assertEquals(0,commands());
    }
    @Test void currentDatabaseRoleAndAccountStatusAreCheckedAfterMintBeforeBatchServiceRuns()throws Exception{
        JSONObject input=batch("controller:actor",false,101);for(String mutation:Arrays.asList("role_id=1","status='banned'","status='cancellation'")){f.jdbc.update("UPDATE sys_user SET role_id=2,status='certified' WHERE id=9");f.issue(invocation("inbox.mark-read-batch",input),(body,context)->{f.jdbc.update("UPDATE sys_user SET "+mutation+" WHERE id=9");error(f.execute(body),403,"HOST_ACTOR_CHANGED");});}assertEquals("unread",f.messages.queryById(101L).getStatus());assertEquals(0,commands());
    }
    @Test void planAlsoChecksExactCurrentNonAdminRoleInsteadOfOnlyAdminBoolean()throws Exception{
        JSONObject p=success("inbox.read-all.prepare",json("{\"operationId\":\"controller:role-plan\"}"));f.issue(invocation("inbox.read-all.step",planInput(p,"controller:changed-role",true)),(body,context)->{f.jdbc.update("UPDATE sys_user SET role_id=3 WHERE id=9");error(f.execute(body),403,"INBOX_ACTOR_CHANGED");});assertEquals(2,f.messages.queryUnReadMessages(9L).size());assertEquals(1,commands());
    }
    @Test void exactTicketIsSingleUseAndUnusedOrExpiredTicketCannotBeCalledLater()throws Exception{
        JSONObject input=batch("controller:one-use",false,101);f.issue(invocation("inbox.mark-read-batch",input),(body,context)->{assertEquals(200,f.execute(body).getStatus());error(f.execute(body),403,"HOST_TICKET_INVALID");});assertEquals(1,commands());
        f.issue(invocation("inbox.read-all.prepare",json("{\"operationId\":\"controller:unused\"}")),(body,context)->{});error(f.execute(f.callbackBody(f.latestTicket)),403,"HOST_TICKET_INVALID");
        f.issue(invocation("inbox.read-all.prepare",json("{\"operationId\":\"controller:expired\"}")),(body,context)->{Field tickets=PluginPlatformController.class.getDeclaredField("hostTickets");tickets.setAccessible(true);Object ticket=((Map<?,?>)tickets.get(f.controller)).get(body.getString("hostTicket"));Field expires=ticket.getClass().getDeclaredField("expires");expires.setAccessible(true);expires.setLong(ticket,System.currentTimeMillis()-1);error(f.execute(body),403,"HOST_TICKET_INVALID");});assertEquals(1,commands());
    }
    @Test void newTicketCanRecheckCommittedNativeDeleteButCannotDeleteReconstructedSameId()throws Exception{
        JSONObject input=delete("controller:replay-delete",101),result=success("inbox.delete",input);assertNull(f.messages.queryById(101L));assertEquals(result,success("inbox.delete",input));assertEquals(1,commands());f.jdbc.update("INSERT INTO message VALUES(101,1,9,'重建的本人新消息','不能被旧命令删除','unread',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");error(roundTrip("inbox.delete",input),409,"INBOX_DELETE_RESULT_STALE");assertEquals("重建的本人新消息",f.messages.queryById(101L).getTitle());assertEquals("unread",f.messages.queryById(101L).getStatus());assertEquals(1,commands());
    }
    @Test void currentForeignRowsAndForgedActorAreNeverSubstitutedForTicketActorAndAdminIsStillSelf()throws Exception{
        JSONObject foreign=json("{\"targets\":[{\"messageId\":\"201\",\"expectedRevision\":\""+String.join("",Collections.nCopies(64,"a"))+"\"}],\"confirmRead\":true,\"operationId\":\"controller:foreign\"}");f.issue(invocation("inbox.mark-read-batch",foreign),(body,context)->{body.put("actorId","10");body.put("userId","10");error(f.execute(body),404,"INBOX_MESSAGE_NOT_FOUND");});f.issueAs(1,invocation("inbox.mark-read-batch",batch("controller:admin-self",false,101)),(body,context)->{assertTrue(context.getBooleanValue("admin"));error(f.execute(body),404,"INBOX_MESSAGE_NOT_FOUND");});assertEquals("unread",f.messages.queryById(201L).getStatus());assertEquals("unread",f.messages.queryById(101L).getStatus());assertEquals(0,commands());
    }
    @Test void batchCommandInsertFaultRollsBackOriginalRowsMailboxAndReceiptThenExactOperationMayRetry()throws Exception{
        JSONObject input=batch("controller:rollback",false,101,102);long before=mailbox();f.jdbc.execute("ALTER TABLE kc_plugin_message_command ADD CONSTRAINT reject_controller_batch CHECK(action <> 'inbox.mark-read-batch')");error(roundTrip("inbox.mark-read-batch",input),503,"NATIVE_INBOX_UNAVAILABLE");assertEquals("unread",f.messages.queryById(101L).getStatus());assertEquals("unread",f.messages.queryById(102L).getStatus());assertEquals(before,mailbox());assertEquals(0,commands());assertEquals(2,f.messages.queryUnReadMessagesVo(9L).size());f.jdbc.execute("ALTER TABLE kc_plugin_message_command DROP CONSTRAINT reject_controller_batch");assertEquals(2,success("inbox.mark-read-batch",input).getIntValue("updatedCount"));assertEquals(1,commands());assertEquals(0,f.messages.queryUnReadMessagesVo(9L).size());
    }
    @Test void badServerTokenRemoteAddressOrHostCannotConsumeAValidBatchTicket()throws Exception{
        JSONObject input=batch("controller:server-auth",false,101);f.issue(invocation("inbox.mark-read-batch",input),(body,context)->{for(String invalid:Arrays.asList("token","remote","host")){MockHttpServletRequest request=f.hostRequest(body);if("token".equals(invalid)){request.removeHeader("Authorization");request.addHeader("Authorization","Bearer incorrect");}if("remote".equals(invalid))request.setRemoteAddr("203.0.113.10");if("host".equals(invalid)){request.removeHeader("Host");request.addHeader("Host","foreign.example");}MockHttpServletResponse response=new MockHttpServletResponse();f.controller.executeHost(request,response);error(response,403,"host".equals(invalid)?"SITE_HOST_MISMATCH":"HOST_AUTH_REQUIRED");}assertEquals(200,f.execute(body).getStatus());});assertEquals("read",f.messages.queryById(101L).getStatus());assertEquals(1,commands());
    }
}
