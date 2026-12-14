package com.kuocai.cdn.config;

import com.kuocai.cdn.vo.*;

/**
 * @author xiaobo
 * @date 2023/4/5
 */

public class SystemConfig {

    /**
     * 网站基本配置
     */
    public static volatile WebsiteBaseConfigVo websiteBaseConfig;

    /**
     * 网站权限配置
     */
    public static volatile WebsitePermissionConfigVo websitePermissionConfig;

    /**
     * 网站用户协议
     */
    public static volatile WebsiteAgreementConfigVo websiteAgreementConfig;

    /**
     * DNS configuration for system CNAME records.
     */
    public static volatile DnsConfigVo dnsConfig;

    /**
     * Home page custom frontend code.
     */
    public static volatile WebsiteHomeCodeConfigVo websiteHomeCodeConfig;

    /**
     * Footer custom frontend code.
     */
    public static volatile WebsiteFooterCodeConfigVo websiteFooterCodeConfig;

    /**
     * SEO config.
     */
    public static volatile WebsiteSeoConfigVo websiteSeoConfig;

    /**
     * 微信扫码登录配置
     */
    public static volatile WeChatCodeConfigVo weChatCodeConfig;

    /**
     * 支付宝认证配置
     */
    public static volatile AlipayAuthenticationConfigVo alipayAuthenticationConfig;

    /**
     * 邮箱模板配置
     */
    public static volatile EmailTemplateVo emailTemplateConfig;

    /**
     * 邮箱服务配置
     */
    public static volatile EmailConfigVo emailConfig;

    /**
     * 短信模板配置
     */
    public static volatile SmsTemplateVo smsTemplateConfig;

    /**
     * 短信服务配置
     */
    public static volatile SmsConfigVo smsConfig;

    /**
     * 华为API 配置
     */
    public static volatile HuaWeiCloudApiConfigVo huaWeiCloudApiConfig;

    /**
     * 火山API 配置
     */
    public static volatile VolcanicCloudApiConfigVo volcanicCloudApiConfig;

    /**
     * 白山API 配置
     */
    public static volatile WhiteMountainCloudApiConfigVo whiteMountainCloudApiConfigVo;

    /**
     * 腾讯云API 配置
     */
    public static volatile TencentCloudApiConfigVo tencentCloudApiConfigVo;

    public static volatile TencentEdgeOneApiConfigVo tencentEdgeOneApiConfigVo;

    /**
     * CDNetworks API 配置
     */
    public static volatile CDNetworksApiConfigVo cdnetworksApiConfigVo;

    /**
     * 阿里云CDN配置
     */
    public static volatile AliyunCdnConfigVo aliyunCdnConfig;

    /**
     * 网宿CDN配置
     */
    public static volatile WangsuCdnConfigVo wangsuCdnConfig;

    /**
     * 百度CDN配置
     */
    public static volatile BaiduCdnConfigVo baiduCdnConfig;

    /**
     * 融合CDN配置
     */
    public static volatile MergeCdnApiConfigVo mergeCdnApiConfig;

    /**
     * 金山云CDN配置
     */
    public static volatile KingsoftCdnConfigVo kingsoftCdnConfig;

}

