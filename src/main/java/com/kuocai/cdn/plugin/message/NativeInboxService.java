package com.kuocai.cdn.plugin.message;

import com.alibaba.fastjson.*;
import com.alibaba.fastjson.parser.Feature;
import com.alibaba.fastjson.serializer.SerializerFeature;
import com.kuocai.cdn.entity.Message;
import com.kuocai.cdn.service.MessageService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StreamUtils;
import javax.annotation.PostConstruct;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.InputStream;
import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.LongSupplier;

/** Host-only, self-recipient inbox. Original message producer/table/legacy service remain authoritative. */
@Service
public class NativeInboxService {
    public static final int PAGE_MAX=50,TEXT_BYTES=8192,SOURCE_BYTES=1048576;
    private static final long SAFE=9007199254740991L,CURSOR_TTL=900000L;
    private final MessageService messages;private final JdbcTemplate jdbc;private final Environment env;
    private final TransactionTemplate tx;private final LongSupplier now;
    private NativeInboxMessageStore inboxStore;
    @Autowired(required=false) public void setNativeInboxStore(NativeInboxMessageStore store){this.inboxStore=store;}
    @Autowired public NativeInboxService(MessageService messages,JdbcTemplate jdbc,Environment env,PlatformTransactionManager manager){this(messages,jdbc,env,manager,System::currentTimeMillis);}
    NativeInboxService(MessageService messages,JdbcTemplate jdbc,Environment env,PlatformTransactionManager manager,LongSupplier now){this.messages=messages;this.jdbc=jdbc;this.env=env;this.now=now;tx=new TransactionTemplate(manager);tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);}
    @PostConstruct public void initialize(){if(env.getProperty("plugin-platform.message-inbox-enabled",Boolean.class,false))createSchema();}
    public void createSchema(){try(InputStream input=new ClassPathResource("plugin/message/native-inbox-v1.sql").getInputStream()){jdbc.execute(StreamUtils.copyToString(input,StandardCharsets.UTF_8));}catch(java.io.IOException failure){throw error("INBOX_SCHEMA_UNAVAILABLE","消息回执迁移不可用",503);}}
    public static boolean supports(String action){return Arrays.asList("inbox.list","inbox.get","inbox.mark-read").contains(action);}

    /** actor/admin come only from the original authenticated host ticket, never plugin input. */
    public JSONObject execute(Long actorId,boolean expectedAdmin,String action,JSONObject supplied){
        if(!env.getProperty("plugin-platform.message-inbox-enabled",Boolean.class,false))throw error("INBOX_DISABLED","本人消息扩展尚未启用，请使用原站内消息",503);
        if(!supports(action))throw error("INBOX_ACTION_DENIED","未开放此消息动作",403);
        if(actorId==null||actorId<=0)throw error("INBOX_ACTOR_CHANGED","当前消息操作者不可用",403);
        if(supplied==null||bytes(JSON.toJSONString(supplied))>4096)throw error("INBOX_INPUT_INVALID","消息输入必须为有界对象",400);
        final JSONObject input=JSON.parseObject(JSON.toJSONString(supplied));final String site=site();cursorKey();
        return tx.execute(status->{
            if(inboxStore!=null)inboxStore.lockGate();
            else if(env.getProperty("plugin-platform.message-inbox-batch-enabled",Boolean.class,false))throw error("INBOX_OWNER_UNAVAILABLE","消息批次owner未闭合",503);
            actor(actorId,expectedAdmin);
            if("inbox.list".equals(action))return list(site,actorId,expectedAdmin,input);
            if("inbox.get".equals(action))return get(site,actorId,expectedAdmin,input);
            return mark(site,actorId,input);
        });
    }
    private void actor(long id,boolean admin){
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT id,role_id,status FROM sys_user WHERE id=? FOR UPDATE",id);
        if(rows.size()!=1)throw error("INBOX_ACTOR_CHANGED","当前消息操作者不可用",403);
        Object role=value(rows.get(0),"role_id"),state=value(rows.get(0),"status");
        if(!(role instanceof Number)||((Number)role).longValue()<1||state==null||Arrays.asList("banned","cancellation").contains(String.valueOf(state))||(((Number)role).longValue()==1)!=admin)throw error("INBOX_ACTOR_CHANGED","当前消息操作者权限已变化",403);
    }
    private JSONObject list(String site,long actor,boolean admin,JSONObject input){
        keys(input,new String[]{"status","limit"},"cursor");String state=string(input,"status");if(!Arrays.asList("all","read","unread").contains(state))invalid();
        Object raw=input.get("limit");if(!(raw instanceof Integer)||((Integer)raw)<1||((Integer)raw)>PAGE_MAX)invalid();int limit=(Integer)raw;Long before=null;
        if(input.containsKey("cursor")){JSONObject cursor=decode(site,actor,admin,"list",string(input,"cursor"));if(!state.equals(cursor.get("status"))||!Integer.valueOf(limit).equals(cursor.get("limit")))invalid();before=id(cursor,"beforeId");}
        List<Message> rows=messages.inboxPage(actor,state,before,limit+1);Map<Long,String> senders=senders(rows);JSONArray items=new JSONArray();
        for(int i=0;i<Math.min(limit,rows.size());i++){Message row=owned(rows.get(i),actor);JSONObject item=metadata(row,senders);item.put("preview",prefix(body(row),256));items.add(item);}
        String next=null;if(rows.size()>limit){JSONObject cursor=cursor(site,actor,admin,"list");cursor.put("status",state);cursor.put("limit",limit);cursor.put("beforeId",String.valueOf(rows.get(limit-1).getId()));next=encode(cursor);}
        JSONObject result=object();result.put("items",items);result.put("unreadCount",unread(actor));result.put("nextCursor",next);bounded(result,65536);return result;
    }
    private JSONObject get(String site,long actor,boolean admin,JSONObject input){
        keys(input,new String[]{"messageId"},"cursor");long id=id(input,"messageId");Message row=owned(messages.inboxOwnedLocked(actor,id),actor);String revision=revision(row),body=body(row);int offset=0;
        if(input.containsKey("cursor")){JSONObject cursor=decode(site,actor,admin,"get",string(input,"cursor"));if(!String.valueOf(id).equals(cursor.get("messageId"))||!revision.equals(cursor.get("revision")))throw error("INBOX_VERSION_CONFLICT","消息已变化，请重新打开详情",409);Object position=cursor.get("offset");if(!(position instanceof Integer)||((Integer)position)<0||((Integer)position)>body.length())invalid();offset=(Integer)position;if(offset>0&&offset<body.length()&&Character.isLowSurrogate(body.charAt(offset)))invalid();}
        String text=prefix(body.substring(offset),TEXT_BYTES);int end=offset+text.length();String next=null;
        if(end<body.length()){JSONObject cursor=cursor(site,actor,admin,"get");cursor.put("messageId",String.valueOf(id));cursor.put("revision",revision);cursor.put("offset",end);next=encode(cursor);}
        JSONObject result=object();result.put("message",metadata(row,senders(Collections.singletonList(row))));result.put("text",text);result.put("complete",next==null);result.put("nextCursor",next);bounded(result,16384);return result;
    }
    private JSONObject mark(String site,long actor,JSONObject input){
        keys(input,new String[]{"messageId","expectedRevision","confirmRead","operationId"});long id=id(input,"messageId");String expected=string(input,"expectedRevision"),operation=string(input,"operationId");
        if(!expected.matches("[a-f0-9]{64}")||!Boolean.TRUE.equals(input.get("confirmRead"))||!operation.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,159}"))invalid();
        if(inboxStore!=null)inboxStore.rejectBatchIdentity(site,actor,operation);
        Message row=owned(messages.inboxOwnedLocked(actor,id),actor);String digest=hash(JSON.toJSONString(new TreeMap<String,Object>(input)));
        List<Map<String,Object>> receipts=jdbc.queryForList("SELECT request_hash,result_json FROM kc_plugin_message_receipt WHERE site_id=? AND actor_id=? AND operation_id=?",site,actor,operation.getBytes(StandardCharsets.UTF_8));
        if(!receipts.isEmpty()){
            if(!digest.equals(value(receipts.get(0),"request_hash")))throw error("IDEMPOTENCY_CONFLICT","同一消息操作ID不能改变输入",409);
            JSONObject previous=JSON.parseObject(String.valueOf(value(receipts.get(0),"result_json")),Feature.OrderedField);
            if(!revision(row).equals(previous.get("revision")))throw error("INBOX_RESULT_STALE","原操作已完成，但消息已变化，请重新读取",409);return previous;
        }
        if(!expected.equals(revision(row)))throw error("INBOX_VERSION_CONFLICT","消息已变化，请重新打开详情",409);
        boolean already="read".equals(row.getStatus());String before=row.getStatus();
        if(!already&&messages.inboxMarkOwnedRead(actor,id)!=1)throw error("INBOX_VERSION_CONFLICT","消息状态已变化，请重新读取",409);
        Message current=owned(messages.inboxOwnedLocked(actor,id),actor);if(!"read".equals(current.getStatus()))throw error("INBOX_SOURCE_INVALID","原生消息已读结果未核实",502);
        JSONObject result=object();result.put("operationId",operation);result.put("messageId",String.valueOf(id));result.put("status","read");result.put("revision",revision(current));result.put("alreadyRead",already);result.put("unreadCount",unread(actor));
        // Source message update + exact command receipt + minimal audit share this MySQL transaction.
        // First response and replay both use the persisted wire JSON: preserve field order
        // and the parser's integer representation, rather than mixing Long/Integer DTO values.
        String receiptJson=JSON.toJSONString(result,SerializerFeature.WriteMapNullValue);
        jdbc.update("INSERT INTO kc_plugin_message_receipt(site_id,actor_id,operation_id,message_id,request_hash,before_status,result_json,created_at) VALUES(?,?,?,?,?,?,?,?)",site,actor,operation.getBytes(StandardCharsets.UTF_8),id,digest,before,receiptJson,now.getAsLong());return JSON.parseObject(receiptJson,Feature.OrderedField);
    }
    private JSONObject metadata(Message row,Map<Long,String> senders){
        JSONObject out=new JSONObject(true);String title=row.getTitle()==null?"":row.getTitle(),bounded=prefix(title,256);out.put("id",String.valueOf(row.getId()));out.put("title",bounded);out.put("titleTruncated",!title.equals(bounded));out.put("status",row.getStatus());out.put("senderDisplayName",row.getSendUserId()==null?"系统消息":senders.getOrDefault(row.getSendUserId(),"已注销用户"));
        Long time=row.getCreateTime()==null?null:row.getCreateTime().getTime();if(time!=null&&(time<0||time>SAFE))throw error("INBOX_SOURCE_INVALID","消息时间无效，请使用原页面核对",502);out.put("createdAt",time);out.put("revision",revision(row));return out;
    }
    private Map<Long,String> senders(List<Message> rows){
        Set<Long> ids=new LinkedHashSet<>();for(Message row:rows)if(row.getSendUserId()!=null)ids.add(row.getSendUserId());Map<Long,String> out=new HashMap<>();if(ids.isEmpty())return out;
        for(Map<String,Object> row:jdbc.queryForList("SELECT id,user_name FROM sys_user WHERE id IN ("+String.join(",",Collections.nCopies(ids.size(),"?"))+")",ids.toArray())){Object id=value(row,"id"),name=value(row,"user_name");if(id instanceof Number&&name!=null)out.put(((Number)id).longValue(),prefix(String.valueOf(name),128));}return out;
    }
    private Message owned(Message row,long actor){if(row==null||row.getId()==null||row.getId()<=0||row.getReceiveUserId()==null||row.getReceiveUserId()!=actor)throw error("INBOX_MESSAGE_NOT_FOUND","消息不存在或不属于当前收件人",404);if(!Arrays.asList("read","unread").contains(row.getStatus()))throw error("INBOX_SOURCE_INVALID","原消息状态无效",502);body(row);return row;}
    private long unread(long actor){long count=messages.inboxUnreadCount(actor);if(count<0||count>SAFE)throw error("INBOX_SOURCE_INVALID","原消息计数无效",502);return count;}
    private static String body(Message row){String body=row.getMessage()==null?"":row.getMessage();if(bytes(body)>SOURCE_BYTES)throw error("INBOX_SOURCE_LIMIT","消息超过本界面读取上限，请使用原站内消息",413);return body;}
    static String revision(Message row){return hash(JSON.toJSONString(Arrays.asList(row.getId(),row.getSendUserId(),row.getReceiveUserId(),row.getTitle(),body(row),row.getStatus(),row.getCreateTime()==null?null:row.getCreateTime().getTime(),row.getUpdateTime()==null?null:row.getUpdateTime().getTime())));}
    private JSONObject cursor(String site,long actor,boolean admin,String kind){JSONObject out=new JSONObject(true);out.put("v",1);out.put("site",site);out.put("actor",String.valueOf(actor));out.put("admin",admin);out.put("kind",kind);out.put("expires",now.getAsLong()+CURSOR_TTL);return out;}
    private String encode(JSONObject cursor){String payload=Base64.getUrlEncoder().withoutPadding().encodeToString(JSON.toJSONString(cursor).getBytes(StandardCharsets.UTF_8));return payload+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(mac(payload));}
    private JSONObject decode(String site,long actor,boolean admin,String kind,String token){
        try{
            if(token.length()>1024||!token.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]{43}"))invalid();String[] parts=token.split("\\.");byte[] payload=Base64.getUrlDecoder().decode(parts[0]);if(!Base64.getUrlEncoder().withoutPadding().encodeToString(payload).equals(parts[0])||!MessageDigest.isEqual(mac(parts[0]),Base64.getUrlDecoder().decode(parts[1])))invalid();JSONObject cursor=JSON.parseObject(new String(payload,StandardCharsets.UTF_8));
            if(!Integer.valueOf(1).equals(cursor.get("v"))||!site.equals(cursor.get("site"))||!String.valueOf(actor).equals(cursor.get("actor"))||!Boolean.valueOf(admin).equals(cursor.get("admin"))||!kind.equals(cursor.get("kind"))||!(cursor.get("expires") instanceof Number)||((Number)cursor.get("expires")).longValue()<=now.getAsLong()||((Number)cursor.get("expires")).longValue()>now.getAsLong()+CURSOR_TTL)invalid();return cursor;
        }catch(NativeInboxException denied){throw denied;}catch(Exception bad){throw error("INBOX_INPUT_INVALID","消息游标无效或已过期，请重新读取",400);}
    }
    private byte[] mac(String value){try{Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(cursorKey(),"HmacSHA256"));return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));}catch(java.security.GeneralSecurityException unavailable){throw error("INBOX_CONFIG_INVALID","消息游标鉴权不可用",503);}}
    private byte[] cursorKey(){String token=env.getProperty("plugin-platform.agent-token","");if(token.length()<32)throw error("INBOX_CONFIG_INVALID","消息网关令牌配置无效",503);try{return MessageDigest.getInstance("SHA-256").digest(("kuocai.native-inbox.cursor.v1\0"+token).getBytes(StandardCharsets.UTF_8));}catch(Exception unavailable){throw error("INBOX_CONFIG_INVALID","消息游标鉴权不可用",503);}}
    private String site(){try{String raw=env.getProperty("plugin-platform.site-host","");String site=IDN.toASCII(raw).toLowerCase(Locale.ROOT);if(site.isEmpty()||site.length()>253||!site.matches("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?"))throw new IllegalArgumentException();return site;}catch(Exception invalid){throw error("INBOX_CONFIG_INVALID","消息站点配置无效",503);}}
    private static JSONObject object(){JSONObject out=new JSONObject(true);out.put("schemaVersion","1");return out;}
    private static Object value(Map<String,Object> row,String key){return row.containsKey(key)?row.get(key):row.get(key.toUpperCase(Locale.ROOT));}
    private static void keys(JSONObject input,String[] required,String...optional){Set<String> allowed=new HashSet<>(Arrays.asList(required));allowed.addAll(Arrays.asList(optional));if(!input.keySet().containsAll(Arrays.asList(required))||!allowed.containsAll(input.keySet()))invalid();}
    private static String string(JSONObject input,String key){Object value=input.get(key);if(!(value instanceof String))invalid();return (String)value;}
    private static long id(JSONObject input,String key){try{String value=string(input,key);if(!value.matches("[1-9][0-9]{0,18}"))invalid();long id=Long.parseLong(value);if(id<=0)invalid();return id;}catch(NumberFormatException invalid){throw error("INBOX_INPUT_INVALID","消息ID无效",400);}}
    static String prefix(String text,int maximum){int end=0,used=0;while(end<text.length()){int cp=text.codePointAt(end),size=new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;if(used+size>maximum)break;used+=size;end+=Character.charCount(cp);}return text.substring(0,end);}
    private static int bytes(String value){return value.getBytes(StandardCharsets.UTF_8).length;}
    private static void bounded(JSONObject value,int maximum){if(bytes(JSON.toJSONString(value,SerializerFeature.WriteMapNullValue))>maximum)throw error("INBOX_SOURCE_LIMIT","消息响应超限，请使用原站内消息",413);}
    private static String hash(String input){try{byte[] bytes=MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));StringBuilder out=new StringBuilder();for(byte value:bytes)out.append(String.format("%02x",value&255));return out.toString();}catch(Exception unavailable){throw new IllegalStateException(unavailable);}}
    private static NativeInboxException error(String code,String message,int status){return new NativeInboxException(code,message,status);}
    private static void invalid(){throw error("INBOX_INPUT_INVALID","消息参数或游标无效",400);}
}
