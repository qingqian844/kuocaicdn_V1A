package com.kuocai.cdn.plugin.message;

import com.alibaba.fastjson.*;
import com.alibaba.fastjson.serializer.SerializerFeature;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.kuocai.cdn.dao.MessageDao;
import com.kuocai.cdn.service.MessageService;
import com.kuocai.cdn.service.base.BaseService;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

/** Actual H2/MySQL-mode SQL, MyBatis original mapper/service and transaction manager. No fake write owner. */
class NativeInboxServiceTest {
    JdbcTemplate jdbc;MessageService messages;DataSourceTransactionManager manager;MockEnvironment env;NativeInboxService bridge;
    AtomicLong clock=new AtomicLong(1792300000000L);
    @BeforeEach void setup()throws Exception{
        DriverManagerDataSource ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000","sa","");ds.setDriverClassName("org.h2.Driver");jdbc=new JdbcTemplate(ds);manager=new DataSourceTransactionManager(ds);
        jdbc.execute("CREATE TABLE sys_user(id BIGINT PRIMARY KEY,role_id BIGINT,status VARCHAR(64),user_name VARCHAR(1000))");
        jdbc.execute("CREATE TABLE message(id BIGINT PRIMARY KEY,send_user_id BIGINT,receive_user_id BIGINT,title VARCHAR(2000),message TEXT,status VARCHAR(16),create_time TIMESTAMP,update_time TIMESTAMP)");
        jdbc.update("INSERT INTO sys_user VALUES(1,1,'certified','管理员'),(9,2,'certified','甲'),(10,2,'certified','乙')");
        MybatisConfiguration config=new MybatisConfiguration();config.setMapUnderscoreToCamelCase(true);config.addMapper(MessageDao.class);MybatisSqlSessionFactoryBean factory=new MybatisSqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(config);MessageDao dao=new SqlSessionTemplate(factory.getObject()).getMapper(MessageDao.class);
        messages=new MessageService();for(Class<?> type:new Class<?>[]{BaseService.class,MessageService.class}){Field field=type.getDeclaredField("dao");field.setAccessible(true);field.set(messages,dao);}
        env=new MockEnvironment().withProperty("plugin-platform.message-inbox-enabled","true").withProperty("plugin-platform.site-host","site.example").withProperty("plugin-platform.agent-token","test-native-inbox-key-at-least-thirty-two-bytes");bridge=newBridge();bridge.initialize();
        put(101L,9L,"消息一","正文一","unread");put(102L,9L,"消息二","正文二","unread");put(201L,10L,"乙消息","乙正文","unread");put(301L,1L,"管理本人","管理员也限本人","unread");
    }
    NativeInboxService newBridge(){return new NativeInboxService(messages,jdbc,env,manager,clock::get);}
    JSONObject json(String raw){return JSON.parseObject(raw);}
    void put(long id,long recipient,String title,String text,String status){jdbc.update("INSERT INTO message VALUES(?,1,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",id,recipient,title,text,status);}
    JSONObject list(long actor,String status,int limit){return bridge.execute(actor,actor==1,"inbox.list",json("{\"status\":\""+status+"\",\"limit\":"+limit+"}"));}
    JSONObject get(long actor,long id){return bridge.execute(actor,actor==1,"inbox.get",json("{\"messageId\":\""+id+"\"}"));}
    JSONObject command(long id,String revision,String operation){JSONObject value=new JSONObject();value.put("messageId",String.valueOf(id));value.put("expectedRevision",revision);value.put("confirmRead",true);value.put("operationId",operation);return value;}
    JSONObject mark(long actor,long id,String operation){return bridge.execute(actor,actor==1,"inbox.mark-read",command(id,get(actor,id).getJSONObject("message").getString("revision"),operation));}
    NativeInboxException denied(String code,org.junit.jupiter.api.function.Executable action){NativeInboxException ex=assertThrows(NativeInboxException.class,action);assertEquals(code,ex.getCode());return ex;}
    @Test void actualOriginalRowsAreSelfOnlyKeysetPagedAndUnreadCountIsGlobalSelf(){
        JSONObject first=list(9,"all",1);assertEquals("102",first.getJSONArray("items").getJSONObject(0).getString("id"));assertEquals(2,first.getLongValue("unreadCount"));
        JSONObject input=json("{\"status\":\"all\",\"limit\":1}");input.put("cursor",first.getString("nextCursor"));JSONObject second=bridge.execute(9L,false,"inbox.list",input);assertEquals("101",second.getJSONArray("items").getJSONObject(0).getString("id"));assertNull(second.get("nextCursor"));
        assertEquals(1,list(1,"all",50).getJSONArray("items").size());assertEquals("301",list(1,"all",50).getJSONArray("items").getJSONObject(0).getString("id"));assertEquals("201",list(10,"all",50).getJSONArray("items").getJSONObject(0).getString("id"));
    }
    @Test void missingAndForeignRowsHaveSame404AndAdminCannotReadOthers(){
        assertEquals(404,denied("INBOX_MESSAGE_NOT_FOUND",()->get(9,201)).getStatus());denied("INBOX_MESSAGE_NOT_FOUND",()->get(9,999));denied("INBOX_MESSAGE_NOT_FOUND",()->get(1,101));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_receipt",Integer.class));
    }
    @Test void trueMarkReadTransactionIsVisibleThroughOriginalServiceAndExactReceiptSurvivesNewBridge(){
        String revision=get(9,101).getJSONObject("message").getString("revision");JSONObject input=command(101,revision,"read:101");assertEquals(2,messages.queryUnReadMessages(9L).size());
        JSONObject out=bridge.execute(9L,false,"inbox.mark-read",input);assertEquals("read",messages.queryById(101L).getStatus());assertEquals(1,messages.queryUnReadMessages(9L).size());assertEquals(1,messages.queryUnReadMessages(10L).size());assertFalse(out.getBooleanValue("alreadyRead"));assertEquals(1,out.getLongValue("unreadCount"));
        assertEquals(out,newBridge().execute(9L,false,"inbox.mark-read",input));assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_receipt",Integer.class));assertNotEquals(revision,out.getString("revision"));
    }
    @Test void receiptFailureRollsBackTheOriginalRowAndCommandCanRetryOnlyAfterFailureRemoved(){
        jdbc.execute("ALTER TABLE kc_plugin_message_receipt ADD CONSTRAINT reject_fixture_receipt CHECK(operation_id <> X'726f6c6c6261636b')");JSONObject input=command(101,get(9,101).getJSONObject("message").getString("revision"),"rollback");
        assertThrows(Exception.class,()->bridge.execute(9L,false,"inbox.mark-read",input));assertEquals("unread",messages.queryById(101L).getStatus());assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_receipt",Integer.class));jdbc.execute("ALTER TABLE kc_plugin_message_receipt DROP CONSTRAINT reject_fixture_receipt");assertEquals("read",bridge.execute(9L,false,"inbox.mark-read",input).getString("status"));
    }
    @Test void sameOperationDifferentPayloadConflictsAndNeverWritesSecondRow(){
        mark(9,101,"one");denied("IDEMPOTENCY_CONFLICT",()->mark(9,102,"one"));assertEquals("unread",messages.queryById(102L).getStatus());assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_receipt",Integer.class));
    }
    @Test void operationIdentityIsCaseExactEvenWhenDatabaseDefaultTextCollationIsNot(){
        mark(9,101,"Read:exact");mark(9,102,"read:exact");assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_receipt",Integer.class));assertEquals(0,messages.queryUnReadMessages(9L).size());
    }
    @Test void staleExpectedRevisionCannotWriteAndCompletedReceiptCannotMaskChangedSource(){
        JSONObject command=command(101,get(9,101).getJSONObject("message").getString("revision"),"stale");jdbc.update("UPDATE message SET message='新正文' WHERE id=101");denied("INBOX_VERSION_CONFLICT",()->bridge.execute(9L,false,"inbox.mark-read",command));assertEquals("unread",messages.queryById(101L).getStatus());
        JSONObject fresh=command(101,get(9,101).getJSONObject("message").getString("revision"),"done");bridge.execute(9L,false,"inbox.mark-read",fresh);jdbc.update("UPDATE message SET title='再次修改' WHERE id=101");denied("INBOX_RESULT_STALE",()->bridge.execute(9L,false,"inbox.mark-read",fresh));assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_receipt",Integer.class));
    }
    @Test void replayRechecksCurrentRecipientAndCurrentActorRoleState(){
        JSONObject input=command(101,get(9,101).getJSONObject("message").getString("revision"),"owner");bridge.execute(9L,false,"inbox.mark-read",input);jdbc.update("UPDATE message SET receive_user_id=10 WHERE id=101");denied("INBOX_MESSAGE_NOT_FOUND",()->bridge.execute(9L,false,"inbox.mark-read",input));
        jdbc.update("UPDATE sys_user SET role_id=1 WHERE id=9");denied("INBOX_ACTOR_CHANGED",()->list(9,"all",10));jdbc.update("UPDATE sys_user SET role_id=2,status='banned' WHERE id=9");denied("INBOX_ACTOR_CHANGED",()->list(9,"all",10));jdbc.update("DELETE FROM sys_user WHERE id=9");denied("INBOX_ACTOR_CHANGED",()->list(9,"all",10));
    }
    @Test void alreadyReadIsTruthfulAndReceiptedWithoutChangingOtherFields(){
        mark(9,101,"first");String title=messages.queryById(101L).getTitle();JSONObject out=mark(9,101,"second");assertTrue(out.getBooleanValue("alreadyRead"));assertEquals(title,messages.queryById(101L).getTitle());assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_receipt",Integer.class));
    }
    @Test void concurrentExactCommandsSerializeToOneReceiptAndReturnTheIdenticalCommittedResult()throws Exception{
        JSONObject input=command(101,get(9,101).getJSONObject("message").getString("revision"),"parallel");ExecutorService pool=Executors.newFixedThreadPool(2);CountDownLatch start=new CountDownLatch(1);try{Callable<JSONObject> run=()->{start.await();return newBridge().execute(9L,false,"inbox.mark-read",input);};Future<JSONObject>a=pool.submit(run),b=pool.submit(run);start.countDown();assertEquals(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS));assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM kc_plugin_message_receipt",Integer.class));}finally{pool.shutdownNow();}
    }
    @Test void unicodeBodyIsExplicitlyChunkedOnUtf8BoundaryAndCannotMixRevisions(){
        String body=String.join("",Collections.nCopies(5000,"中😀"));jdbc.update("UPDATE message SET message=? WHERE id=101",body);StringBuilder joined=new StringBuilder();JSONObject input=json("{\"messageId\":\"101\"}");JSONObject part;int chunks=0;do{part=bridge.execute(9L,false,"inbox.get",input);String text=part.getString("text");assertTrue(text.getBytes(StandardCharsets.UTF_8).length<=8192);assertFalse(text.endsWith("\uD83D"));joined.append(text);input.put("cursor",part.getString("nextCursor"));chunks++;}while(!part.getBooleanValue("complete"));assertTrue(chunks>1);assertEquals(body,joined.toString());
        JSONObject first=get(9,101);jdbc.update("UPDATE message SET message='修改' WHERE id=101");JSONObject next=json("{\"messageId\":\"101\"}");next.put("cursor",first.getString("nextCursor"));denied("INBOX_VERSION_CONFLICT",()->bridge.execute(9L,false,"inbox.get",next));
    }
    @Test void listCursorIsMacBoundToActorSiteStatusPageSizeAndExpiry(){
        String cursor=list(9,"all",1).getString("nextCursor");JSONObject input=json("{\"status\":\"all\",\"limit\":1}");input.put("cursor",cursor);denied("INBOX_INPUT_INVALID",()->bridge.execute(10L,false,"inbox.list",input));input.put("status","unread");denied("INBOX_INPUT_INVALID",()->bridge.execute(9L,false,"inbox.list",input));input.put("status","all");input.put("limit",2);denied("INBOX_INPUT_INVALID",()->bridge.execute(9L,false,"inbox.list",input));input.put("limit",1);input.put("cursor",cursor.substring(0,10)+"A"+cursor.substring(11));denied("INBOX_INPUT_INVALID",()->bridge.execute(9L,false,"inbox.list",input));input.put("cursor",cursor);env.withProperty("plugin-platform.site-host","other.example");denied("INBOX_INPUT_INVALID",()->bridge.execute(9L,false,"inbox.list",input));env.withProperty("plugin-platform.site-host","site.example");clock.addAndGet(900001);denied("INBOX_INPUT_INVALID",()->bridge.execute(9L,false,"inbox.list",input));
    }
    @Test void nullTimeAndSenderMissingAreClosedTextMetadataAndLargeTitlesAreMarkedTruncated(){
        jdbc.update("UPDATE message SET title=?,send_user_id=999,create_time=NULL WHERE id=101",String.join("",Collections.nCopies(200,"中")));JSONObject item=get(9,101).getJSONObject("message");assertTrue(item.getBooleanValue("titleTruncated"));assertTrue(item.getString("title").getBytes(StandardCharsets.UTF_8).length<=256);assertEquals("已注销用户",item.getString("senderDisplayName"));assertTrue(item.containsKey("createdAt"));assertNull(item.get("createdAt"));assertTrue(JSON.toJSONString(item,SerializerFeature.WriteMapNullValue).contains("\"createdAt\":null"));jdbc.update("UPDATE message SET send_user_id=NULL,message=NULL WHERE id=101");assertEquals("系统消息",get(9,101).getJSONObject("message").getString("senderDisplayName"));assertEquals("",get(9,101).getString("text"));assertTrue(get(9,101).getBooleanValue("complete"));
    }
    @Test void longIdsStayDecimalStringsAndUnknownKeysOrCoercedTypesNeverReachMutation(){
        put(Long.MAX_VALUE,9,"大ID","正文","unread");assertEquals(String.valueOf(Long.MAX_VALUE),get(9,Long.MAX_VALUE).getJSONObject("message").getString("id"));
        for(String raw:Arrays.asList("{\"messageId\":101}","{\"messageId\":\"0\"}","{\"messageId\":\"9223372036854775808\"}","{\"messageId\":\"101\",\"actorId\":\"10\"}"))denied("INBOX_INPUT_INVALID",()->bridge.execute(9L,false,"inbox.get",json(raw)));
        denied("INBOX_INPUT_INVALID",()->bridge.execute(9L,false,"inbox.list",json("{\"status\":\"all\",\"limit\":51}")));JSONObject write=command(101,get(9,101).getJSONObject("message").getString("revision"),"check");write.put("confirmRead","true");denied("INBOX_INPUT_INVALID",()->bridge.execute(9L,false,"inbox.mark-read",write));assertEquals("unread",messages.queryById(101L).getStatus());
    }
    @Test void independentDisabledFlagFailsBeforeDatabaseAndOversizedOriginalBodyHasVisibleLimit(){
        env.withProperty("plugin-platform.message-inbox-enabled","false");denied("INBOX_DISABLED",()->list(9,"all",1));env.withProperty("plugin-platform.message-inbox-enabled","true");jdbc.update("UPDATE message SET message=? WHERE id=101",String.join("",Collections.nCopies(1048577,"x")));assertEquals(413,denied("INBOX_SOURCE_LIMIT",()->get(9,101)).getStatus());assertEquals("unread",messages.queryById(101L).getStatus());
    }
    @Test void invalidConfigAndUndeclaredActionsCannotUseNativeOwner(){
        denied("INBOX_ACTION_DENIED",()->bridge.execute(9L,false,"message.send",new JSONObject()));env.withProperty("plugin-platform.agent-token","short");denied("INBOX_CONFIG_INVALID",()->list(9,"all",1));env.withProperty("plugin-platform.agent-token","test-native-inbox-key-at-least-thirty-two-bytes");env.withProperty("plugin-platform.site-host","https://bad.example/path");denied("INBOX_CONFIG_INVALID",()->list(9,"all",1));
    }
}
