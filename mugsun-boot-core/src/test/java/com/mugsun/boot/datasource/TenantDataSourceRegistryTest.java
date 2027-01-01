package com.mugsun.boot.datasource;

import com.mugsun.boot.cache.ReplicaInvalidations;
import com.mugsun.boot.cache.ReplicaInvalidations.Topic;
import com.mugsun.boot.datasource.entity.SysTenantDatasource;
import com.mugsun.boot.datasource.mapper.SysTenantDatasourceMapper;
import com.mugsun.boot.datasource.spi.TenantDatasourceConfig;
import com.mugsun.boot.datasource.spi.TenantDatasourceLookupPort;
import com.mugsun.boot.support.RedisFixture;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.system.service.LocalTenantDatasourceLookupPort;
import com.zaxxer.hikari.HikariDataSource;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TenantDataSourceRegistryTest {
	private final org.springframework.jdbc.datasource.embedded.EmbeddedDatabase primary =
		new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
	private final AtomicReference<TenantDatasourceConfig> config = new AtomicReference<>();
	private final TenantDatasourceLookupPort lookup = () -> Optional.ofNullable(config.get()).stream().toList();

	@AfterEach
	void close() {
		primary.shutdown();
	}

	private TenantDatasourceConfig version(long id, long version) {
		return new TenantDatasourceConfig("s1", 1, "v1", "v1", "v1", null,
			new TenantDatasourceConfig.Revision(id, version));
	}

	private class Replica extends TenantDataSourceRegistry {
		final FlexDataSource flex;
		volatile boolean offline;
		volatile int builds;

		Replica(FlexDataSource flex, ReplicaInvalidations events) {
			super(flex, lookup, events);
			this.flex = flex;
		}

		@Override
		HikariDataSource buildDataSource(TenantDatasourceConfig cfg, String key) {
			builds++;
			if (offline) {
				try {
					HikariDataSource bad = mock(HikariDataSource.class);
					when(bad.getConnection()).thenReturn(mock(Connection.class));
					return bad;
				} catch (Exception ex) {
					throw new AssertionError(ex);
				}
			}
			HikariDataSource pool = new HikariDataSource();
			pool.setMaximumPoolSize(1);
			pool.setJdbcUrl("jdbc:h2:mem:" + java.util.UUID.randomUUID());
			pool.setConnectionInitSql("create table if not exists entries(id int)");
			return pool;
		}

		HikariDataSource source(String key) {
			return (HikariDataSource) flex.getDataSourceMap().get(key);
		}
	}

	@Test
	void twoReplicasSwapOnCommittedMessageDrainOldPoolAndRecoverMissedRevisions() throws Exception {
		try (var fixture = new RedisFixture();
			 var eventsA = new ReplicaInvalidations(Optional.of(fixture.redis), false);
			 var eventsB = new ReplicaInvalidations(Optional.of(fixture.redis), false)) {
			var a = new Replica(new FlexDataSource("primary", primary), eventsA);
			var b = new Replica(new FlexDataSource("primary", primary), eventsB);
			var received = new LinkedBlockingQueue<Topic>();
			eventsB.subscribe((topic, id) -> received.add(topic));
			eventsA.start();
			eventsB.start();
			assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo(Topic.CATCH_UP);
			var tx = new TransactionTemplate(new DataSourceTransactionManager(primary));
			assertThat(b.resolveDsKey("s1")).isEqualTo("primary");
			tx.executeWithoutResult(status -> {
				a.changed("s1");
				status.setRollbackOnly();
			});
			assertThat(received).isEmpty();
			tx.executeWithoutResult(status -> {
				config.set(version(1, 1));
				a.changed("s1");
				assertThat(a.builds).isZero();
				assertThat(b.builds).isZero();
			});
			assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo(Topic.DATASOURCE);
			assertThat(a.builds).isOne();
			assertThat(b.builds).isOne();
			var route = b.acquire("s1");
			var first = b.source(route.key());
			try (route) {
				assertThat(route.key()).startsWith("tenant_s1");
				config.set(version(1, 2));
				a.changed("s1");
				assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo(Topic.DATASOURCE);
				assertThat(b.builds).isEqualTo(2);
				assertThat(b.resolveDsKey("s1")).isNotEqualTo(route.key());
				assertThat(first.isClosed()).isFalse();
				DataSourceKey.use(route.key(), () -> {
					assertThat(new JdbcTemplate(b.flex).update("insert into entries values (1)")).isOne();
				});
			}
			assertThat(first.isClosed()).isTrue();
			eventsB.close();
			config.set(version(1, 3));
			a.changed("s1");
			b.reconcile();
			assertThat(b.builds).isEqualTo(3);
			b.reconcile();
			assertThat(b.builds).isEqualTo(3);
			config.set(version(2, 3));
			eventsB.start();
			assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo(Topic.CATCH_UP);
			assertThat(b.builds).isEqualTo(4);
			tx.executeWithoutResult(status -> {
				a.changed("s1");
				assertThat(received).isEmpty();
				assertThat(b.flex.getDataSourceMap()).hasSize(2);
				config.set(null);
			});
			assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo(Topic.DATASOURCE);
			assertThat(b.flex.getDataSourceMap()).containsOnlyKeys("primary");
			assertThat(a.resolveDsKey("s1")).isEqualTo("primary");
		}
	}

	@Test
	void unavailableOrUnprobedIsolationStopsBeforeBusinessWrite() {
		var replica = new Replica(new FlexDataSource("primary", primary), ReplicaInvalidations.local());
		replica.offline = true;
		config.set(version(1, 1));
		replica.loadAll();
		var operation = mock(ProceedingJoinPoint.class);
		var aspect = new TenantRoutedAspect(replica);
		TenantContext.execute("s1", () -> {
			Throwable failure = catchThrowable(() -> aspect.route(operation));
			assertThat(failure).isInstanceOf(TenantDatasourceUnavailableException.class);
			assertThat(new TenantDatasourceExceptionAdvice().unavailable(
				(TenantDatasourceUnavailableException) failure).getStatusCode().value()).isEqualTo(503);
		});
		verifyNoInteractions(operation);
		assertThat(replica.resolveDsKey("v1")).isEqualTo("primary");
		replica.offline = false;
		var first = replica.source(replica.resolveDsKey("s1"));
		replica.offline = true;
		config.set(version(1, 2));
		replica.reconcile();
		assertThat(first.isClosed()).isFalse();
		assertThatThrownBy(() -> replica.resolveDsKey("s1")).isInstanceOf(TenantDatasourceUnavailableException.class);
		replica.offline = false;
		replica.reconcile();
		assertThat(first.isClosed()).isTrue();
		String missingKey = replica.resolveDsKey("s1");
		replica.flex.removeDatasource(missingKey);
		replica.reconcile();
		assertThat(replica.resolveDsKey("s1")).isNotEqualTo(missingKey);
		var next = replica.source(replica.resolveDsKey("s1"));
		next.close();
		replica.offline = true;
		assertThatThrownBy(() -> replica.resolveDsKey("s1")).isInstanceOf(TenantDatasourceUnavailableException.class);
		config.set(null);
		replica.reconcile();
	}

	@Test
	void versionComesFromStoredRowAndStaleUpdateCannotOverwriteIt() throws Exception {
		try (var db = new JdbcTransactionFixture()) {
			db.jdbc.execute("create table sys_tenant_datasource(" + JdbcTransactionFixture.AUDIT
				+ ", tenant_code varchar, config_version bigint default 1 not null, status int, "
				+ "ds_url varchar, ds_username varchar, ds_password varchar, isolation_type int, schema_name varchar, remark varchar)");
			db.jdbc.update("insert into sys_tenant_datasource(id, tenant_code, status) values (1, 's1', 1)");
			var mapper = db.mapper(SysTenantDatasourceMapper.class);
			var port = db.transactional(new LocalTenantDatasourceLookupPort(mapper));
			assertThat(port.enabledVersion("s1").version()).isOne();
			var patch = new SysTenantDatasource();
			patch.setId(1L);
			patch.setStatus(0);
			patch.setConfigVersion(9L);
			db.tx.executeWithoutResult(status -> {
				assertThat(mapper.updateVersioned(patch, 1L)).isOne();
				assertThat(port.enabledVersion("s1").version()).isOne();
			});
			assertThat(port.enabledVersions()).isEmpty();
			assertThat(port.enabledVersion("s1")).isNull();
			patch.setStatus(1);
			assertThat(mapper.updateVersioned(patch, 1L)).isZero();
			assertThat(mapper.updateVersioned(patch, 2L)).isOne();
			assertThat(port.enabledVersions()).containsEntry("s1", new TenantDatasourceConfig.Revision(1L, 3L));
			assertThat(port.findEnabled("s1").revision().version()).isEqualTo(3L);
		}
	}

	@Test
	void nestedTransactionCannotSwitchAnExistingIsolatedConnectionToPrimary() {
		var replica = new Replica(new FlexDataSource("primary", primary), ReplicaInvalidations.local());
		var aspect = new TenantRoutedAspect(replica);
		var operation = mock(ProceedingJoinPoint.class);
		config.set(version(1, 1));
		try (var route = replica.acquire("s1")) {
			var current = replica.source(route.key());
			DataSourceKey.use(route.key(), () -> {
				var tx = new TransactionTemplate(new DataSourceTransactionManager(replica.flex));
				tx.executeWithoutResult(status -> {
					config.set(null);
					replica.reconcile();
					TenantContext.execute("s1", () -> {
						assertThatThrownBy(() -> aspect.route(operation))
							.isInstanceOf(TenantDatasourceUnavailableException.class);
					});
					verifyNoInteractions(operation);
					assertThat(current.isClosed()).isFalse();
				});
			});
		}
		assertThat(replica.resolveDsKey("s1")).isEqualTo("primary");
		assertThat(replica.flex.getDataSourceMap()).containsOnlyKeys("primary");
	}
}
