package com.kuocai.cdn.controller.rest;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.annotation.RateLimiter;
import com.kuocai.cdn.annotation.SysLog;
import com.kuocai.cdn.api.huawei.cdn.DomainConfigureApi;
import com.kuocai.cdn.api.huawei.cdn.constant.DomainStatus;
import com.kuocai.cdn.controller.base.BaseController;
import com.kuocai.cdn.dto.resp.RespResult;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.service.CdnDomainService;
import com.kuocai.cdn.service.domain.operation.ICdnPlatformService;
import com.kuocai.cdn.service.factory.CdnPlatformFactory;
import com.kuocai.cdn.util.Assert;
import com.kuocai.cdn.vo.CertificationCreateVo;
import com.kuocai.cdn.vo.CertificationListVo;
import com.kuocai.cdn.vo.DomainHttpsSettingVo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Scope;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 域名Https配置(CdnDomainHttpsController)控制器
 *
 * @author XUEW
 * @since 2023-02-26 23:30:24
 */
@Slf4j
@RestController
@RequestMapping(value = "CdnDomainHttps")
@Scope(value = "session")
public class CdnDomainHttpsController extends BaseController {
    @Autowired private com.kuocai.cdn.plugin.adapter.ProviderCertificateOwner providerCertificates;

    @Autowired
    private CdnDomainService cdnDomainService;

    /**
     * Https配置和TLS版本配置和HTTP/2配置和OCSP Stapling配置
     *
     * @return {@code RespResult}
     */
    @RateLimiter
    @PostMapping("httpsConfiguration")
    @SysLog(module = "站点管理", describe = "Https配置")
    public RespResult httpsConfiguration(@RequestBody com.kuocai.cdn.plugin.adapter.ProviderHttpsRequest config) {
        try{
        if (Assert.isEmpty(config.getDoMainId()) || Assert.isEmpty(config.getHttps())) {
            return RespResult.fail("参数错误");
        }
        // 查询对应的加速域名
        CdnDomain cdnDomain = cdnDomainService.queryById(config.getDoMainId());
        if (Assert.isEmpty(cdnDomain)) {
            return RespResult.fail("没有对应的加速域名");
        }
        RespResult accessResult = checkDomainAccess(cdnDomain);
        if (accessResult != null) {
            return accessResult;
        }
        try {
            ICdnPlatformService iCdnPlatformService = CdnPlatformFactory.getCdnPlatform(cdnDomain.getRoute());
            providerCertificates.prepare(loginUserId,cdnDomain,config);
            iCdnPlatformService.httpsConfiguration(cdnDomain, config);
        } catch (Exception e) {
            return RespResult.fail(e.getMessage());
        }
        // 修改本地加速域名状态为配置中
        cdnDomain.setDomainStatus(DomainStatus.CONFIGURING);
        cdnDomainService.save(cdnDomain);
        return RespResult.success("配置正在部署中，大约需要5分钟的时间完成部署，请稍后。");

        }finally{try{providerCertificates.closeSelection(config);}finally{redactCertificateRequest(config);}}
    }

    /**
     * Https配置和TLS版本配置和HTTP/2配置和OCSP Stapling配置
     *
     * @return {@code RespResult}
     */
    @RateLimiter
    @PostMapping("httpsConfigurationOther")
    @SysLog(module = "站点管理", describe = "TLS版本配置和HTTP/2配置和OCSP Stapling配置")
    public RespResult httpsConfigurationOther(@RequestBody DomainHttpsSettingVo config) {
        try{
        if (Assert.isEmpty(config.getDoMainId()) || Assert.isEmpty(config.getHttps())) {
            return RespResult.fail("参数错误");
        }
        // 查询对应的加速域名
        CdnDomain cdnDomain = cdnDomainService.queryById(config.getDoMainId());
        if (Assert.isEmpty(cdnDomain)) {
            return RespResult.fail("没有对应的加速域名");
        }
        RespResult accessResult = checkDomainAccess(cdnDomain);
        if (accessResult != null) {
            return accessResult;
        }
        try {
            ICdnPlatformService iCdnPlatformService = CdnPlatformFactory.getCdnPlatform(cdnDomain.getRoute());
            iCdnPlatformService.httpsConfigurationOther(cdnDomain, config);
        } catch (Exception e) {
            return RespResult.fail(e.getMessage());
        }
        // 修改本地加速域名状态为配置中
        cdnDomain.setDomainStatus(DomainStatus.CONFIGURING);
        cdnDomainService.save(cdnDomain);
        return RespResult.success("配置正在部署中，大约需要5分钟的时间完成部署，请稍后。");

        }finally{redactCertificateRequest(config);}
    }


    /**
     * 强制跳转
     *
     * @return {@code RespResult}
     */
    @RateLimiter
    @PostMapping("forcedToJump")
    @SysLog(module = "站点管理", describe = "强制跳转")
    public RespResult forcedToJump(@RequestBody DomainHttpsSettingVo config) {
        try{
        if (Assert.isEmpty(config.getDoMainId()) || Assert.isEmpty(config.getForceRedirect())) {
            return RespResult.fail("参数错误");
        }
        // 查询对应的加速域名
        CdnDomain cdnDomain = cdnDomainService.queryById(config.getDoMainId());
        if (Assert.isEmpty(cdnDomain)) {
            return RespResult.fail("没有对应的加速域名");
        }
        RespResult accessResult = checkDomainAccess(cdnDomain);
        if (accessResult != null) {
            return accessResult;
        }
        try {
            ICdnPlatformService iCdnPlatformService = CdnPlatformFactory.getCdnPlatform(cdnDomain.getRoute());
            String redirectCode = null;
            if (config.getForceRedirect() != null && "on".equals(config.getForceRedirect().getStatus())) {
                redirectCode = String.valueOf(config.getForceRedirect().getRedirect_code());
                // 如果redirectCode为空或null，设置默认值302
                if (redirectCode == null || "null".equals(redirectCode) || redirectCode.isEmpty()) {
                    redirectCode = "302";
                }
                log.info("强制跳转配置: status={}, redirectCode={}", 
                         config.getForceRedirect().getStatus(), redirectCode);
            }
            iCdnPlatformService.forcedToJump(cdnDomain, config, redirectCode);
        } catch (Exception e) {
            log.error("强制跳转配置失败: {}", e.getMessage(), e);
            return RespResult.fail(e.getMessage());
        }
        // 修改本地加速域名状态为配置中
        cdnDomain.setDomainStatus(DomainStatus.CONFIGURING);
        cdnDomainService.save(cdnDomain);
        return RespResult.success("配置正在部署中，大约需要5分钟的时间完成部署，请稍后。");

        }finally{redactCertificateRequest(config);}
    }

    /**
     * 新增配置证书
     *
     * @return {@code RespResult}
     */
    @RateLimiter
    @PostMapping("certificateNewConfiguration")
    @SysLog(module = "站点管理", describe = "新增配置证书")
    public RespResult certificateNewConfiguration(@RequestBody CertificationCreateVo paramVo) {
        try{
        if (Assert.isEmpty(paramVo.getDomainMultiCertificates()) || Assert.isEmpty(paramVo.getDomainMultiCertificates().getDomain_name())) {
            return RespResult.fail("参数错误");
        }
        List<String> domainNames = Arrays.stream(paramVo.getDomainMultiCertificates().getDomain_name().split(","))
                .map(String::trim)
                .filter(domainName -> !domainName.isEmpty())
                .collect(Collectors.toList());
        RespResult accessResult = checkDomainNameAccess(domainNames);
        if (accessResult != null) {
            return accessResult;
        }
        try {
            if(domainNames.size()>50)return RespResult.fail("一次最多配置50个域名");
            java.util.List<String> legacyNames=new java.util.ArrayList<>();
            for(String name:domainNames){CdnDomain d=cdnDomainService.queryByDomainName(name);if(d==null)return RespResult.fail("域名不存在");if(providerCertificates.managedRoute(d)==null){legacyNames.add(name);continue;}
                com.kuocai.cdn.api.huawei.cdn.dto.UpdateDomainMultiCertificatesRequestBodyContentDTO h=paramVo.getDomainMultiCertificates();com.kuocai.cdn.plugin.adapter.ProviderHttpsRequest safe=new com.kuocai.cdn.plugin.adapter.ProviderHttpsRequest();safe.setDoMainId(d.getId());safe.setHttps(com.kuocai.cdn.api.huawei.cdn.dto.HttpPutBodyDTO.builder().https_status(Integer.valueOf(1).equals(h.getHttps_switch())?"on":"off").certificate_name(h.getCert_name()).certificate_value(h.getCertificate()).private_key(h.getPrivate_key()).certificate_source(0).http2_status(Integer.valueOf(1).equals(h.getHttp2())?"on":"off").build());applyCertificate(d,safe);ICdnPlatformService owner=CdnPlatformFactory.getCdnPlatform(d.getRoute());
                if(h.getForce_redirect_config()!=null){JSONObject redirect=(JSONObject)com.alibaba.fastjson.JSON.toJSON(h.getForce_redirect_config());safe.setForceRedirect(com.kuocai.cdn.api.huawei.cdn.dto.ForceRedirectConfigDTO.builder().status(redirect.getIntValue("switch")==1?"on":"off").type(redirect.getString("redirect_type")).redirect_code(302).build());owner.forcedToJump(d,safe,"302");}}
            if(!legacyNames.isEmpty()){com.kuocai.cdn.api.huawei.cdn.dto.UpdateDomainMultiCertificatesRequestBodyContentDTO legacy=com.alibaba.fastjson.JSON.parseObject(com.alibaba.fastjson.JSON.toJSONString(paramVo.getDomainMultiCertificates()),com.kuocai.cdn.api.huawei.cdn.dto.UpdateDomainMultiCertificatesRequestBodyContentDTO.class);legacy.setDomain_name(String.join(",",legacyNames));DomainConfigureApi.updateConfigHttpsInfo(legacy);}
        } catch (Exception e) {
            return RespResult.fail(e.getMessage());
        }
        return RespResult.success("配置正在部署中，大约需要5分钟的时间完成部署，请稍后。");

        }finally{redactCertificateRequest(paramVo);}
    }

    /**
     * 修改配置证书
     *
     * @return {@code RespResult}
     */
    @RateLimiter
    @RequestMapping(value = "modifyCertificate", method = {RequestMethod.POST, RequestMethod.PUT})
    @SysLog(module = "站点管理", describe = "修改配置证书")
    public RespResult modifyCertificate(@RequestBody CertificationListVo paramVo) {
        try{
        if (Assert.isEmpty(paramVo.getHttps()) || Assert.isEmpty(paramVo.getDomainId())) {
            return RespResult.fail("参数错误");
        }
        CdnDomain cdnDomain = cdnDomainService.queryByDomainId(paramVo.getDomainId()).orElse(null);
        RespResult accessResult = checkDomainAccess(cdnDomain);
        if (accessResult != null) {
            return accessResult;
        }
        try {
            if(providerCertificates.managedRoute(cdnDomain)!=null){com.kuocai.cdn.api.huawei.cdn.dto.HttpInfoRequestBodyDTO h=paramVo.getHttps();com.kuocai.cdn.plugin.adapter.ProviderHttpsRequest safe=new com.kuocai.cdn.plugin.adapter.ProviderHttpsRequest();safe.setDoMainId(cdnDomain.getId());safe.setHttps(com.kuocai.cdn.api.huawei.cdn.dto.HttpPutBodyDTO.builder().https_status(Integer.valueOf(1).equals(h.getHttps_status())?"on":"off").certificate_name(h.getCert_name()).certificate_value(h.getCertificate()).private_key(h.getPrivate_key()).certificate_source(0).http2_status(Integer.valueOf(1).equals(h.getHttp2())?"on":"off").build());applyCertificate(cdnDomain,safe);}
            else DomainConfigureApi.updateHttpsInfo(paramVo.getDomainId(), paramVo.getHttps());
        } catch (Exception e) {
            return RespResult.fail(e.getMessage());
        }
        return RespResult.success("配置正在部署中，大约需要5分钟的时间完成部署，请稍后。");

        }finally{redactCertificateRequest(paramVo);}
    }

    /**
     * 查询HTTPS证书关联域名接口
     *
     * @return {@code RespResult}
     */
    @RateLimiter
    @PostMapping("certificateAssociatedDomainName")
    @SysLog(module = "站点管理", describe = "查询HTTPS证书关联域名接口")
    public RespResult certificateAssociatedDomainName(@RequestBody CertificationCreateVo paramVo) {
        try{
        if (Assert.isEmpty(paramVo.getCertificateDomainName())) {
            return RespResult.fail("参数错误");
        }
        try {
            JSONObject jsonObject = DomainConfigureApi.certificateAssociatedDomainName(paramVo.getCertificateDomainName());
            return RespResult.success("查询成功", jsonObject);
        } catch (Exception e) {
            return RespResult.fail(e.getMessage());
        }

        }finally{redactCertificateRequest(paramVo);}
    }

    private com.kuocai.cdn.plugin.adapter.ProviderHttpsRequest preparedCertificate(CdnDomain d,com.kuocai.cdn.api.huawei.cdn.dto.HttpPutBodyDTO h){com.kuocai.cdn.plugin.adapter.ProviderHttpsRequest request=new com.kuocai.cdn.plugin.adapter.ProviderHttpsRequest();request.setDoMainId(d.getId());request.setHttps(h);return request;}
    private static void redactCertificateRequest(Object value){if(value==null)return;Object secret=null;if(value instanceof DomainHttpsSettingVo)secret=((DomainHttpsSettingVo)value).getHttps();else if(value instanceof CertificationListVo)secret=((CertificationListVo)value).getHttps();else if(value instanceof CertificationCreateVo){CertificationCreateVo v=(CertificationCreateVo)value;secret=v.getDomainMultiCertificates();if(v.getCertificateDomainName()!=null)v.getCertificateDomainName().setCertificate(null);}if(secret==null)return;for(String setter:java.util.Arrays.asList("setCertificate_value","setCertificate","setPrivate_key"))try{secret.getClass().getMethod(setter,String.class).invoke(secret,new Object[]{null});}catch(ReflectiveOperationException absent){/* finite legacy DTO aliases */}}
    private void applyCertificate(CdnDomain d,com.kuocai.cdn.plugin.adapter.ProviderHttpsRequest request) throws com.kuocai.cdn.exception.BusinessException {try{providerCertificates.prepare(loginUserId,d,request);CdnPlatformFactory.getCdnPlatform(d.getRoute()).httpsConfiguration(d,request);}finally{try{providerCertificates.closeSelection(request);}finally{redactCertificateRequest(request);}}}
}
