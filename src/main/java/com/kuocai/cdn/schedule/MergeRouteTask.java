package com.kuocai.cdn.schedule;

import com.kuocai.cdn.api.tencent.dns.ModifyRecordResponse;
import com.kuocai.cdn.api.tencent.dns.TencentApi;
import com.kuocai.cdn.api.tencent.dns.dto.ModifyRecordDTO;
import com.kuocai.cdn.api.tencent.dns.properties.TencentDns;
import com.kuocai.cdn.entity.CdnDomain;
import com.kuocai.cdn.enumeration.domainmerage.route.CdnOperationRoute;
import com.kuocai.cdn.service.CdnDomainService;
import com.kuocai.cdn.util.Assert;
import com.kuocai.cdn.util.MergeRouteUtil;
import com.tencentcloudapi.common.exception.TencentCloudSDKException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.List;

/**
 * @author XUEW
 * @apiNote 融合切换线路任务
 */
@Slf4j
@Component
@Profile("prod")
public class MergeRouteTask {

    @Resource
    private CdnDomainService cdnDomainService;

    /**
     * 每个小时更换线路
     */
    @Scheduled(cron = "0 0 * * * *")
    public void doChange() {
        CdnOperationRoute route = MergeRouteUtil.getCurrentRoute();
        // Empty, conflicting or unscheduled configuration must never submit an empty DNS value.
        if (route == null) {
            log.info("融合线路未配置有效的当前时段，保留原解析");
            return;
        }
        List<CdnDomain> domains = cdnDomainService.queryMergeDomains();
        if (Assert.isEmpty(domains)) return;
        String zone = TencentDns.LOCAL_DOMAIN_NAME;
        if (Assert.isEmpty(zone) || Assert.isEmpty(TencentDns.SECRET_ID) || Assert.isEmpty(TencentDns.SECRET_KEY)) {
            log.warn("融合线路缺少 DNS 配置，已保留原解析");
            return;
        }
        for (CdnDomain domain : domains) {
            if (domain == null || Assert.isEmpty(domain.getCnameHuawei()) || Assert.isEmpty(domain.getCnameVolcengine())
                    || Assert.isEmpty(domain.getCname()) || domain.getTencentDnsId() == null) continue;
            String cname = route == CdnOperationRoute.HUAWEI ? domain.getCnameHuawei() : domain.getCnameVolcengine();
            String suffix = "." + zone;
            String previous = domain.getCname();
            if (!previous.endsWith(suffix) || previous.length() == suffix.length()) continue;
            ModifyRecordDTO change = new ModifyRecordDTO();
            change.setDomain(zone).setSubDomain(previous.substring(0, previous.length() - suffix.length())).setValue(cname);
            change.setRecordId(domain.getTencentDnsId());
            try {
                ModifyRecordResponse response = TencentApi.modifyRecord(change);
                if (response == null || Assert.isEmpty(response.getRecordId())) {
                    log.warn("融合线路未收到有效的 DNS 更新回执");
                    continue;
                }
                domain.setTencentDnsId(response.getRecordId());
                cdnDomainService.save(domain);
                log.info("融合线路已切换到 {}", route.getRoute());
            } catch (TencentCloudSDKException e) {
                log.warn("融合线路更新失败，未确认切换，错误类型 {}", e.getClass().getSimpleName());
            }
        }
    }
}
