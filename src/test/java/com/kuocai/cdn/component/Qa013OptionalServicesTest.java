package com.kuocai.cdn.component;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kuocai.cdn.async.SmsAsync;
import com.kuocai.cdn.config.SystemConfig;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.service.SysConfigService;
import com.kuocai.cdn.util.JedisUtil;
import com.kuocai.cdn.vo.*;
import java.util.*;
import javax.mail.MessagingException;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import static org.junit.jupiter.api.Assertions.*;

class Qa013OptionalServicesTest {
    private static final String MAIL="notice@example.invalid";
    private static final String PHONE="13800000111";
    private static final String MARKER="synthetic-delivery-marker";
    private static final class Settings extends SysConfigService {
        final Map<Class<?>,Object> values=new HashMap<>();
        @Override public <T> T getConfigContentVo(Class<T> type,String name) {return type.cast(values.get(type));}
    }
    private static final class Memory extends Jedis {
        final Map<String,String> writes=new HashMap<>();
        @Override public void close(){}
        @Override public String get(String key){return writes.get(key);}
        @Override public Long incr(String key){writes.put(key,"1");return 1L;}
        @Override public Long expire(String key,long seconds){return 1L;}
        @Override public String setex(String key,long seconds,String value) {
            assertEquals(300L,seconds);
            writes.put(key,value);
            return "OK";
        }
    }
    @Test void missingAndEmptyConfigurationDoNotBlockStartupOrReuseOldClients() {
        Settings settings=new Settings();
        PreloadComponent preload=new PreloadComponent(settings);
        EmailConfigVo oldEmail=SystemConfig.emailConfig;
        SmsConfigVo oldSms=SystemConfig.smsConfig;
        EmailTemplateVo oldEmailTemplate=SystemConfig.emailTemplateConfig;
        SmsTemplateVo oldSmsTemplate=SystemConfig.smsTemplateConfig;
        String from=EmailClient.fromEmail,title=EmailClient.fromTitle,login=EmailClient.userName,
               password=EmailClient.password,host=EmailClient.host,appKey=SmsClient.smsAppKey,sign=SmsClient.smsSign;
        Integer port=EmailClient.port,appId=SmsClient.smsAppId;
        try {
            settings.values.put(EmailConfigVo.class,EmailConfigVo.builder().senderMailbox(MAIL).senderTitle("QA013")
                    .smtpServer("mail.example.invalid").serverPort(465).authorizationPassword(MARKER).build());
            settings.values.put(SmsConfigVo.class,SmsConfigVo.builder().sdkAppId(23).secretKey(MARKER).smsSign("QA013").build());
            preload.loadEmailConfig();preload.loadSmsConfig();
            assertEquals(MARKER,EmailClient.password);
            assertEquals(MARKER,SmsClient.smsAppKey);
            assertEquals(465,EmailClient.port.intValue());
            settings.values.clear();
            for (int v=0;v<2;v++) {
                if(v==1) {
                    settings.values.put(EmailConfigVo.class,new EmailConfigVo());
                    settings.values.put(SmsConfigVo.class,new SmsConfigVo());
                }
                preload.loadEmailConfig();preload.loadSmsConfig();
                assertTrue(SystemConfig.smsConfig.empty());
                assertTrue(SystemConfig.emailConfig.empty());
                assertNotNull(SystemConfig.emailTemplateConfig);
                assertNotNull(SystemConfig.smsTemplateConfig);
                assertNull(EmailClient.password);
                assertNull(EmailClient.userName);
                assertNull(EmailClient.host);
                assertNull(EmailClient.port);
                assertNull(SmsClient.smsAppKey);
                assertNull(SmsClient.smsAppId);
                assertNull(SmsClient.smsSign);
            }
        } finally {
            SystemConfig.emailConfig=oldEmail;SystemConfig.smsConfig=oldSms;
            SystemConfig.emailTemplateConfig=oldEmailTemplate;SystemConfig.smsTemplateConfig=oldSmsTemplate;
            EmailClient.fromEmail=from;EmailClient.fromTitle=title;EmailClient.userName=login;
            EmailClient.password=password;EmailClient.host=host;EmailClient.port=port;
            SmsClient.smsAppId=appId;SmsClient.smsAppKey=appKey;SmsClient.smsSign=sign;
        }
    }
    @Test void noDeliveryWithoutCompleteSettingsAndTemplate() {
        EmailClient mail=new EmailClient();
        SmsClient sms=new SmsClient();
        assertThrows(MessagingException.class,()->mail.sendEmailCode(null,null,MAIL,MARKER));
        assertThrows(MessagingException.class,()->mail.sendEmailCode(new EmailConfigVo(),new EmailTemplateVo(),MAIL,MARKER));
        assertThrows(MessagingException.class,()->mail.sendEmailWithSubject(null,"QA",MAIL,MARKER));
        assertThrows(BusinessException.class,()->sms.sendCode(null,null,PHONE,MARKER));
        assertThrows(BusinessException.class,()->sms.sendSms(new SmsConfigVo(),1,PHONE,MARKER));
        assertThrows(BusinessException.class,()->sms.sendSms(SmsConfigVo.builder().sdkAppId(1).secretKey(MARKER)
                .smsSign("QA").build(),null,PHONE,MARKER));
    }
    @Test void registrationAndAccountNoticesCommitOnlyToCacheAndNeverLogRecipientOrCode() throws Exception {
        JedisPool old=(JedisPool)ReflectionTestUtils.getField(JedisUtil.class,"jedisPool");
        Memory cache=new Memory();
        SmsAsync flow=new SmsAsync();
        ReflectionTestUtils.setField(flow,"smsClient",new SmsClient() {
            @Override public String sendCode(SmsConfigVo a,SmsTemplateVo b,String c,String d){return MARKER;}
        });
        ReflectionTestUtils.setField(flow,"emailClient",new EmailClient() {
            @Override public String sendEmailCode(EmailConfigVo a,EmailTemplateVo b,String c,String d){return MARKER;}
        });
        Logger logger=(Logger)LoggerFactory.getLogger(SmsAsync.class);
        ListAppender<ILoggingEvent> events=new ListAppender<>();
        events.start();logger.addAppender(events);
        try (JedisPool pool=new JedisPool(){@Override public Jedis getResource(){return cache;}}) {
            new JedisUtil().setJedisPool(pool);
            flow.sendEmailCode(null,null,7L,MAIL);
            flow.sendSmsCode(null,null,7L,PHONE);
            flow.sendEmailCodeRegister(null,null,MAIL);
            flow.sendSmsCodeRegister(null,null,PHONE);
            for(String key:Arrays.asList("7:"+MAIL,"7:"+PHONE,"register:"+MAIL,"register:"+PHONE))
                assertEquals(MARKER,cache.writes.get(key));
            assertEquals(4,events.list.size());
            for(ILoggingEvent e:events.list) {
                String m=e.getFormattedMessage();
                assertFalse(m.contains(MARKER)||m.contains(PHONE)||m.contains(MAIL));
                assertNull(e.getArgumentArray());
            }
        } finally {
            logger.detachAppender(events);events.stop();
            new JedisUtil().setJedisPool(old);
        }
    }
}
