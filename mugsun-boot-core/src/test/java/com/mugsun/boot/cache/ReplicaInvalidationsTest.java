package com.mugsun.boot.cache;

import com.mugsun.boot.cache.ReplicaInvalidations.Topic;
import com.mugsun.boot.config.DataScopeRuleLoader;
import com.mugsun.boot.datascope.DataScopeRuleIndex;
import com.mugsun.boot.datascope.DataScopeTables;
import com.mugsun.boot.datascope.spi.DataScopeLookupPort;
import com.mugsun.boot.datascope.spi.DataScopeRule;
import com.mugsun.boot.support.RedisFixture;
import com.mugsun.boot.system.entity.SysRole;
import com.mugsun.boot.system.entity.SysUserRole;
import com.mugsun.boot.system.mapper.*;
import com.mugsun.boot.system.service.LocalPermissionLookupPort;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.boot.tenant.spi.TenantLookupPort;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReplicaInvalidationsTest {
	@Test
	void committedTenantPackageRoleAndRuleChangesReachPeersAndReconnectCatchesMisses() throws Exception {
		var before = DataScopeRuleIndex.snapshot();
		try (var fixture = new RedisFixture();
			 var a = new ReplicaInvalidations(Optional.of(fixture.redis), false);
			 var b = new ReplicaInvalidations(Optional.of(fixture.redis), false);
			 var source = new SingleConnectionDataSource("jdbc:h2:mem:", true)) {
			var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
			var events = new LinkedBlockingQueue<Topic>();
			var tenant = mock(TenantLookupPort.class);
			var writer = new TenantValidator(tenant, null, a);
			var reader = new TenantValidator(tenant, null, b);
			var version = new AtomicInteger(1);
			when(tenant.findByCode("s1")).thenAnswer(call ->
				new TenantSnapshot("s1", "v1", version.get(), null, 1L, 1, 0, null));
			when(tenant.findPackageMenuKeys(1L)).thenAnswer(call -> version.get() == 1 ? Set.of("v1") : Set.of());
			var roleLinks = mock(SysUserRoleMapper.class);
			var roles = mock(SysRoleMapper.class);
			var link = new SysUserRole();
			link.setRoleId(1L);
			when(roleLinks.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(link));
			when(roles.selectListByIds(anyCollection())).thenAnswer(call -> {
				var role = new SysRole();
				role.setRoleCode("v" + version.get());
				return List.of(role);
			});
			var outgoing = permissions(roleLinks, roles, a);
			var incoming = permissions(roleLinks, roles, b);
			var rules = mock(DataScopeLookupPort.class);
			when(rules.listEnabledRules()).thenAnswer(call ->
				List.of(new DataScopeRule("s1", "v1", "s1", version.get() + 1)));
			var loader = new DataScopeRuleLoader(rules, a);
			var remote = mock(DataScopeLookupPort.class);
			when(remote.listEnabledRules()).thenAnswer(call -> rules.listEnabledRules());
			new DataScopeRuleLoader(remote, b);
			b.subscribe((topic, id) -> events.add(topic));
			a.start();
			b.start();
			received(events, Topic.CATCH_UP);
			assertThat(reader.validate("s1")).isNull();
			assertThat(reader.loadPackageKeys(1L)).containsExactly("v1");
			assertThat(role(incoming)).containsExactly("v1");
			assertThat(DataScopeRuleIndex.find("s1").scopeType()).isEqualTo(2);
			clearInvocations(remote);
			tx.executeWithoutResult(status -> {
				version.set(0);
				writer.evict("s1");
				writer.evictPackage(1L);
				outgoing.evictUser(1L);
				loader.changed();
				assertThat(events).isEmpty();
				assertThat(reader.validate("s1")).isNull();
				assertThat(role(incoming)).containsExactly("v1");
				assertThat(DataScopeRuleIndex.find("s1").scopeType()).isEqualTo(2);
			});
			var topics = new java.util.HashSet<Topic>();
			for (int i = 0; i < 4; i++) topics.add(events.poll(5, TimeUnit.SECONDS));
			assertThat(topics).containsExactlyInAnyOrder(Topic.TENANT, Topic.PACKAGE, Topic.USER, Topic.DATA_SCOPE);
			assertThat(reader.validate("s1")).isNotNull();
			assertThat(reader.loadPackageKeys(1L)).isEmpty();
			assertThat(role(incoming)).containsExactly("v0");
			assertThat(DataScopeRuleIndex.find("s1").scopeType()).isOne();
			verify(remote).listEnabledRules();
			version.set(2);
			outgoing.evictTenant("s1");
			received(events, Topic.TENANT_ROLES);
			assertThat(role(incoming)).containsExactly("v2");
			version.set(3);
			outgoing.evictAll();
			received(events, Topic.ROLES);
			assertThat(role(incoming)).containsExactly("v3");

			b.close();
			version.set(1);
			writer.evict("s1");
			writer.evictPackage(1L);
			outgoing.evictAll();
			assertThat(reader.validate("s1")).isNotNull();
			assertThat(role(incoming)).containsExactly("v3");
			b.start();
			received(events, Topic.CATCH_UP);
			assertThat(reader.validate("s1")).isNull();
			assertThat(reader.loadPackageKeys(1L)).containsExactly("v1");
			assertThat(role(incoming)).containsExactly("v1");
			assertThat(DataScopeRuleIndex.find("s1").scopeType()).isEqualTo(2);
		} finally {
			DataScopeRuleIndex.replace(before);
		}
	}

	private LocalPermissionLookupPort permissions(SysUserRoleMapper links, SysRoleMapper roles,
			ReplicaInvalidations bus) {
		return new LocalPermissionLookupPort(links, roles, mock(SysRoleMenuMapper.class), mock(SysMenuMapper.class), bus);
	}

	private List<String> role(LocalPermissionLookupPort port) {
		return TenantContext.execute("s1", () -> port.findRoles(1L));
	}

	private void received(LinkedBlockingQueue<Topic> events, Topic topic) throws InterruptedException {
		assertThat(events.poll(5, TimeUnit.SECONDS)).isEqualTo(topic);
	}

	@Test
	void rollbackNeverReplacesSnapshotOrPublishesAndInvalidSnapshotKeepsOldColumns() throws Exception {
		var before = DataScopeRuleIndex.snapshot();
		try (var source = new SingleConnectionDataSource("jdbc:h2:mem:", true)) {
			var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
			var bus = new ReplicaInvalidations(Optional.of(redis), false);
			var rules = mock(DataScopeLookupPort.class);
			var loader = new DataScopeRuleLoader(rules, bus);
			var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
			DataScopeRuleIndex.replace(List.of(new DataScopeRuleIndex.Hit("s1", "v1", "v1", 1)));
			tx.executeWithoutResult(status -> {
				loader.changed();
				loader.reload();
				bus.publish(Topic.ROLES, "");
				status.setRollbackOnly();
			});
			verifyNoInteractions(rules, redis);
			assertThatThrownBy(() -> DataScopeRuleIndex.replace(List.of(
				new DataScopeRuleIndex.Hit("s1", "s1", "s1", 2),
				new DataScopeRuleIndex.Hit("v1", "", "v1", 2)))).isInstanceOf(IllegalArgumentException.class);
			assertThat(DataScopeTables.of("s1").deptColumn()).isEqualTo("v1");
			assertThat(DataScopeRuleIndex.find("s1").scopeType()).isOne();
			DataScopeRuleIndex.replace(List.of());
			assertThat(DataScopeTables.of("s1")).isNull();
			assertThat(DataScopeTables.of("sys_user")).isNotNull();
		} finally {
			DataScopeRuleIndex.replace(before);
		}
	}
}
