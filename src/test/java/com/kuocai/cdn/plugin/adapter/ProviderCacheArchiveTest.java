package com.kuocai.cdn.plugin.adapter;

import com.alibaba.fastjson.*;
import com.kuocai.cdn.entity.CacheTask;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ProviderCacheArchiveTest {
    JdbcTemplate jdbc;ProviderCacheArchive archive;CacheTask task;final String route="plugin:archive.cdn:primary";
    @BeforeEach void setup(){DriverManagerDataSource ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");ds.setDriverClassName("org.h2.Driver");jdbc=new JdbcTemplate(ds);ProviderBindingStore store=new ProviderBindingStore(jdbc,new MockEnvironment());store.createSchema();jdbc.execute("CREATE TABLE cache_task(id BIGINT PRIMARY KEY,user_id BIGINT,task_id VARCHAR(256),cdn_supplier VARCHAR(64))");jdbc.update("INSERT INTO cache_task(id,user_id,task_id,cdn_supplier) VALUES(1,9,'remote-task',?)",route);jdbc.update("INSERT INTO kc_plugin_provider_cache_anchor(route_id,task_id,domain_id,user_id,urls_json) VALUES(?,'remote-task',7,9,?)",route,"[\"https://cdn.example/a\",\"https://cdn.example/b\"]");archive=new ProviderCacheArchive(store,new DataSourceTransactionManager(ds));task=CacheTask.builder().id(1L).userId(9L).taskId("remote-task").cdnSupplier(route).build();}
    JSONObject result(String... states){JSONArray items=new JSONArray();for(int i=0;i<states.length;i++){JSONObject item=new JSONObject();item.put("url","https://cdn.example/"+(i==0?"a":"b"));item.put("status",states[i]);item.put("progress","completed".equals(states[i])?100:0);items.add(item);}JSONObject result=new JSONObject();result.put("tasks",items);return result;}
    @Test void onlyExactTerminalUrlSetIsArchivedAndFailureHistoryIsRetained(){archive.record(route,task,result("completed"));assertNull(archive.read(route,task));archive.record(route,task,result("completed","processing"));assertNull(archive.read(route,task));archive.record(route,task,result("completed","failed"));assertEquals(2,archive.read(route,task).getJSONArray("tasks").size());assertEquals("failed",jdbc.queryForObject("SELECT archive_state FROM kc_plugin_provider_cache_anchor",String.class));assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM cache_task",Integer.class));}
    @Test void duplicatedForeignOrFakeCompletedRowsCannotReleaseReferences(){JSONObject duplicate=result("completed","completed");duplicate.getJSONArray("tasks").getJSONObject(1).put("url","https://cdn.example/a");assertThrows(IllegalArgumentException.class,()->archive.record(route,task,duplicate));JSONObject foreign=result("completed","completed");foreign.getJSONArray("tasks").getJSONObject(1).put("url","https://other.example/b");assertThrows(IllegalArgumentException.class,()->archive.record(route,task,foreign));JSONObject fake=result("completed","completed");fake.getJSONArray("tasks").getJSONObject(1).put("progress",99);assertThrows(IllegalArgumentException.class,()->archive.record(route,task,fake));assertNull(archive.read(route,task));}
    @Test void currentNativeOwnershipAndSnapshotDigestAreChecked(){archive.record(route,task,result("completed","completed"));task.setUserId(10L);assertThrows(IllegalArgumentException.class,()->archive.read(route,task));task.setUserId(9L);jdbc.update("UPDATE cache_task SET user_id=10 WHERE id=1");assertThrows(IllegalArgumentException.class,()->archive.read(route,task));jdbc.update("UPDATE cache_task SET user_id=9 WHERE id=1");jdbc.update("UPDATE kc_plugin_provider_cache_anchor SET archive_json='{}'");assertThrows(IllegalArgumentException.class,()->archive.read(route,task));}
}
