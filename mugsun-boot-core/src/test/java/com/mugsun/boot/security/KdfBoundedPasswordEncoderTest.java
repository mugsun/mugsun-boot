package com.mugsun.boot.security;

import com.mugsun.boot.auth.AuthLoginService;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.config.SecurityConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Argon2id 密码编码、KDF 并发信号量、启动自检与登录透明重哈希测试。
 */
class KdfBoundedPasswordEncoderTest {

	@Test
	@DisplayName("默认 DelegatingPasswordEncoder 输出 {argon2}，兼容 {bcrypt} 与裸 $2a$ 且触发 upgradeEncoding")
	void argon2DefaultAndLegacyBcryptCompatibility() {
		SecurityConfig config = new SecurityConfig();
		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		@SuppressWarnings("unchecked")
		ObjectProvider<io.micrometer.core.instrument.MeterRegistry> provider = mock(ObjectProvider.class);
		org.mockito.Mockito.doAnswer(inv -> {
			java.util.function.Consumer<io.micrometer.core.instrument.MeterRegistry> c = inv.getArgument(0);
			c.accept(registry);
			return null;
		}).when(provider).ifAvailable(org.mockito.ArgumentMatchers.any());

		KdfBoundedPasswordEncoder argon2 = config.kdfBoundedPasswordEncoder(provider);
		PasswordEncoder encoder = config.passwordEncoder(argon2);

		PasswordStorageVerifier.verify(encoder);

		String argonHash = encoder.encode("Secret#2026");
		assertThat(argonHash).startsWith("{argon2}$argon2id$");
		assertThat(encoder.matches("Secret#2026", argonHash)).isTrue();
		assertThat(encoder.matches("wrong", argonHash)).isFalse();
		assertThat(encoder.upgradeEncoding(argonHash)).isFalse();

		String bareBcrypt = new BCryptPasswordEncoder(4).encode("Secret#2026");
		assertThat(encoder.matches("Secret#2026", bareBcrypt)).isTrue();
		assertThat(encoder.upgradeEncoding(bareBcrypt)).isTrue();

		String prefixedBcrypt = "{bcrypt}" + bareBcrypt;
		assertThat(encoder.matches("Secret#2026", prefixedBcrypt)).isTrue();
		assertThat(encoder.upgradeEncoding(prefixedBcrypt)).isTrue();

		assertThat(KdfBoundedPasswordEncoder.clampPermits(1)).isEqualTo(2);
		assertThat(KdfBoundedPasswordEncoder.clampPermits(4)).isEqualTo(8);
		assertThat(KdfBoundedPasswordEncoder.clampPermits(32)).isEqualTo(16);
		assertThat(registry.find("mugsun.kdf.max.permits").gauge()).isNotNull();
	}

	@Test
	@DisplayName("KDF 信号量严格限制并发活跃数，饱和超时抛 KdfBusyException 并映射 HTTP 503")
	void semaphoreBoundsConcurrencyAndRejectsWith503() throws Exception {
		CountDownLatch gate = new CountDownLatch(1);
		CountDownLatch entered = new CountDownLatch(2);
		AtomicInteger peak = new AtomicInteger();
		AtomicInteger current = new AtomicInteger();
		PasswordEncoder slowDelegate = new PasswordEncoder() {
			@Override
			public String encode(CharSequence rawPassword) {
				int active = current.incrementAndGet();
				peak.accumulateAndGet(active, Math::max);
				entered.countDown();
				try {
					gate.await();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				} finally {
					current.decrementAndGet();
				}
				return "$argon2id$stub";
			}

			@Override
			public boolean matches(CharSequence rawPassword, String encodedPassword) {
				return true;
			}
		};

		KdfBoundedPasswordEncoder bounded = new KdfBoundedPasswordEncoder(slowDelegate, 2, 120L);
		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		bounded.bindMetrics(registry);
		assertThat(bounded.maxPermits()).isEqualTo(2);
		assertThat(registry.find("mugsun.kdf.max.permits").gauge().value()).isEqualTo(2.0);
		try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<?>> blockers = new ArrayList<>();
			blockers.add(pool.submit(() -> bounded.encode("p1")));
			blockers.add(pool.submit(() -> bounded.encode("p2")));
			entered.await();

			assertThat(bounded.activePermits()).isEqualTo(2);
			assertThatThrownBy(() -> bounded.encode("p3"))
				.isInstanceOf(KdfBusyException.class)
				.hasMessageContaining("繁忙");
			assertThat(bounded.rejectedCount()).isEqualTo(1);
			assertThat(registry.find("mugsun.kdf.rejected.total").counter().count()).isEqualTo(1.0);
			assertThat(peak.get()).isLessThanOrEqualTo(2);

			// 等待信号量时被中断：恢复中断标记、计拒收并抛 KdfBusyException
			Thread.currentThread().interrupt();
			try {
				assertThatThrownBy(() -> bounded.encode("p4"))
					.isInstanceOf(KdfBusyException.class);
				assertThat(Thread.currentThread().isInterrupted()).isTrue();
			} finally {
				Thread.interrupted();
			}
			assertThat(bounded.rejectedCount()).isEqualTo(2);
			assertThat(registry.find("mugsun.kdf.rejected.total").counter().count()).isEqualTo(2.0);

			gate.countDown();
			for (Future<?> f : blockers) {
				f.get();
			}
			assertThat(bounded.activePermits()).isZero();
		}

		// 构造参数边界与 upgradeEncoding 透传
		PasswordEncoder alwaysUpgrade = new PasswordEncoder() {
			@Override
			public String encode(CharSequence rawPassword) {
				return "x";
			}

			@Override
			public boolean matches(CharSequence rawPassword, String encodedPassword) {
				return true;
			}

			@Override
			public boolean upgradeEncoding(String encodedPassword) {
				return true;
			}
		};
		KdfBoundedPasswordEncoder minBoundary = new KdfBoundedPasswordEncoder(alwaysUpgrade, 1, 0L);
		assertThat(minBoundary.maxPermits()).isEqualTo(1);
		assertThat(minBoundary.encode("first")).isEqualTo("x");
		// 验证 finally 确已释放信号量，1 许可编码器可连续复用
		assertThat(minBoundary.encode("second")).isEqualTo("x");
		assertThat(minBoundary.upgradeEncoding("old")).isTrue();
		assertThat(new KdfBoundedPasswordEncoder(3, null).maxPermits()).isEqualTo(3);
		assertThatThrownBy(() -> new KdfBoundedPasswordEncoder(alwaysUpgrade, 0, 100L))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new KdfBoundedPasswordEncoder(alwaysUpgrade, 1, -1L))
			.isInstanceOf(IllegalArgumentException.class);

		var resp = new KdfBusyExceptionAdvice().handleKdfBusy(new KdfBusyException("认证服务繁忙，请稍后重试"));
		assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(resp.getHeaders().getFirst("Retry-After")).isEqualTo("2");
	}

	@Test
	@DisplayName("PasswordStorageVerifier 拦截弱/非 Argon2id 编码器配置（含启动钩子）")
	void verifierRejectsWeakEncoder() {
		BCryptPasswordEncoder weak = new BCryptPasswordEncoder(4);
		assertThatThrownBy(() -> PasswordStorageVerifier.verify(weak))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("Argon2id");
		assertThatThrownBy(() -> new PasswordStorageVerifier(weak).afterSingletonsInstantiated())
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("Argon2id");
	}

	@Test
	@DisplayName("AuthLoginService 透明将历史 {bcrypt} 升级为 {argon2} 并保留 mustChangePassword")
	void transparentRehashUpgradesBcryptToArgon2() {
		SecurityConfig config = new SecurityConfig();
		PasswordEncoder encoder = config.passwordEncoder(new KdfBoundedPasswordEncoder(4, Duration.ofSeconds(2)));
		AuthAccountPort port = mock(AuthAccountPort.class);

		AuthLoginService loginService = new AuthLoginService(
			port, encoder, mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock(), mock());

		String oldBcrypt = "{bcrypt}" + new BCryptPasswordEncoder(4).encode("Pass#2026");
		AuthAccount legacyUser = new AuthAccount(101L, "alice", "Alice", oldBcrypt, null, null, 1, "000000", 1);

		loginService.upgradePasswordIfNeeded(legacyUser, "Pass#2026");

		ArgumentCaptor<String> newHashCaptor = ArgumentCaptor.forClass(String.class);
		verify(port).updatePassword(eq(101L), newHashCaptor.capture(), eq(1));
		String upgraded = newHashCaptor.getValue();
		assertThat(upgraded).startsWith("{argon2}$argon2id$");
		assertThat(encoder.matches("Pass#2026", upgraded)).isTrue();

		// 已是 Argon2id 的账号不再重复写库
		AuthAccount modernUser = new AuthAccount(102L, "bob", "Bob", upgraded, null, null, 1, "000000", 0);
		loginService.upgradePasswordIfNeeded(modernUser, "Pass#2026");
		verify(port, never()).updatePassword(eq(102L), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt());
	}
}
