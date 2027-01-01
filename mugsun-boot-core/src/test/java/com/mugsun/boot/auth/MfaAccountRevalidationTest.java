package com.mugsun.boot.auth;

import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.client.ClientService;
import com.mugsun.boot.client.spi.ClientPolicy;
import com.mugsun.boot.common.constant.ClientConstants;
import com.mugsun.boot.log.spi.LoginLogSink;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.boot.tenant.spi.TenantLookupPort;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class MfaAccountRevalidationTest {

	private final AuthAccountPort accounts = mock(AuthAccountPort.class);
	private final TwoFactorService factors = mock(TwoFactorService.class);
	private final TenantLookupPort lookup = mock(TenantLookupPort.class);
	private final TenantValidator tenants = new TenantValidator(lookup, null);
	private final ClientPolicy client = mock(ClientPolicy.class);
	private final AuthLoginService login = spy(new AuthLoginService(accounts, null, null, mock(LoginLogSink.class),
		factors, null, tenants, null, null, mock(IpRegionService.class), null, null));

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void rechecksTenantAfterChallengeEvenWithWarmCache(boolean web) {
		var active = new TenantSnapshot("t1", "T", 1, null, null, 1, 0, null);
		var changed = new TenantSnapshot("t1", "T", web ? 0 : 1,
			web ? null : LocalDateTime.now().minusMinutes(1), null, 1, 0, null);
		when(lookup.findByCode("t1")).thenReturn(active, changed);
		assertThat(tenants.validate("t1")).isNull();
		when(factors.verify("v1", "v2")).thenReturn(7L);
		when(accounts.findById(7L)).thenReturn(account(1, "t1"));
		var request = new MockHttpServletRequest("POST", web ? "/auth/two-factor" : "/app/auth/two-factor");
		var clients = mock(ClientService.class);
		when(clients.loadClient(ClientConstants.DEFAULT_CLIENT_ID)).thenReturn(client);
		var controller = new AuthController(accounts, null, null, login, null, factors, null, null, clients, tenants,
			null, null, null, null, null, null, null, null, null, null);
		assertThatThrownBy(() -> {
			if (web) {
				controller.twoFactor(Map.of("twoFactorToken", "v1", "code", "v2"), request);
			} else {
				login.completeTwoFactor("v1", "v2", client, request);
			}
		}).isInstanceOf(ServiceException.class).hasMessage(web ? "租户已停用" : "租户已过期");
		verify(lookup, times(2)).findByCode("t1");
		verify(login, never()).issueSession(any(), any(), any());
	}

	@Test
	void missingDisabledOrTenantlessAccountsCannotFinishMfa() {
		when(factors.verify("v1", "v2")).thenReturn(7L);
		when(accounts.findById(7L)).thenReturn(null, account(0, "t1"), account(1, " "), account(1, null));
		for (int i = 0; i < 4; i++) {
			assertThatThrownBy(() -> login.completeTwoFactor("v1", "v2", client, new MockHttpServletRequest()))
				.isInstanceOf(ServiceException.class);
		}
		verifyNoInteractions(lookup);
		verify(login, never()).issueSession(any(), any(), any());
	}

	private static AuthAccount account(int status, String tenant) {
		return new AuthAccount(7L, "u", "n", null, null, null, status, tenant, 0);
	}
}
