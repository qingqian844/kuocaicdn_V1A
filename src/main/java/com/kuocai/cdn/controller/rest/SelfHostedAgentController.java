package com.kuocai.cdn.controller.rest;

import com.kuocai.cdn.dto.SelfHostedApplyResultRequest;
import com.kuocai.cdn.dto.SelfHostedHeartbeatRequest;
import com.kuocai.cdn.dto.SelfHostedCacheResultRequest;
import com.kuocai.cdn.dto.SelfHostedStatisticsBatchRequest;
import com.kuocai.cdn.dto.resp.RespResult;
import com.kuocai.cdn.entity.SelfHostedNode;
import com.kuocai.cdn.exception.BusinessException;
import com.kuocai.cdn.service.SelfHostedCdnService;
import com.kuocai.cdn.service.SelfHostedDomainStatisticsStorageService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("api/self-hosted/agent")
public class SelfHostedAgentController {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.kuocai.cdn.service.SelfHostedBodyIoStore bodyIoStore;
    private final SelfHostedCdnService selfHostedCdnService;
    private final SelfHostedDomainStatisticsStorageService statisticsStorageService;

    public SelfHostedAgentController(SelfHostedCdnService selfHostedCdnService,
                                     SelfHostedDomainStatisticsStorageService statisticsStorageService) {
        this.selfHostedCdnService = selfHostedCdnService;
        this.statisticsStorageService = statisticsStorageService;
    }

    @PostMapping("body-io")
    public RespResult bodyIo(@RequestHeader("X-Kuocai-Node-Id") Long nodeId,
                             @RequestHeader("Authorization") String authorization,
                             @RequestBody String body) {
        try {
            SelfHostedNode node=selfHostedCdnService.authenticate(nodeId,authorization);
            if(bodyIoStore==null)return RespResult.fail("真实 I/O 来源仓库未就绪");
            return RespResult.success("ok",bodyIoStore.ingest(node,body));
        } catch(BusinessException | RuntimeException unconfirmed) {
            return RespResult.fail("真实 I/O 批次未获持久确认");
        }
    }

    @PostMapping("statistics")
    public RespResult statistics(@RequestHeader("X-Kuocai-Node-Id") Long nodeId,
                                 @RequestHeader("Authorization") String authorization,
                                 @RequestBody SelfHostedStatisticsBatchRequest request) {
        try {
            SelfHostedNode node = selfHostedCdnService.authenticate(nodeId, authorization);
            boolean stored = statisticsStorageService.ingest(node.getId(), request);
            if(Integer.valueOf(2).equals(request.getUriProtocol())){com.alibaba.fastjson.JSONObject ack=new com.alibaba.fastjson.JSONObject();ack.put("uriProtocol",2);ack.put("batchId",request.getBatchId());ack.put("stored",stored);return RespResult.success(stored ? "ok" : "duplicate",ack);}
            return RespResult.success(stored ? "ok" : "duplicate");
        } catch (BusinessException | IllegalArgumentException e) {
            return RespResult.fail("统计批次未获确认");
        }
    }

    @PostMapping("heartbeat")
    public RespResult heartbeat(@RequestHeader("X-Kuocai-Node-Id") Long nodeId,
                                @RequestHeader("Authorization") String authorization,
                                @RequestBody SelfHostedHeartbeatRequest request) {
        try {
            SelfHostedNode node = selfHostedCdnService.authenticate(nodeId, authorization);
            return RespResult.success("ok", selfHostedCdnService.heartbeat(node, request));
        } catch (BusinessException | SelfHostedCdnService.HeartbeatRejected e) {
            return RespResult.fail(e.getMessage());
        }
    }

    @GetMapping("config")
    public RespResult config(@RequestHeader("X-Kuocai-Node-Id") Long nodeId,
                             @RequestHeader("Authorization") String authorization) {
        try {
            SelfHostedNode node = selfHostedCdnService.authenticate(nodeId, authorization);
            return RespResult.success("ok", selfHostedCdnService.desiredConfig(node));
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }

    @PostMapping("apply-result")
    public RespResult applyResult(@RequestHeader("X-Kuocai-Node-Id") Long nodeId,
                                  @RequestHeader("Authorization") String authorization,
                                  @RequestBody SelfHostedApplyResultRequest request) {
        try {
            SelfHostedNode node = selfHostedCdnService.authenticate(nodeId, authorization);
            selfHostedCdnService.applyResult(node, request);
            return RespResult.success("ok");
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }

    @PostMapping("cache-result")
    public RespResult cacheResult(@RequestHeader("X-Kuocai-Node-Id") Long nodeId,
                                  @RequestHeader("Authorization") String authorization,
                                  @RequestBody SelfHostedCacheResultRequest request) {
        try {
            SelfHostedNode node = selfHostedCdnService.authenticate(nodeId, authorization);
            selfHostedCdnService.cacheResult(node, request);
            return RespResult.success("ok");
        } catch (BusinessException e) {
            return RespResult.fail(e.getMessage());
        }
    }
}
