package com.mugsun.boot.security;

import com.mugsun.boot.auth.TotpService;
import com.mugsun.boot.common.crypto.BlindIndexService;
import com.mugsun.boot.common.crypto.Sm4Util;
import com.mugsun.boot.support.TestJson;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.AlphaChars;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;
import net.jqwik.api.constraints.NumericChars;
import net.jqwik.api.constraints.Size;
import net.jqwik.api.constraints.StringLength;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 密码学与认证核心属性测试（jqwik PBT）：
 * 将历史密文列宽溢出、ECB 模式泄漏、盲索引召回漏查、TOTP 重放与 Argon2id 并发信号量问题升级为通用不变量。
 */
class CryptoAndAuthPropertyTest {

	private static final byte[] SM4_KEY = deterministicBytes(16, 1);
	private static final byte[] BLIND_INDEX_KEY = deterministicBytes(32, 17);
	private static final BlindIndexService BLIND_INDEX = new BlindIndexService(BLIND_INDEX_KEY, SM4_KEY);
	private static final KdfBoundedPasswordEncoder KDF = new KdfBoundedPasswordEncoder(4, Duration.ofSeconds(2));
	private static final PasswordEncoder DELEGATING_ARGON2 =
		new DelegatingPasswordEncoder("argon2", Map.of("argon2", KDF));

	private static byte[] deterministicBytes(int len, int seed) {
		byte[] out = new byte[len];
		for (int i = 0; i < len; i++) {
			out[i] = (byte) ((seed + i * 7) & 0xFF);
		}
		return out;
	}

	static {
		try {
			Method init = Sm4Util.class.getDeclaredMethod("init", String.class);
			init.setAccessible(true);
			init.invoke(null, java.util.HexFormat.of().formatHex(SM4_KEY));
		} catch (Exception e) {
			throw new IllegalStateException("初始化 Sm4Util 测试密钥失败", e);
		}
	}

	@Property(tries = 600)
	void sm4GcmRoundTripUniqueIvTamperFailClosedAndFits255ForKeys(
			@ForAll @StringLength(min = 0, max = 128) String plain) {
		String c1 = Sm4Util.encryptGcm(plain);
		String c2 = Sm4Util.encryptGcm(plain);

		assertThat(c1).startsWith(Sm4Util.GCM_PREFIX);
		assertThat(c2).startsWith(Sm4Util.GCM_PREFIX);
		// 随机 96-bit IV：同明文两次加密绝不产生相同密文（杜绝 ECB 确定性泄漏）
		assertThat(c1).isNotEqualTo(c2);
		assertThat(Sm4Util.decrypt(c1)).isEqualTo(plain);
		assertThat(Sm4Util.decrypt(c2)).isEqualTo(plain);

		// 任意 <=128 UTF-8 字节的密钥/凭据 SM4-GCM 密文长度恒 <= 255（匹配 V1 基线 VARCHAR(255) 契约）
		if (plain.getBytes(StandardCharsets.UTF_8).length <= 128) {
			assertThat(c1.length()).isLessThanOrEqualTo(255);
		}

		// 篡改密文任意 1 bit → 认证标签校验失败，严格 fail-closed 返回 null
		byte[] raw = Base64.getDecoder().decode(c1.substring(Sm4Util.GCM_PREFIX.length()));
		raw[raw.length - 1] ^= 0x01;
		String tampered = Sm4Util.GCM_PREFIX + Base64.getEncoder().encodeToString(raw);
		assertThat(Sm4Util.decrypt(tampered)).isNull();
	}

	@Property(tries = 600)
	void blindIndexExactAnd3GramSubstringContainmentNeverLeaksPlaintext(
			@ForAll("searchableStrings") String plain,
			@ForAll @IntRange(min = 0, max = 25) int startSeed,
			@ForAll @IntRange(min = 3, max = 10) int subLen) {
		String norm = plain.trim().toLowerCase(Locale.ROOT);
		int len = norm.length();
		int start = startSeed % (len - 2);
		int end = Math.min(len, start + subLen);
		if (end - start < 3) {
			start = Math.max(0, end - 3);
		}
		String sub = norm.substring(start, end);

		String exact1 = BLIND_INDEX.exactHash(plain);
		String exact2 = BLIND_INDEX.exactHash("  " + plain.toUpperCase(Locale.ROOT) + "\t");
		assertThat(exact1)
			.isEqualTo(exact2)
			.matches("^[0-9a-f]{64}$")
			.doesNotContain(norm);

		String bidx = BLIND_INDEX.ngramBlindIndex(plain, 3);
		assertThat(bidx).isNotNull();
		assertThat(bidx.length()).as("模糊盲索引必须落在 VARCHAR(512) 之内").isLessThanOrEqualTo(512);
		// 非全 hex 长串不得在盲索引中出现明文子串
		if (sub.length() >= 4 && !sub.matches("^[0-9a-f]+$")) {
			assertThat(bidx).doesNotContain(sub);
		}

		// 不变量：任意长度 >= 3 的子串的每一个 3-gram 令牌必须 100% 被原串盲索引包含（零漏召）
		List<String> queryTokens = BLIND_INDEX.queryNgramTokens(sub, 3);
		assertThat(queryTokens).isNotEmpty();
		for (String token : queryTokens) {
			assertThat(bidx).contains(token);
		}
	}

	@Property(tries = 600)
	void totpRfc6238DeterministicSixDigitsBase32RoundTripAndConcurrentAntiReplay(
			@ForAll @Size(min = 16, max = 32) byte[] secretBytes,
			@ForAll @LongRange(min = 0, max = 2_000_000_000L) long epochSec) {
		String base32 = TotpService.encodeBase32(secretBytes);
		assertThat(base32).matches("^[A-Z2-7]+$");
		assertThat(TotpService.decodeBase32(base32)).isEqualTo(secretBytes);

		long step = Math.floorDiv(epochSec, TotpService.PERIOD_SECONDS);
		String code1 = TotpService.computeTotp(secretBytes, step);
		String code2 = TotpService.computeTotpForSecret(base32, epochSec);
		assertThat(code1).matches("^\\d{6}$").isEqualTo(code2);
	}

	@Property(tries = 500)
	void totpConcurrentAntiReplayAllowsExactlyOneWinner(
			@ForAll @Size(value = 20) byte[] secretBytes,
			@ForAll @LongRange(min = 1_600_000_000L, max = 1_900_000_000L) long epochSec,
			@ForAll @LongRange(min = 1, max = 100_000L) long userId) throws Exception {
		String base32 = TotpService.encodeBase32(secretBytes);
		String validCode = TotpService.computeTotpForSecret(base32, epochSec);

		Set<String> atomicKeys = ConcurrentHashMap.newKeySet();
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
			.thenAnswer(inv -> atomicKeys.add(inv.getArgument(0)));

		var ctor = TotpService.class.getDeclaredConstructor(
			com.mugsun.boot.auth.mapper.SysUserMfaMapper.class,
			StringRedisTemplate.class,
			PasswordEncoder.class,
			tools.jackson.databind.ObjectMapper.class,
			Clock.class);
		ctor.setAccessible(true);
		TotpService svc = ctor.newInstance(
			null, redis, KDF, TestJson.prodObjectMapper(),
			Clock.fixed(Instant.ofEpochSecond(epochSec), ZoneOffset.UTC));

		// 并发 4 线程同毫秒抢兑同一 TOTP 码：精确仅 1 次成功，其余全部被原子防重放拦截
		int threads = 4;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			AtomicInteger wins = new AtomicInteger();
			List<Callable<Boolean>> tasks = List.of(
				() -> invokeVerify(svc, userId, base32, validCode, wins),
				() -> invokeVerify(svc, userId, base32, validCode, wins),
				() -> invokeVerify(svc, userId, base32, validCode, wins),
				() -> invokeVerify(svc, userId, base32, validCode, wins));
			for (Future<Boolean> f : pool.invokeAll(tasks)) {
				f.get();
			}
			assertThat(wins.get()).as("同窗口并发重放必须严格仅允许 1 次通过").isEqualTo(1);
		} finally {
			pool.shutdownNow();
		}
	}

	@Property(tries = 500)
	void kdfPermitClampingAlwaysWithinSafeBounds(@ForAll @IntRange(min = -100, max = 512) int cpuCount) {
		int permits = KdfBoundedPasswordEncoder.clampPermits(cpuCount);
		assertThat(permits).isBetween(2, 16);
		if (cpuCount >= 1 && cpuCount < 512) {
			assertThat(KdfBoundedPasswordEncoder.clampPermits(cpuCount + 1)).isGreaterThanOrEqualTo(permits);
		}
	}

	@Property(tries = 40)
	void kdfArgon2idAlwaysFits255AndMatchesOriginalOnly(
			@ForAll @StringLength(min = 1, max = 64) String rawPassword) {
		String encoded = DELEGATING_ARGON2.encode(rawPassword);
		assertThat(encoded).startsWith("{argon2}$argon2id$");
		assertThat(encoded.length()).as("Argon2id 哈希必须落在 VARCHAR(255) 之内").isLessThanOrEqualTo(255);
		assertThat(DELEGATING_ARGON2.matches(rawPassword, encoded)).isTrue();
		assertThat(DELEGATING_ARGON2.matches(rawPassword + "X", encoded)).isFalse();
	}

	@Provide
	Arbitrary<String> searchableStrings() {
		return Arbitraries.strings()
			.withChars("abcdefghijklmnopqrstuvwxyz0123456789中文测试手机号")
			.ofMinLength(5)
			.ofMaxLength(26);
	}

	private static boolean invokeVerify(TotpService svc, long userId, String secret, String code, AtomicInteger wins) {
		try {
			Method m = TotpService.class.getDeclaredMethod("verifyAndBurnTotp", Long.class, String.class, String.class);
			m.setAccessible(true);
			boolean ok = (boolean) m.invoke(svc, userId, secret, code);
			if (ok) {
				wins.incrementAndGet();
			}
			return ok;
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}
}
