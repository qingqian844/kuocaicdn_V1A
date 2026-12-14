package com.kuocai.cdn.plugin.adapter;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.kuocai.cdn.dao.SelfHostedNodeGroupDao;
import com.kuocai.cdn.entity.*;
import com.kuocai.cdn.service.SelfHostedCdnService;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import java.lang.reflect.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real native config/group/domain rows and private original-owner metadata; no DNS transport or cleanup ACK. */
class SelfHostedDnsOwnershipTest {
    SelfHostedSourceLifecycleTest fixture;CdnDomain domain;SelfHostedDomainConfig config;
    @BeforeEach void setup()throws Exception{
        fixture=new SelfHostedSourceLifecycleTest();fixture.setup();domain=fixture.domain("dns-owner.example.com");
        com.kuocai.cdn.service.NativeResourceGenerationService.Creation birth=fixture.reserve(domain);fixture.f.dao.insert(domain);config=fixture.create(domain,birth);
        List<String> columns=new ArrayList<>();for(Field field:SelfHostedNodeGroup.class.getDeclaredFields()){TableField annotation=field.getAnnotation(TableField.class);if(Modifier.isStatic(field.getModifiers())||(annotation!=null&&!annotation.exist()))continue;String name=field.getName().replaceAll("([a-z0-9])([A-Z])","$1_$2").toLowerCase(Locale.ROOT);columns.add(name+" "+("id".equals(name)?"BIGINT PRIMARY KEY":field.getType()==Long.class?"BIGINT":field.getType()==Integer.class?"INTEGER":field.getType()==Date.class?"TIMESTAMP":"VARCHAR(16384)"));}
        fixture.f.jdbc.execute("CREATE TABLE self_hosted_node_group("+String.join(",",columns)+")");
        MybatisConfiguration configuration=new MybatisConfiguration();configuration.setMapUnderscoreToCamelCase(true);configuration.addMapper(SelfHostedNodeGroupDao.class);MybatisSqlSessionFactoryBean mapper=new MybatisSqlSessionFactoryBean();mapper.setDataSource(fixture.f.jdbc.getDataSource());mapper.setConfiguration(configuration);SelfHostedNodeGroupDao groups=new SqlSessionTemplate(mapper.getObject()).getMapper(SelfHostedNodeGroupDao.class);
        groups.insert(SelfHostedNodeGroup.builder().id(5L).groupName("fixture-owned").coverage("mainland").status("enabled").build());ReflectionTestUtils.setField(fixture.service,"groupDao",groups);
    }
    @AfterEach void stop(){if(fixture!=null)fixture.stop();}
    SelfHostedCdnService.DnsCleanupOwnership describe(){return fixture.f.tx.execute(status->fixture.service.describeDnsCleanupOwnership(config.getId(),domain.getId()));}
    @Test void nullRecordDoesNotMintManualAndProjectionRequiresOriginalTransactionAndExactPhysical(){
        assertThrows(IllegalStateException.class,()->fixture.service.describeDnsCleanupOwnership(config.getId(),domain.getId()));
        SelfHostedCdnService.DnsCleanupOwnership proof=describe();assertEquals(SelfHostedCdnService.DnsCleanupKind.TENCENT_MANAGED,proof.getKind());assertEquals(config.getId(),proof.getConfigIdForLookup());assertEquals(domain.getId(),proof.getPhysicalDomainIdForLookup());
        assertThrows(IllegalStateException.class,()->fixture.f.tx.execute(status->fixture.service.describeDnsCleanupOwnership(config.getId(),domain.getId()+1)));
        assertEquals(0,SelfHostedCdnService.DnsCleanupOwnership.class.getConstructors().length,"no public mint constructor");
        int sourceConstructors=0;
        for(Constructor<?> constructor:SelfHostedCdnService.DnsCleanupOwnership.class.getDeclaredConstructors()){
            if(constructor.isSynthetic()){
                // Java 8 bytecode emits a non-public access bridge for the enclosing owner factory.
                assertFalse(Modifier.isPublic(constructor.getModifiers())||Modifier.isProtected(constructor.getModifiers()));
            }else{sourceConstructors++;assertTrue(Modifier.isPrivate(constructor.getModifiers()));}
        }
        assertEquals(1,sourceConstructors,"the real constructor remains private; do not pass vacuously");
    }
    @Test void immutableSnapshotRechecksActualOriginalRowsAndParentOwner(){
        SelfHostedCdnService.DnsCleanupOwnership proof=describe();String digest=proof.getSnapshotDigest();JSONObject copy=proof.snapshot();copy.put("cname","caller-controlled");assertEquals(digest,proof.getSnapshotDigest());assertNotEquals("caller-controlled",proof.snapshot().getString("cname"));
        fixture.f.tx.execute(status->{proof.requireCurrent();return null;});
        fixture.f.jdbc.update("UPDATE cdn_domain SET cname='changed.example.com' WHERE id=?",domain.getId());assertThrows(IllegalStateException.class,()->fixture.f.tx.execute(status->{proof.requireCurrent();return null;}));
        fixture.f.jdbc.update("UPDATE cdn_domain SET user_id=10 WHERE id=?",domain.getId());assertThrows(IllegalStateException.class,this::describe);
    }

    @Test @Timeout(20) void typedOwnershipKeepsSnapshotParentAfterCanonicalRemapWithoutLockingNewParent()throws Exception{
        SelfHostedCdnService.DnsCleanupOwnership ownership=describe();assertEquals(domain.getId(),ownership.snapshot().getLong("parentId"));
        assertTrue(fixture.generations.requireNativeIdentity(domain.getId()).proven());
        assertEquals(0,fixture.f.jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='KC_NATIVE_SOURCE_SCOPE'",Integer.class),"default-off metadata must not require a physical source scope");
        CdnDomain nextParent=fixture.domain(domain.getDomainName());nextParent.setRoute("multi_cdn");fixture.f.dao.insert(nextParent);
        CdnDomainRouteBinding child=CdnDomainRouteBinding.builder().id(901L).domainId(nextParent.getId()).userId(domain.getUserId()).domainName(domain.getDomainName()).route(domain.getRoute()).localDomainId(domain.getId()).upstreamDomainId(domain.getDomainId()).status("active").build();
        fixture.f.tx.execute(status->{fixture.generations.lockConsolidation(nextParent);fixture.generations.bindConsolidated(nextParent,Collections.singletonList(child));return null;});
        assertEquals(nextParent.getId(),fixture.generations.currentParentForNativeConfig(config.getId()));
        java.util.concurrent.CountDownLatch newParentLocked=new java.util.concurrent.CountDownLatch(1),releaseNewParent=new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool=java.util.concurrent.Executors.newFixedThreadPool(2);java.util.concurrent.Future<?> holder=null;
        try{
            holder=pool.submit(()->fixture.f.tx.execute(status->{fixture.f.jdbc.queryForMap("SELECT * FROM cdn_domain WHERE id=? FOR UPDATE",nextParent.getId());newParentLocked.countDown();try{if(!releaseNewParent.await(10,java.util.concurrent.TimeUnit.SECONDS))throw new IllegalStateException("fixture new-parent release timeout");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}return null;}));
            assertTrue(newParentLocked.await(5,java.util.concurrent.TimeUnit.SECONDS));
            java.util.concurrent.Future<String> rejected=pool.submit(()->{
                org.springframework.transaction.support.TransactionTemplate current=new org.springframework.transaction.support.TransactionTemplate(fixture.f.transactionManager);current.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
                return current.execute(status->{
                    fixture.f.jdbc.execute("SET LOCK_TIMEOUT 10000");
                    assertEquals(java.sql.Connection.TRANSACTION_REPEATABLE_READ,fixture.f.jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Integer>)(connection->connection.getTransactionIsolation())));
                    IllegalStateException fixed=assertThrows(IllegalStateException.class,ownership::requireCurrent);assertEquals("NATIVE_SOURCE_CURRENT_PARENT_CHANGED",fixed.getMessage());
                    IllegalStateException direct=assertThrows(IllegalStateException.class,()->fixture.service.describeDnsCleanupOwnership(config.getId(),domain.getId(),domain.getId()));assertEquals("NATIVE_SOURCE_CURRENT_PARENT_CHANGED",direct.getMessage());
                    status.setRollbackOnly();return fixed.getMessage();
                });
            });
            assertEquals("NATIVE_SOURCE_CURRENT_PARENT_CHANGED",rejected.get(2,java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(holder.isDone(),"Pnew remains locked: rejection must not wait for or switch to it");
            assertEquals(0,fixture.f.dnsCreates.get());assertEquals(0,fixture.f.dnsDeletes.get());
            assertEquals(1,fixture.f.jdbc.queryForObject("SELECT COUNT(*) FROM self_hosted_domain_config",Integer.class));assertEquals(domain.getId(),fixture.configs.selectById(config.getId()).getCdnDomainId());assertNotNull(fixture.f.dao.selectById(domain.getId()));
        }finally{releaseNewParent.countDown();try{if(holder!=null)holder.get(5,java.util.concurrent.TimeUnit.SECONDS);}finally{pool.shutdownNow();assertTrue(pool.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS));}}
    }
}
