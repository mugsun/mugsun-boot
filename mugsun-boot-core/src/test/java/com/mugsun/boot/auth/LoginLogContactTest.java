package com.mugsun.boot.auth;

import com.mugsun.boot.auth.lock.LoginLockStore;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.client.spi.ClientPolicy;
import com.mugsun.boot.common.sms.SmsGateway;
import com.mugsun.boot.demo.LogDataSourceRouter;
import com.mugsun.boot.log.LoginLogService;
import com.mugsun.boot.log.controller.SysLoginLogController;
import com.mugsun.boot.log.entity.SysLoginLog;
import com.mugsun.boot.log.mapper.SysLoginLogMapper;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoginLogContactTest {

	@org.junit.jupiter.api.Test
	void phoneLikeAccountAndNonstandardSmsInputRemainMasked() {
		var sink = mock(com.mugsun.boot.log.spi.LoginLogSink.class);
		var locks = new LoginLockService(null, null);
		var login = new AuthLoginService(null, null, locks, sink, null, null, null, null, null,
			mock(IpRegionService.class), null, null);
		var req = new MockHttpServletRequest();
		login.saveLoginLog("13812345678", req, "s1", "v1", 0, "v1", "password");
		login.saveSmsFailure("v1", req, "s1", "v1");
		var entries = ArgumentCaptor.forClass(com.mugsun.boot.log.spi.LoginLogEntry.class);
		verify(sink, times(2)).record(entries.capture());
		assertThat(entries.getAllValues().getFirst().username()).isEqualTo("138****5678");
		assertThat(entries.getAllValues().getFirst().lockKeyHash()).isEqualTo(locks.keyOf("v1", "13812345678"));
		assertThat(entries.getValue().username()).isEqualTo("***");
	}
	@ParameterizedTest
	@CsvSource({"true,true", "true,false", "false,true", "false,false"})
	void smsFailuresPreserveOpaqueLockReferenceForBothClients(boolean web, boolean verified) {
		String phone = "13812345678";
		var mapper = mock(SysLoginLogMapper.class);
		var store = mock(LoginLockStore.class);
		var locks = new LoginLockService(mock(SecurityPolicyService.class), store);
		var sink = new LoginLogService(mapper, new LogDataSourceRouter(false, null));
		var accounts = mock(AuthAccountPort.class);
		var login = new AuthLoginService(accounts, null, locks, sink, null, null, null, null, null,
			mock(IpRegionService.class), null, null);
		var sms = mock(SmsGateway.class);
		when(sms.verifyCode(phone, "v1")).thenReturn(verified);
		var req = new MockHttpServletRequest();
		req.setRemoteAddr("127.0.0.1");
		var controller = new AuthController(accounts, null, locks, login, null, null, sms, null, null, null,
			null, null, null, null, null, null, null, null, null, null);
		assertThatThrownBy(() -> {
			if (web) {
				controller.smsLogin(Map.of("phone", phone, "code", "v1"), req);
			} else {
				login.loginBySms(phone, "v1", null, mock(ClientPolicy.class), req, sms);
			}
		}).isInstanceOf(ServiceException.class);
		var capture = ArgumentCaptor.forClass(SysLoginLog.class);
		verify(mapper).insertSelective(capture.capture());
		var row = capture.getValue();
		String key = locks.keyOf("phone", phone);
		assertThat(row.getUsername()).isEqualTo("138****5678");
		assertThat(row.getLockKeyHash()).isEqualTo(key).doesNotContain(phone);
		assertThat(TestJson.prodJsonMapper().writeValueAsString(row)).doesNotContain(key, phone);
		when(mapper.selectOneById(7L)).thenReturn(row);
		when(store.findLockedKeys(java.util.List.of(key))).thenReturn(Set.of(key));
		var logs = new SysLoginLogController(mapper, locks);
		try (var tenant = mockStatic(TenantContext.class)) {
			logs.detail(7L);
			assertThat(row.getLocked()).isTrue();
			logs.unlock(Map.of("id", 7L));
			verify(store).deleteLock(key);
		}
	}
}
