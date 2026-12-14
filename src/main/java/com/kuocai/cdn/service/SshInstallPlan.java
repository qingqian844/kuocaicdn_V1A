package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.vo.InstallationStateVo;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/** Binds operator confirmation to the resolved site and to the exact local installation resources. */
final class SshInstallPlan {
    private static final String EDGE = "5f0311275b14d39c60b6cce822c30a275a084565792733bb541c5be381aad298";
    private static final String BODY = "c17d9323d91135651914c156747000f7627991451caab59de573338dadc71b40";
    private static final String LOCK = "bb5d57250cffdfabaf58c611215711c6d620cdccc04ba48bb8e47cc70a03893a";
    private static final String GUARD = "24f5da54a18bfab762bfbf5adcacfab70b59c4d125c397ea6d9551f7f263da24";
    private final byte[] edge,body,unit,guard,script;
    final String lock,revision,control;
    SshInstallPlan(String control,byte[] edge,byte[] body,byte[] lock,byte[] unit,byte[] script,byte[] guard)
            throws BusinessException {
        this.control=canonical(control);
        if (unit==null || unit.length==0 || !GUARD.equals(hash(guard)) ||
                !EDGE.equals(hash(edge)) || !BODY.equals(hash(body)) || !LOCK.equals(hash(lock)))
            throw new BusinessException("安装文件与当前版本不匹配，请核对交付清单");
        this.edge=edge.clone(); this.body=body.clone(); this.unit=unit.clone();
        this.guard=guard.clone(); this.script=script.clone();
        this.lock=new String(lock,StandardCharsets.UTF_8);
        this.revision=hash(String.join("\n",SelfHostedNodeInstallService.CURRENT_AGENT_VERSION,EDGE,BODY,LOCK,
                hash(unit),hash(script),GUARD).getBytes(StandardCharsets.US_ASCII));
    }
    byte[] guard(){return guard.clone();}
    byte[] script(){return script.clone();}
    byte[] edge(){return edge.clone();}
    byte[] body(){return body.clone();}
    byte[] unit(){return unit.clone();}

    // Deliberately exclude all HTTP request headers, cookies and browser-provided origins.
    static String resolve(InstallationStateVo site,String configured) throws BusinessException {
        if (site==null || !InstallationStateVo.COMPLETED.equals(site.getStatus()))
            throw new BusinessException("请先完成站点初始化");
        String domain=site.getDomain();
        String origin=configured==null || configured.isEmpty()?null:canonical(configured);
        if (domain==null || domain.isEmpty()) {
            if (origin==null)throw new BusinessException("既有站点请先配置已核实的 HTTPS 控制面地址");
            return origin;
        }
        if (!Boolean.TRUE.equals(site.getDomainVerified()) || !Boolean.TRUE.equals(site.getProxyConfigured()))
            throw new BusinessException("请先核实站点域名和 HTTPS 配置");
        String verified=canonical("https://"+domain);
        if (origin!=null && !verified.equals(origin))throw new BusinessException("控制面与初始化站点不一致");
        return verified;
    }
    private static String canonical(String address) throws BusinessException {
        try {
            URI u=new URI(address);
            String host=u.getHost();
            int port=u.getPort();
            if (!"https".equals(u.getScheme()) || host==null || host.length()>253 || host.indexOf('.')<1 ||
                    host.endsWith(".") || !host.matches("[A-Za-z0-9.-]+") || u.getRawUserInfo()!=null ||
                    u.getRawQuery()!=null || u.getRawFragment()!=null || !"".equals(u.getRawPath()) ||
                    port==0 || port>65535 || !address.equals("https://"+host+(port==-1?"":":"+port)))
                throw new IllegalArgumentException();
            return "https://"+host.toLowerCase(Locale.ROOT)+(port==-1 || port==443?"":":"+port);
        } catch (Exception invalid) {
            throw new BusinessException("需要有效的 HTTPS 控制面地址，不能包含账号、路径或查询参数");
        }
    }
    static String hash(byte[] input) throws BusinessException {
        if (input==null || input.length==0 || input.length>524288)throw new BusinessException("安装材料缺失或大小异常");
        try {
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(input);
            StringBuilder out=new StringBuilder(64);
            for(byte b:digest)out.append(String.format(Locale.ROOT,"%02x",b&255));
            return out.toString();
        } catch (Exception e) {throw new BusinessException("安装材料摘要校验失败");}
    }
    private String reference(long id,String endpoint,String prior) throws BusinessException {
        if(id<=0 || endpoint==null || !endpoint.matches("[a-f0-9]{64}"))throw new BusinessException("请先核对节点身份");
        if (prior!=null && !prior.matches("[a-f0-9]{64}"))throw new BusinessException("节点凭证信息异常");
        return hash((id+"\n"+endpoint+"\n"+control+"\n"+revision+"\n"+(prior==null?"initial":"reinstall:"+prior)).getBytes(StandardCharsets.UTF_8));
    }
    JSONObject describe(long id,String endpoint,String prior) throws BusinessException {
        JSONObject details=new JSONObject(true);
        details.put("reinstall",prior!=null);
        details.put("agentVersion",SelfHostedNodeInstallService.CURRENT_AGENT_VERSION);
        details.put("controlPlane",control);
        details.put("revision",revision);
        details.put("installRef",reference(id,endpoint,prior));
        return details;
    }
    void confirm(long id,String endpoint,String prior,String supplied) throws BusinessException {
        if(!reference(id,endpoint,prior).equals(supplied))throw new BusinessException("安装计划已变化，请重新核查站点、节点和安装包");
    }
}
