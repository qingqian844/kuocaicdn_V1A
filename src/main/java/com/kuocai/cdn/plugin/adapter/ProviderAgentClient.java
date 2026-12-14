package com.kuocai.cdn.plugin.adapter;
import com.alibaba.fastjson.JSONObject;
import java.util.List;
public interface ProviderAgentClient {
    List<ResolvedRoute> registrations();
    JSONObject invoke(JSONObject request);
}
