package com.mugsun.boot.system;

import com.mugsun.boot.system.entity.SysSmsCode;
import com.mugsun.boot.system.mapper.SysSmsCodeMapper;
import com.mugsun.boot.system.mapper.SysSmsMapper;
import com.mugsun.boot.system.service.SmsService;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 短信验证码的校验：手机号或验证码为空时不查库、直接不通过；对上了才通过并作废 */
class SmsVerifyCodeTest {

	private static final String PHONE = "13800000000";

	private final SysSmsCodeMapper codeMapper = mock(SysSmsCodeMapper.class);

	private final SmsService service =
		new SmsService(codeMapper, mock(SysSmsMapper.class), mock(StringRedisTemplate.class));

	@Test
	void blankCodeNeverPassesAndNeverQueries() {
		for (String code : new String[] {null, "", "   "}) {
			assertThat(service.verifyCode(PHONE, code)).as("code=[%s]", code).isFalse();
		}
		verifyNoInteractions(codeMapper);
	}

	@Test
	void blankPhoneNeverPassesAndNeverQueries() {
		for (String phone : new String[] {null, "", "   "}) {
			assertThat(service.verifyCode(phone, "123456")).as("phone=[%s]", phone).isFalse();
		}
		verifyNoInteractions(codeMapper);
	}

	@Test
	void wrongCodeDoesNotPass() {
		when(codeMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);

		assertThat(service.verifyCode(PHONE, "123456")).isFalse();
	}

	@Test
	void matchingCodePassesAndIsBurned() {
		SysSmsCode rec = new SysSmsCode();
		rec.setId(9L);
		when(codeMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(rec);

		assertThat(service.verifyCode(PHONE, "123456")).isTrue();

		verify(codeMapper).deleteById(9L);
	}

	@Test
	void cancelCodeIsIsolatedInRedisAndCannotBeSatisfiedByLoginTable() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		org.springframework.data.redis.core.ValueOperations<String, String> ops =
			mock(org.springframework.data.redis.core.ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		SmsService isolated = new SmsService(codeMapper, mock(SysSmsMapper.class), redis);

		// 登录表有码时，purpose=cancel 绝不放行
		SysSmsCode loginRec = new SysSmsCode();
		loginRec.setId(10L);
		when(codeMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(loginRec);
		when(ops.get("mugsun:sms:code:cancel:" + PHONE)).thenReturn(null);
		assertThat(isolated.verifyCode(PHONE, "123456", com.mugsun.boot.common.sms.SmsGateway.PURPOSE_CANCEL)).isFalse();
		verifyNoInteractions(codeMapper);

		// 独立 cancel 键命中且原子删除成功才放行；二次重放返回 false
		when(ops.get("mugsun:sms:code:cancel:" + PHONE)).thenReturn("654321");
		when(redis.delete("mugsun:sms:code:cancel:" + PHONE)).thenReturn(true, false);
		assertThat(isolated.verifyCode(PHONE, "000000", com.mugsun.boot.common.sms.SmsGateway.PURPOSE_CANCEL)).isFalse();
		assertThat(isolated.verifyCode(PHONE, "654321", com.mugsun.boot.common.sms.SmsGateway.PURPOSE_CANCEL)).isTrue();
		assertThat(isolated.verifyCode(PHONE, "654321", com.mugsun.boot.common.sms.SmsGateway.PURPOSE_CANCEL)).isFalse();
		// 非法用途一律拒绝
		assertThat(isolated.verifyCode(PHONE, "654321", "other")).isFalse();
	}
}
