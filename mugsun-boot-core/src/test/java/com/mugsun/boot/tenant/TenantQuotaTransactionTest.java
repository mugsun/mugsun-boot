package com.mugsun.boot.tenant;

import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.system.service.SysUserManageService;
import com.mugsun.boot.system.service.UserDataScopeGuard;
import com.mugsun.boot.tenant.spi.TenantLookupPort;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mugsun.core.lock.client.LockClient;
import com.mugsun.core.lock.template.LockHandle;
import com.mugsun.core.lock.template.LockTemplate;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TenantQuotaTransactionTest {

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void secondWriterMustSeeCommittedCountOrRollback(boolean rollback) {
		var source = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
		var locks = spy(new LockTemplate(mock(LockClient.class)));
		try {
			var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
			var jdbc = new JdbcTemplate(source);
			jdbc.execute("create table accounts(id bigint)");
			var busy = new AtomicBoolean();
			doAnswer(call -> {
				if (!busy.compareAndSet(false, true)) return Optional.empty();
				var handle = mock(LockHandle.class);
				doAnswer(ignored -> {
					assertThat(busy.compareAndSet(true, false)).isTrue();
					return null;
				}).when(handle).close();
				return Optional.of(handle);
			}).when(locks).tryLock("quota:lock:s1");
			var lookup = mock(TenantLookupPort.class);
			when(lookup.findByCode("s1")).thenReturn(new TenantSnapshot("s1", "v1", 1, null, null, 1, 0, null));
			when(lookup.countUsers("s1")).thenAnswer(call -> jdbc.queryForObject("select count(*) from accounts", Long.class));
			var validator = new TenantValidator(lookup, locks);
			Supplier<Integer> write = () -> validator.quotaLocked("s1", () -> {
				validator.assertAccountQuota("s1");
				return jdbc.update("insert into accounts values (1)");
			});
			tx.executeWithoutResult(status -> {
				assertThat(write.get()).isOne();
				assertThat(busy).isTrue();
				CompletableFuture.runAsync(() -> {
					assertThat(lookup.countUsers("s1")).isZero();
					assertThatThrownBy(write::get).isInstanceOf(ServiceException.class)
						.hasMessageContaining("正在创建");
				}).join();
				if (rollback) status.setRollbackOnly();
			});
			verify(locks).releaseAfterTransaction(any());
			assertThat(busy).isFalse();
			if (rollback) {
				assertThat(write.get()).isOne();
			} else {
				assertThatThrownBy(write::get).isInstanceOf(ServiceException.class).hasMessageContaining("上限");
			}
			assertThat(busy).isFalse();
			assertThat(lookup.countUsers("s1")).isOne();
		} finally {
			locks.destroy();
			source.shutdown();
		}
	}

	@ParameterizedTest
	@CsvSource({"true,true", "true,false", "false,true", "false,false"})
	void createAndImportKeepQuotaUntilActualCompletion(boolean importing, boolean rollback) throws Exception {
		var locks = spy(new LockTemplate(mock(LockClient.class)));
		var handle = mock(LockHandle.class);
		doReturn(Optional.of(handle)).when(locks).tryLock("quota:lock:s1");
		try (var db = new JdbcTransactionFixture()) {
			db.jdbc.execute("create table accounts(id bigint)");
			var lookup = mock(TenantLookupPort.class);
			when(lookup.findByCode("s1")).thenReturn(new TenantSnapshot("s1", "v1", 1, null, null, 1, 0, null));
			var users = mock(SysUserMapper.class);
			var user = new SysUser();
			user.setUsername("s1");
			user.setPassword("v1");
			var guard = mock(UserDataScopeGuard.class);
			var policy = mock(SecurityPolicyService.class);
			var service = db.transactional(new SysUserManageService(users, null, null, mock(PasswordEncoder.class),
				null, policy, new TenantValidator(lookup, locks), mock(com.mugsun.boot.notify.api.NotifySendApi.class), guard));
			when(users.insert(any(SysUser.class))).thenAnswer(call -> {
				assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
				verify(locks).releaseAfterTransaction(handle);
				user.setId(1L);
				return db.jdbc.update("insert into accounts values(1)");
			});
			doAnswer(call -> {
				verify(handle, never()).close();
				TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
					@Override
					public void beforeCompletion() {
						verify(handle, never()).close();
					}
					@Override
					public void afterCommit() {
						verify(handle, never()).close();
					}
				});
				if (rollback) throw new IllegalStateException("v1");
				return null;
			}).when(guard).assertStillCovers(null, 1L);
			Runnable mutation = () -> TenantContext.execute("s1", () -> {
				if (importing) service.importCreate(user, "s1", null);
				else service.create(user, null);
			});
			if (rollback) {
				assertThatThrownBy(mutation::run).isInstanceOf(IllegalStateException.class).hasMessage("v1");
			} else {
				mutation.run();
			}
			verify(guard).assertStillCovers(null, 1L);
			verify(lookup).countUsers("s1");
			verify(handle).close();
			assertThat(db.jdbc.queryForObject("select count(*) from accounts", Integer.class)).isEqualTo(rollback ? 0 : 1);
		} finally {
			locks.destroy();
		}
	}
}
