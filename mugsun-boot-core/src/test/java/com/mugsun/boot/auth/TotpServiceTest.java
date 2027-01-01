package com.mugsun.boot.auth;

import com.mugsun.boot.auth.entity.SysUserMfa;
import com.mugsun.boot.auth.mapper.SysUserMfaMapper;
import com.mugsun.boot.common.sms.SmsGateway;
import com.mugsun.boot.config.SecurityConfig;
import com.mugsun.boot.mail.spi.MailSendPort;
import com.mugsun.boot.security.KdfBoundedPasswordEncoder;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.support.TestJson;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RFC 6238 TOTP 双因子认证、防重放烧毁与 Argon2id 一次性恢复码单元测试（覆盖 100% PITest 变异）。
 * 遵循 ProdJacksonTestGuardTest 约定，使用 {@link TestJson#prodObjectMapper()}。
 */
class TotpServiceTest {

	private SysUserMfaMapper mfaMapper;
	private StringRedisTemplate redis;
	private ValueOperations<String, String> ops;
	private Map<String, String> redisStore;
	private AtomicReference<SysUserMfa> storedRow;
	private PasswordEncoder passwordEncoder;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		mfaMapper = mock(SysUserMfaMapper.class);
		redis = mock(StringRedisTemplate.class);
		ops = mock(ValueOperations.class);
		redisStore = new HashMap<>();
		storedRow = new AtomicReference<>();

		when(redis.opsForValue()).thenReturn(ops);
		when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(inv -> {
			String key = inv.getArgument(0);
			String val = inv.getArgument(1);
			if (redisStore.containsKey(key)) {
				return false;
			}
			redisStore.put(key, val);
			return true;
		});
		when(ops.get(anyString())).thenAnswer(inv -> redisStore.get(inv.getArgument(0)));
		org.mockito.Mockito.doAnswer(inv -> {
			redisStore.put(inv.getArgument(0), inv.getArgument(1));
			return null;
		}).when(ops).set(anyString(), anyString(), any(Duration.class));
		when(redis.delete(anyString())).thenAnswer(inv -> redisStore.remove(inv.getArgument(0)) != null);

		when(mfaMapper.selectOneByQuery(any())).thenAnswer(inv -> storedRow.get());
		when(mfaMapper.insert(any(SysUserMfa.class))).thenAnswer(inv -> {
			SysUserMfa entity = inv.getArgument(0);
			entity.setId(9001L);
			entity.setCreateTime(LocalDateTime.of(2026, 1, 1, 0, 0));
			entity.setUpdateTime(LocalDateTime.of(2026, 1, 1, 0, 0));
			entity.setIsDeleted(0);
			storedRow.set(entity);
			return 1;
		});
		when(mfaMapper.update(any(SysUserMfa.class))).thenAnswer(inv -> {
			storedRow.set(inv.getArgument(0));
			return 1;
		});
		when(mfaMapper.deleteById(any())).thenAnswer(inv -> {
			storedRow.set(null);
			return 1;
		});

		SecurityConfig securityConfig = new SecurityConfig();
		passwordEncoder = securityConfig.passwordEncoder(new KdfBoundedPasswordEncoder(4, Duration.ofSeconds(2)));
	}

	@Test
	@DisplayName("RFC 6238 Appendix B 标准测试向量与 RFC 4648 Base32 编解码精确匹配")
	void matchesRfc6238TestVector() {
		byte[] rfcSecret = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
		// RFC 4226 Appendix D counter 0..2 + RFC 6238 Appendix B (SHA1) 全部 6 组向量
		assertThat(TotpService.computeTotp(rfcSecret, 0L)).isEqualTo("755224");
		assertThat(TotpService.computeTotp(rfcSecret, 59L / 30L)).isEqualTo("287082");
		assertThat(TotpService.computeTotp(rfcSecret, 2L)).isEqualTo("359152");
		assertThat(TotpService.computeTotp(rfcSecret, 1111111109L / 30L)).isEqualTo("081804");
		assertThat(TotpService.computeTotp(rfcSecret, 1111111111L / 30L)).isEqualTo("050471");
		assertThat(TotpService.computeTotp(rfcSecret, 1234567890L / 30L)).isEqualTo("005924");
		assertThat(TotpService.computeTotp(rfcSecret, 2000000000L / 30L)).isEqualTo("279037");
		assertThat(TotpService.computeTotp(rfcSecret, 20000000000L / 30L)).isEqualTo("353130");

		assertThatThrownBy(() -> TotpService.computeTotp(null, 1L)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> TotpService.computeTotp(new byte[0], 1L)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> TotpService.computeTotp(rfcSecret, -1L)).isInstanceOf(IllegalArgumentException.class);

		String encoded = TotpService.encodeBase32(rfcSecret);
		assertThat(encoded).isEqualTo("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
		assertThat(TotpService.decodeBase32(encoded)).isEqualTo(rfcSecret);
		assertThat(TotpService.decodeBase32(" gezdgnbv gy3tqojq gezdgnbv gy3tqojq=== ")).isEqualTo(rfcSecret);
		assertThat(TotpService.computeTotpForSecret(encoded, 59L)).isEqualTo("287082");

		// RFC 4648 非 5 字节倍数的无填充大写编码与往返解码 + 边界字符校验（A/Z/2/7 合法，@/[/1/8 非法）
		assertThat(TotpService.encodeBase32("f".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MY");
		assertThat(TotpService.encodeBase32("foo".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXW6");
		assertThat(TotpService.encodeBase32("foobar".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXW6YTBOI");
		assertThat(TotpService.decodeBase32("MZXW6YTBOI")).isEqualTo("foobar".getBytes(StandardCharsets.US_ASCII));
		assertThat(TotpService.decodeBase32("AZ27")).isNotEmpty();
		for (String bad : List.of("INVALID!0189", "AB@C", "AB[C", "AB1C", "AB8C")) {
			assertThatThrownBy(() -> TotpService.decodeBase32(bad))
				.as("非法 Base32: %s", bad)
				.isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Test
	@DisplayName("setup → confirm → 重放阻断 → 一次性恢复码原子烧毁 → disable 全闭环")
	void fullLifecycleReplayBlockAndRecoveryBurn() {
		Instant t0 = Instant.ofEpochSecond(1_700_000_010L);
		Clock clock0 = Clock.fixed(t0, ZoneOffset.UTC);
		TotpService service = new TotpService(mfaMapper, redis, passwordEncoder, TestJson.prodJsonMapper(), clock0);

		assertThat(service.isTotpActive()).isTrue();
		assertThat(service.isTotpEnabled(null)).isFalse();
		assertThat(service.isTotpEnabled(42L)).isFalse();
		assertThat(service.status(42L))
			.containsEntry("enabled", false)
			.containsEntry("remainingRecoveryCodes", 0)
			.containsEntry("verifiedTime", null);

		Map<String, Object> setup = service.setup(42L, "000000", " alice ");
		String secret = (String) setup.get("secret");
		String uri = (String) setup.get("otpauthUri");
		assertThat(secret).hasSize(32).doesNotMatch("^A+$");
		assertThat(setup)
			.containsEntry("issuer", "Mugsun")
			.containsEntry("period", 30L)
			.containsEntry("digits", 6);
		assertThat(uri).isEqualTo(
			"otpauth://totp/Mugsun:alice?secret=" + secret + "&issuer=Mugsun&algorithm=SHA1&digits=6&period=30");
		assertThat(storedRow.get().getUserId()).isEqualTo(42L);
		assertThat(storedRow.get().getTenantId()).isEqualTo("000000");
		assertThat(storedRow.get().getMfaType()).isEqualTo(TotpService.MFA_TYPE_TOTP);
		assertThat(storedRow.get().getSecret()).isEqualTo(secret);
		assertThat(storedRow.get().getEnabled()).isEqualTo(0);
		assertThat(service.isTotpEnabled(42L)).isFalse();

		// 未确认前再次 setup 应覆盖旧密钥、重置 enabled=0、清空历史状态并 sanitizeForUpdate
		storedRow.get().setEnabled(null);
		storedRow.get().setRecoveryCodes("[\"stale\"]");
		storedRow.get().setVerifiedTime(LocalDateTime.of(2025, 1, 1, 0, 0));
		storedRow.get().setCreateTime(LocalDateTime.of(2025, 1, 1, 0, 0));
		Map<String, Object> reSetup = service.setup(42L, "  ", "  ");
		String reSecret = (String) reSetup.get("secret");
		assertThat(reSecret).hasSize(32).doesNotMatch("^A+$").isNotEqualTo(secret);
		assertThat((String) reSetup.get("otpauthUri")).startsWith("otpauth://totp/Mugsun:42?secret=" + reSecret);
		assertThat(storedRow.get().getSecret()).isEqualTo(reSecret);
		assertThat(storedRow.get().getEnabled()).isEqualTo(0);
		assertThat(storedRow.get().getRecoveryCodes()).isNull();
		assertThat(storedRow.get().getVerifiedTime()).isNull();
		assertThat(storedRow.get().getCreateTime()).isNull();
		assertThat(storedRow.get().getUpdateTime()).isNull();
		assertThat(storedRow.get().getIsDeleted()).isNull();
		secret = reSecret;

		// 验证 queryWrapper 按 user_id + mfa_type + id DESC 查询
		ArgumentCaptor<QueryWrapper> qCaptor = ArgumentCaptor.forClass(QueryWrapper.class);
		verify(mfaMapper, atLeastOnce()).selectOneByQuery(qCaptor.capture());
		String sql = qCaptor.getValue().toSQL();
		assertThat(sql).contains("user_id").contains("mfa_type").containsIgnoringCase("ORDER BY")
			.containsIgnoringCase("DESC");

		storedRow.get().setCreateTime(LocalDateTime.of(2026, 2, 2, 0, 0));
		String confirmCode = TotpService.computeTotpForSecret(secret, t0.getEpochSecond());
		Map<String, Object> confirmed = service.confirm(42L, confirmCode);
		assertThat(confirmed.get("enabled")).isEqualTo(true);
		@SuppressWarnings("unchecked")
		List<String> recoveryCodes = (List<String>) confirmed.get("recoveryCodes");
		assertThat(recoveryCodes).hasSize(10).allSatisfy(rc -> assertThat(rc).matches("^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$"));
		assertThat(storedRow.get().getRecoveryCodes()).contains("{argon2}$argon2id$");
		assertThat(storedRow.get().getVerifiedTime()).isEqualTo(LocalDateTime.now(clock0));
		assertThat(storedRow.get().getCreateTime()).isNull();
		assertThat(service.isTotpEnabled(42L)).isTrue();
		assertThat(service.status(42L))
			.containsEntry("enabled", true)
			.containsEntry("remainingRecoveryCodes", 10)
			.containsEntry("verifiedTime", LocalDateTime.now(clock0));

		// 验证重放键与精确 90s TTL
		long step0 = Math.floorDiv(t0.getEpochSecond(), 30L);
		verify(ops).setIfAbsent(eq(TotpService.REPLAY_KEY_PREFIX + "42:" + step0), eq("1"), eq(Duration.ofSeconds(90)));

		// 同一 30 秒步长内重放刚用过的动态码必须被 Redis 原子键拦截
		assertThat(service.verifyForLogin(42L, confirmCode)).isFalse();

		// 容差 ±1 步长（-30s 与 +30s）均可通过，±2 步长（-60s / +60s）被拒绝
		String prevCode = TotpService.computeTotpForSecret(secret, t0.minusSeconds(30).getEpochSecond());
		String nextCode = TotpService.computeTotpForSecret(secret, t0.plusSeconds(30).getEpochSecond());
		String tooOld = TotpService.computeTotpForSecret(secret, t0.minusSeconds(60).getEpochSecond());
		String tooNew = TotpService.computeTotpForSecret(secret, t0.plusSeconds(60).getEpochSecond());
		assertThat(service.verifyForLogin(42L, tooOld)).isFalse();
		assertThat(service.verifyForLogin(42L, tooNew)).isFalse();
		assertThat(service.verifyForLogin(42L, " " + prevCode + " ")).isTrue();
		assertThat(service.verifyForLogin(42L, prevCode)).isFalse();
		// +1 步长（delta = +ALLOWED_DRIFT_STEPS）在 t0 时刻也必须通过，且立刻防重放
		assertThat(service.verifyForLogin(42L, nextCode)).isTrue();
		assertThat(service.verifyForLogin(42L, nextCode)).isFalse();

		// 下一个 30 秒步长再往后 +1 步（t0+60s）的新码正常通过，再次重放仍被拒
		Instant t1 = t0.plusSeconds(30);
		TotpService serviceNextStep = new TotpService(
			mfaMapper, redis, passwordEncoder, TestJson.prodJsonMapper(), Clock.fixed(t1, ZoneOffset.UTC));
		assertThat(serviceNextStep.verifyForLogin(42L, tooNew)).isTrue();
		assertThat(serviceNextStep.verifyForLogin(42L, tooNew)).isFalse();

		// 一次性恢复码（支持小写、空格、去连字符）：首次验证通过并原子烧毁且 sanitizeForUpdate，二次复用失败
		storedRow.get().setCreateTime(LocalDateTime.of(2026, 3, 3, 0, 0));
		String firstRecovery = recoveryCodes.get(0);
		assertThat(serviceNextStep.verifyForLogin(42L, " " + firstRecovery.toLowerCase().replace("-", " ") + " ")).isTrue();
		assertThat(storedRow.get().getCreateTime()).isNull();
		assertThat(serviceNextStep.status(42L).get("remainingRecoveryCodes")).isEqualTo(9);
		assertThat(serviceNextStep.verifyForLogin(42L, firstRecovery)).isFalse();

		// 集成 TwoFactorService：TOTP 挑战与核验闭环
		SecurityPolicyService policy = mock(SecurityPolicyService.class);
		when(policy.isTwoFactorEnabled()).thenReturn(false);
		TwoFactorService twoFactor = new TwoFactorService(
			redis, policy, mock(MailSendPort.class), mock(SmsGateway.class), serviceNextStep);
		assertThat(twoFactor.isRequiredForUser(42L)).isTrue();
		String[] challenge = twoFactor.challenge(42L, null);
		assertThat(challenge[2]).isEqualTo("totp");
		assertThat(challenge[1]).isNull();
		when(redis.execute(org.mockito.ArgumentMatchers.<org.springframework.data.redis.core.script.RedisScript<String>>any(),
			any(java.util.List.class), any(Object[].class))).thenReturn("verify:42", "ok:42");
		Long verifiedUserId = twoFactor.verify(challenge[0], recoveryCodes.get(1));
		assertThat(verifiedUserId).isEqualTo(42L);
		assertThat(serviceNextStep.status(42L).get("remainingRecoveryCodes")).isEqualTo(8);

		// 已启用状态下禁止重复 setup / confirm
		assertThatThrownBy(() -> serviceNextStep.setup(42L, "000000", "alice")).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> serviceNextStep.confirm(42L, "123456")).isInstanceOf(ServiceException.class);

		// 错码不可停用；正确恢复码可停用并按 row.id 删除
		assertThatThrownBy(() -> serviceNextStep.disable(42L, "000000")).isInstanceOf(ServiceException.class);
		serviceNextStep.disable(42L, recoveryCodes.get(2));
		verify(mfaMapper).deleteById(9001L);
		assertThat(serviceNextStep.isTotpEnabled(42L)).isFalse();
	}

	@Test
	@DisplayName("异常分支、边界步长（step=0）、默认构造与恢复码边界全覆盖")
	void edgeCasesErrorBranchesAndBoundaries() {
		// 4 参构造与 null clock 回落
		TotpService defaultClockSvc = new TotpService(mfaMapper, redis, passwordEncoder, TestJson.prodJsonMapper());
		TotpService nullClockSvc = new TotpService(mfaMapper, redis, passwordEncoder, TestJson.prodJsonMapper(), null);
		assertThat(defaultClockSvc.isTotpEnabled(1L)).isFalse();
		assertThat(nullClockSvc.isTotpEnabled(1L)).isFalse();

		// buildOtpAuthUri：null/blank issuer 回落 Mugsun，空格转 %20
		assertThat(TotpService.buildOtpAuthUri(null, "a b", "GEZDGNBV"))
			.isEqualTo("otpauth://totp/Mugsun:a%20b?secret=GEZDGNBV&issuer=Mugsun&algorithm=SHA1&digits=6&period=30");
		assertThat(TotpService.buildOtpAuthUri("  ", "u", "GEZDGNBV"))
			.startsWith("otpauth://totp/Mugsun:u?");
		assertThat(TotpService.buildOtpAuthUri(" My Org ", "u", "GEZDGNBV"))
			.contains("otpauth://totp/My%20Org:u?")
			.contains("&issuer=My%20Org&");

		// setup 异常与 tenant/account 默认值分支
		assertThatThrownBy(() -> defaultClockSvc.setup(null, "000000", "a")).isInstanceOf(ServiceException.class);
		Map<String, Object> s1 = defaultClockSvc.setup(7L, null, null);
		assertThat(storedRow.get().getTenantId()).isEqualTo("000000");
		assertThat((String) s1.get("otpauthUri")).startsWith("otpauth://totp/Mugsun:7?");
		storedRow.set(null);
		defaultClockSvc.setup(8L, "100001", "bob");
		assertThat(storedRow.get().getTenantId()).isEqualTo("100001");
		storedRow.set(null);

		// confirm 异常分支：无记录、空密钥、空白密钥、错码
		assertThatThrownBy(() -> defaultClockSvc.confirm(7L, "123456")).isInstanceOf(ServiceException.class);
		SysUserMfa noSecret = new SysUserMfa();
		noSecret.setEnabled(0);
		storedRow.set(noSecret);
		assertThatThrownBy(() -> defaultClockSvc.confirm(7L, "123456")).isInstanceOf(ServiceException.class);
		noSecret.setSecret("   ");
		assertThatThrownBy(() -> defaultClockSvc.confirm(7L, "123456")).isInstanceOf(ServiceException.class);
		noSecret.setSecret("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
		assertThatThrownBy(() -> defaultClockSvc.confirm(7L, "000000")).isInstanceOf(ServiceException.class);

		// disable 异常分支：无记录 / 未启用
		assertThatThrownBy(() -> defaultClockSvc.disable(7L, "123456")).isInstanceOf(ServiceException.class);
		storedRow.set(null);
		assertThatThrownBy(() -> defaultClockSvc.disable(7L, "123456")).isInstanceOf(ServiceException.class);

		// verifyForLogin / verifyAndBurnTotp 边界与非法入参
		assertThat(defaultClockSvc.verifyForLogin(null, "123456")).isFalse();
		assertThat(defaultClockSvc.verifyForLogin(7L, null)).isFalse();
		assertThat(defaultClockSvc.verifyForLogin(7L, "   ")).isFalse();
		assertThat(defaultClockSvc.verifyForLogin(7L, "123456")).isFalse();
		storedRow.set(noSecret); // enabled=0
		assertThat(defaultClockSvc.verifyForLogin(7L, "123456")).isFalse();

		assertThat(defaultClockSvc.verifyAndBurnTotp(7L, null, "123456")).isFalse();
		assertThat(defaultClockSvc.verifyAndBurnTotp(7L, "  ", "123456")).isFalse();
		assertThat(defaultClockSvc.verifyAndBurnTotp(7L, "GEZDGNBV", null)).isFalse();
		assertThat(defaultClockSvc.verifyAndBurnTotp(7L, "GEZDGNBV", "12345")).isFalse();

		// step = 0 边界（epoch=0）：minStep 钳制到 0 不触发负步长异常，step=0 必须放行
		TotpService epochZeroSvc = new TotpService(
			mfaMapper, redis, passwordEncoder, TestJson.prodJsonMapper(), Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
		byte[] rfcSeed = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
		String secret = TotpService.encodeBase32(rfcSeed);
		assertThat(epochZeroSvc.verifyAndBurnTotp(9L, secret, "755224")).isTrue();
		assertThat(epochZeroSvc.verifyAndBurnTotp(9L, secret, "755224")).isFalse();

		// 恢复码长度边界：5 字符被拒，6 字符通过；null/blank/破损/null字面量 JSON 均安全返回空集
		SysUserMfa enabledRow = new SysUserMfa();
		enabledRow.setId(9002L);
		enabledRow.setEnabled(1);
		enabledRow.setSecret(secret);
		enabledRow.setRecoveryCodes(null);
		storedRow.set(enabledRow);
		assertThat(defaultClockSvc.status(7L).get("remainingRecoveryCodes")).isEqualTo(0);
		enabledRow.setRecoveryCodes("   ");
		assertThat(defaultClockSvc.status(7L).get("remainingRecoveryCodes")).isEqualTo(0);
		enabledRow.setRecoveryCodes("not-json");
		assertThat(defaultClockSvc.status(7L).get("remainingRecoveryCodes")).isEqualTo(0);
		enabledRow.setRecoveryCodes("null");
		assertThat(defaultClockSvc.status(7L).get("remainingRecoveryCodes")).isEqualTo(0);

		String sixCharHash = passwordEncoder.encode("ABCDEF");
		enabledRow.setRecoveryCodes("[\"" + sixCharHash + "\"]");
		assertThat(defaultClockSvc.verifyForLogin(7L, "ABCDE")).isFalse();
		assertThat(defaultClockSvc.verifyForLogin(7L, "ABCDEF")).isTrue();
		assertThat(defaultClockSvc.verifyForLogin(7L, "ABCDEF")).isFalse();

		// writeRecoveryHashes 序列化异常转为 IllegalStateException
		ObjectMapper brokenMapper = mock(ObjectMapper.class);
		when(brokenMapper.writeValueAsString(any())).thenThrow(new RuntimeException("boom"));
		TotpService brokenSvc = new TotpService(
			mfaMapper, redis, passwordEncoder, brokenMapper, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
		noSecret.setEnabled(0);
		noSecret.setSecret(secret);
		storedRow.set(noSecret);
		redisStore.clear();
		assertThatThrownBy(() -> brokenSvc.confirm(7L, "755224"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("序列化恢复码失败");
	}
}
