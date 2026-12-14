package com.kuocai.cdn.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.metadata.*;
import com.kuocai.cdn.dao.SelfHostedNodeDao;
import com.kuocai.cdn.entity.SelfHostedNode;
import java.math.BigDecimal;
import java.util.*;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

final class ApplyResultTxFixture {
 final JdbcDataSource source;final JdbcTemplate db;final SqlSessionTemplate sessions;final DataSourceTransactionManager manager;final SelfHostedNodeDao dao;
 ApplyResultTxFixture() { this(null); }
 ApplyResultTxFixture(org.apache.ibatis.plugin.Interceptor interceptor) {
  source=new JdbcDataSource();source.setURL("jdbc:h2:mem:apply_"+UUID.randomUUID().toString().replace("-","")+";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");db=new JdbcTemplate(source);
  MybatisConfiguration conf=new MybatisConfiguration();conf.setMapUnderscoreToCamelCase(true);
  conf.setEnvironment(new Environment("test",new SpringManagedTransactionFactory(),source));if(interceptor!=null)conf.addInterceptor(interceptor);conf.addMapper(SelfHostedNodeDao.class);
  TableInfo info=TableInfoHelper.getTableInfo(SelfHostedNode.class);if(info==null)throw new AssertionError("metadata");
  StringBuilder ddl=new StringBuilder("CREATE TABLE self_hosted_node(id BIGINT PRIMARY KEY");
  for(TableFieldInfo f:info.getFieldList()){Class<?> t=f.getPropertyType();String type=t==String.class?"VARCHAR(4096)":t==Long.class?"BIGINT":t==Integer.class?"INTEGER":t==Date.class?"TIMESTAMP":t==BigDecimal.class?"DECIMAL(20,4)":null;if(type==null)throw new AssertionError("unknown entity field");ddl.append(',').append(f.getColumn()).append(' ').append(type);}
  db.execute(ddl.append(')').toString());SqlSessionFactory factory=new MybatisSqlSessionFactoryBuilder().build(conf);sessions=new SqlSessionTemplate(factory);manager=new DataSourceTransactionManager(source);dao=sessions.getMapper(SelfHostedNodeDao.class);
 }
 void insert(SelfHostedNode n) {
  if(n.getAgentTokenHash()==null)n.setAgentTokenHash("synthetic-agent-hash");
  db.update("INSERT INTO self_hosted_node(id,enabled,status,agent_token_hash,agent_version,desired_config_version,applied_config_version,last_error,cache_storage_key,cache_storage_writer,cache_local_fallback) VALUES(?,?,?,?,?,?,?,?,?,?,?)",n.getId(),n.getEnabled(),n.getStatus(),n.getAgentTokenHash(),n.getAgentVersion(),n.getDesiredConfigVersion(),n.getAppliedConfigVersion(),n.getLastError(),n.getCacheStorageKey(),n.getCacheStorageWriter(),n.getCacheLocalFallback());
 }
 void wire(SelfHostedCdnService service){service.setApplyResultTransaction(db,sessions,manager);}
 static ApplyResultTxFixture attach(SelfHostedCdnService service,SelfHostedNode node){ApplyResultTxFixture f=new ApplyResultTxFixture();f.insert(node);f.wire(service);return f;}
}
