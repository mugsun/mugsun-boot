package com.mugsun.boot.auth.lock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.mugsun.boot.auth.LoginLockService;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.core.tool.exception.ServiceException;

class LoginLockServiceTest {

	private SecurityPolicyService policy;
	private MemoryLoginLockStore store;
	private LoginLockService service;
	private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

	@BeforeEach
	void setUp() {
		policy = mock(SecurityPolicyService.class);
		when(policy.getLoginFailMax()).thenReturn(3);
		when(policy.getLockMinutes()).thenReturn(5);
		store = new MemoryLoginLockStore(now::get, 8);
		service = new LoginLockService(policy, store);
		ReflectionTestUtils.setField(service, "demoMode", true);
	}

	@Test
	void recordFailLocksAtThresholdViaStore() {
		String key = service.keyForLogin("000000", "admin", "10.0.0.1");
		service.recordFail(key);
		service.recordFail(key);
		assertThat(service.isLocked(key)).isFalse();
		service.recordFail(key);
		assertThat(service.isLocked(key)).isTrue();
		assertThatThrownBy(() -> service.assertNotLocked(key))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("锁定");
	}

	@Test
	void demoIpIndexDoesNotGrowPastCap() {
		for (int i = 0; i < 30; i++) {
			String key = service.keyForLogin("000000", "guest", "1.1.1." + i);
			service.recordFail(key);
			service.recordFail(key);
			service.recordFail(key);
			now.addAndGet(1);
		}
		assertThat(store.indexSizeForTest()).isLessThanOrEqualTo(8);
		List<Map<String, Object>> rows = service.list("000000");
		assertThat(rows.size()).isLessThanOrEqualTo(8);
	}

	@Test
	void listPurgesExpiredIndexMembers() {
		String key = "000000:alice";
		service.manualLock(key, "临时", 1, "op");
		assertThat(service.list("000000")).hasSize(1);
		now.addAndGet(Duration.ofMinutes(2).toMillis());
		assertThat(service.list("000000")).isEmpty();
		assertThat(store.indexMembers()).doesNotContain(key);
	}

	@Test
	void clearRemovesLockAndIndex() {
		String key = "000000:bob";
		service.manualLock(key, "手动", null, "op");
		assertThat(service.isLocked(key)).isTrue();
		service.clear(key);
		assertThat(service.isLocked(key)).isFalse();
		assertThat(store.indexMembers()).doesNotContain(key);
	}

	@Test
	void usernameOfStripsTenantPrefixAndDemoIpSuffix() {
		assertThat(service.usernameOf(service.keyOf("752432", "alice"))).isEqualTo("alice");
		assertThat(service.usernameOf(service.keyForLogin("752432", "alice", "10.0.0.1"))).isEqualTo("alice");
		assertThat(service.usernameOf(service.keyForLogin("752432", "alice", "fe80::1"))).isEqualTo("alice");
		assertThat(service.usernameOf(service.keyForLogin("752432", "alice", null))).isEqualTo("alice");
		assertThat(service.usernameOf("752432:")).isEmpty();
		assertThat(service.usernameOf("no-colon")).isNull();
		assertThat(service.usernameOf(null)).isNull();
	}

	@Test
	void listPreservesSpacesInLockReason() {
		service.manualLock("000000:charlie", "QA explore lock test", 15, "admin");
		List<Map<String, Object>> rows = service.list("000000");
		assertThat(rows).hasSize(1);
		assertThat(rows.get(0).get("reason")).isEqualTo("QA explore lock test");
		assertThat(rows.get(0).get("operator")).isEqualTo("admin");
	}

	@Test
	void findLockedKeysReturnsOnlyCurrentlyLockedSubset() {
		service.manualLock("000000:locked1", "违规", 10, "admin");
		service.manualLock("phone:13800138000", "短信频控", 10, "admin");
		assertThat(service.findLockedKeys(List.of())).isEmpty();
		assertThat(service.findLockedKeys(null)).isEmpty();
		assertThat(service.findLockedKeys(List.of(
			"000000:locked1",
			"000000:normal",
			"phone:13800138000",
			"000000:locked1"
		))).containsExactlyInAnyOrder("000000:locked1", "phone:13800138000");
	}
}
