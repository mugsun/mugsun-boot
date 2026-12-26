package com.mugsun.boot.security;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 并发有界 Argon2id 密码编码器：OWASP 推荐参数（salt=16B, hash=32B, p=1, m=19456KiB, t=2），
 * 叠加公平 {@link Semaphore}（默认 {@code clamp(2 * CPU, 2, 16)}）与 2 秒等待上限，
 * 超时抛出 {@link KdfBusyException}（HTTP 503），避免虚拟线程高并发登录同时分配百份 19MiB 内存导致 OOM。
 */
public class KdfBoundedPasswordEncoder implements PasswordEncoder {

	public static final int DEFAULT_SALT_LENGTH = 16;
	public static final int DEFAULT_HASH_LENGTH = 32;
	public static final int DEFAULT_PARALLELISM = 1;
	public static final int DEFAULT_MEMORY_KIB = 19_456;
	public static final int DEFAULT_ITERATIONS = 2;
	public static final long DEFAULT_TIMEOUT_MS = 2_000L;

	private final PasswordEncoder delegate;
	private final int maxPermits;
	private final long timeoutMs;
	private final Semaphore semaphore;
	private final AtomicInteger activePermits = new AtomicInteger();
	private final AtomicLong rejectedCount = new AtomicLong();
	private volatile Counter rejectedCounter;

	public KdfBoundedPasswordEncoder() {
		this(defaultArgon2(), defaultMaxPermits(), DEFAULT_TIMEOUT_MS);
	}

	public KdfBoundedPasswordEncoder(int maxPermits, Duration timeout) {
		this(defaultArgon2(), maxPermits, timeout == null ? DEFAULT_TIMEOUT_MS : timeout.toMillis());
	}

	KdfBoundedPasswordEncoder(PasswordEncoder delegate, int maxPermits, long timeoutMs) {
		this.delegate = Objects.requireNonNull(delegate, "delegate");
		if (maxPermits < 1) {
			throw new IllegalArgumentException("maxPermits 须 >= 1");
		}
		if (timeoutMs < 0) {
			throw new IllegalArgumentException("timeoutMs 不能为负");
		}
		this.maxPermits = maxPermits;
		this.timeoutMs = timeoutMs;
		this.semaphore = new Semaphore(maxPermits, true);
	}

	public static Argon2PasswordEncoder defaultArgon2() {
		return new Argon2PasswordEncoder(
			DEFAULT_SALT_LENGTH,
			DEFAULT_HASH_LENGTH,
			DEFAULT_PARALLELISM,
			DEFAULT_MEMORY_KIB,
			DEFAULT_ITERATIONS
		);
	}

	public static int defaultMaxPermits() {
		return clampPermits(Runtime.getRuntime().availableProcessors());
	}

	static int clampPermits(int cpuCount) {
		long doubled = 2L * Math.max(1, cpuCount);
		return (int) Math.max(2L, Math.min(16L, doubled));
	}

	public void bindMetrics(MeterRegistry registry) {
		if (registry == null) {
			return;
		}
		Gauge.builder("mugsun.kdf.active.permits", activePermits, AtomicInteger::get)
			.description("Active Argon2id KDF operations")
			.register(registry);
		Gauge.builder("mugsun.kdf.max.permits", this, KdfBoundedPasswordEncoder::maxPermits)
			.description("Configured max concurrent Argon2id KDF permits")
			.register(registry);
		this.rejectedCounter = Counter.builder("mugsun.kdf.rejected.total")
			.description("Total KDF requests rejected due to semaphore saturation")
			.register(registry);
	}

	@Override
	public String encode(CharSequence rawPassword) {
		return withPermit(() -> delegate.encode(rawPassword));
	}

	@Override
	public boolean matches(CharSequence rawPassword, String encodedPassword) {
		return withPermit(() -> delegate.matches(rawPassword, encodedPassword));
	}

	@Override
	public boolean upgradeEncoding(String encodedPassword) {
		return delegate.upgradeEncoding(encodedPassword);
	}

	public int maxPermits() {
		return maxPermits;
	}

	public int activePermits() {
		return activePermits.get();
	}

	public long rejectedCount() {
		return rejectedCount.get();
	}

	private <T> T withPermit(Supplier<T> work) {
		boolean acquired;
		try {
			acquired = semaphore.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			recordRejection();
			throw new KdfBusyException("认证服务繁忙，请稍后重试");
		}
		if (!acquired) {
			recordRejection();
			throw new KdfBusyException("认证服务繁忙，请稍后重试");
		}
		activePermits.incrementAndGet();
		try {
			return work.get();
		} finally {
			activePermits.decrementAndGet();
			semaphore.release();
		}
	}

	private void recordRejection() {
		rejectedCount.incrementAndGet();
		Counter c = rejectedCounter;
		if (c != null) {
			c.increment();
		}
	}
}
