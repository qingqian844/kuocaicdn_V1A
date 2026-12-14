package com.kuocai.cdn.component;

import cn.hutool.core.collection.ListUtil;
import cn.hutool.core.util.RandomUtil;
import com.github.qcloudsms.SmsSingleSender;
import com.github.qcloudsms.SmsSingleSenderResult;
import com.github.qcloudsms.httpclient.HTTPException;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.util.Assert;
import com.kuocai.cdn.util.RuntimeConfigUtils;
import com.kuocai.cdn.vo.SmsConfigVo;
import com.kuocai.cdn.vo.SmsTemplateVo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 短信服务
 * 1797034 找回密码
 * 1536915 通用验证码
 *
 * @author XUEW
 * @date 下午8:59 2023/2/12
 */
@Slf4j
@Component
public class SmsClient {

    public static Integer smsAppId = Integer.valueOf(RuntimeConfigUtils.optional("sms.app-id", "SMS_APP_ID", "0"));

    public static String smsAppKey = RuntimeConfigUtils.optional("sms.app-key", "SMS_APP_KEY", "");

    public static String smsSign = RuntimeConfigUtils.optional("sms.sign", "SMS_SIGN", "");

    public static Integer smsValidMin = 5;

    /**
     * 发送短信验证码
     *
     * @param phone      手机号
     * @param verifyCode 验证码
     * @return 验证码
     */
    public String sendCode(SmsConfigVo smsConfig, SmsTemplateVo smsTemplateConfig, String phone, String verifyCode) throws HTTPException, IOException, BusinessException {
        // 生成随机验证码
        if (smsTemplateConfig == null || smsTemplateConfig.getNotifyTemplateTitle() == null
                || smsTemplateConfig.getNotifyTemplateTitle() <= 0) {
            throw new BusinessException("短信服务尚未配置");
        }
        if (Assert.isEmpty(verifyCode)) {
            // 生成随机验证码
            verifyCode = RandomUtil.randomNumbers(4);
        }
        if (sendSms(smsConfig, smsTemplateConfig.getNotifyTemplateTitle(), phone, verifyCode, String.valueOf(smsValidMin))) {
            return verifyCode;
        } else {
            throw new BusinessException("验证码发送失败，请稍后再试");
        }
    }

    /**
     * 发送短信密码
     *
     * @return 验证码
     */
    public void sendSmsPassword(SmsConfigVo smsConfig, SmsTemplateVo smsTemplateConfig, String targetPhone, String password) throws BusinessException, HTTPException, IOException {
        throw new BusinessException("Plaintext password delivery is disabled");
    }

    /**
     * 发送短信
     *
     * @param templateId  模板ID
     * @param targetPhone 目标手机号
     * @param params      参数
     * @return 是否成功
     */
    public Boolean sendSms(SmsConfigVo smsConfig, Integer templateId, String targetPhone, String... params) throws HTTPException, IOException, BusinessException {
        if (smsConfig == null || smsConfig.empty() || smsConfig.getSdkAppId() <= 0
                || templateId == null || templateId <= 0) {
            throw new BusinessException("短信服务尚未配置");
        }
        try {
            SmsSingleSender sender = new SmsSingleSender(smsConfig.getSdkAppId(), smsConfig.getSecretKey());
            SmsSingleSenderResult result = sender.sendWithParam("86", targetPhone, templateId,
                    ListUtil.toList(params), smsConfig.getSmsSign(), "", "");
            if (result != null && result.result == 0) {
                log.info("短信服务已接受请求");
                return true;
            }
        } catch (Exception ignored) {
            // Provider exceptions can contain the request body, receiver and verification code.
        }
        log.warn("短信服务未确认发送成功");
        throw new BusinessException("短信发送失败，请稍后再试");
    }
}
