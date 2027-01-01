package com.mugsun.boot.auth;

import com.mugsun.boot.support.RedisFixture;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TwoFactorAtomicityTest {
	private static RedisFixture db;
	private static final String KEY = "mugsun:2fa:tok-a";

	@BeforeAll
	static void start() throws Exception {
		db = new RedisFixture();
	}

	@AfterAll
	static void stop() {
		if (db != null) db.close();
	}

	private int concurrent(TwoFactorService service, String code, int count) throws Exception {
		var ready = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(count)) {
			var results = new ArrayList<Future<Integer>>();
			for (int n = 0; n < count; n++) {
				results.add(pool.submit(() -> {
					ready.await();
					try {
						assertThat(service.verify("tok-a", code)).isEqualTo(7L);
						return 1;
					} catch (ServiceException rejected) {
						return 0;
					}
				}));
			}
			ready.countDown();
			int winners = 0;
			for (var result : results) winners += result.get(10, TimeUnit.SECONDS);
			return winners;
		}
	}

	@Test
	void matchingCodeConsumedOnceAndParallelFailuresKeepOriginalExpiry() throws Exception {
		var service = new TwoFactorService(db.redis, null, null, null);
		db.redis.opsForValue().set(KEY, "7:v1:0", Duration.ofSeconds(15));
		assertThat(concurrent(service, "s1", 4)).isZero();
		assertThat(db.redis.opsForValue().get(KEY)).isEqualTo("7:v1:4");
		assertThat(db.redis.getExpire(KEY, TimeUnit.MILLISECONDS)).isBetween(1L, 15000L);
		assertThat(concurrent(service, "v1", 10)).isOne();
		assertThat(db.redis.hasKey(KEY)).isFalse();
		db.redis.opsForValue().set(KEY, "7:v1:0", Duration.ofSeconds(15));
		assertThat(concurrent(service, "s1", 8)).isZero();
		assertThat(db.redis.hasKey(KEY)).isFalse();
	}

	@Test
	void externalCheckUsesOneLeaseAndCannotRestoreExpiredChallenge() throws Exception {
		var totp = mock(TotpService.class);
		var service = new TwoFactorService(db.redis, null, null, null, totp);
		db.redis.opsForValue().set(KEY, "7:TOTP:0", Duration.ofSeconds(15));
		when(totp.verifyForLogin(7L, "v1")).thenReturn(true);
		assertThat(concurrent(service, "v1", 8)).isOne();
		verify(totp).verifyForLogin(7L, "v1");
		db.redis.opsForValue().set(KEY, "7:TOTP:0", Duration.ofSeconds(15));
		assertThatThrownBy(() -> service.verify("tok-a", "s1")).isInstanceOf(ServiceException.class);
		assertThat(db.redis.opsForValue().get(KEY)).isEqualTo("7:TOTP:1");
		when(totp.verifyForLogin(7L, "s1")).thenAnswer(i -> {
			db.redis.delete(KEY);
			return true;
		});
		assertThatThrownBy(() -> service.verify("tok-a", "s1")).isInstanceOf(ServiceException.class);
		assertThat(db.redis.hasKey(KEY)).isFalse();
	}

	@Test
	void abandonedLeaseCanBeReclaimedAndAttemptsRemainBounded() {
		var service = new TwoFactorService(db.redis, null, null, null, mock(TotpService.class));
		db.redis.opsForValue().set(KEY, "7:TOTP:4:s1:1", Duration.ofSeconds(15));
		assertThatThrownBy(() -> service.verify("tok-a", "v1")).isInstanceOf(ServiceException.class);
		assertThat(db.redis.hasKey(KEY)).isFalse();
	}
}
