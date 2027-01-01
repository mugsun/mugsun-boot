package com.mugsun.boot.websocket;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.constant.WsConstants;
import com.mugsun.boot.tenant.TenantValidator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 握手只认一次性 ticket 且复核其绑定 access 仍有效；长效 token 直连（?token=）必须被拒。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WsHandshakeInterceptorTest {

	@Mock
	private TenantValidator tenantValidator;
	@Mock
	private WsTicketService wsTicketService;
	@Mock
	private ServerHttpResponse response;
	@Mock
	private WebSocketHandler handler;

	private MockedStatic<StpUtil> stp;
	private WsHandshakeInterceptor interceptor;

	@BeforeEach
	void setUp() {
		stp = mockStatic(StpUtil.class);
		when(tenantValidator.validate(anyString())).thenReturn(null);
		interceptor = new WsHandshakeInterceptor(tenantValidator, wsTicketService);
	}

	@AfterEach
	void tearDown() {
		stp.close();
	}

	private ServerHttpRequest requestWithQuery(String query) {
		ServerHttpRequest request = org.mockito.Mockito.mock(ServerHttpRequest.class);
		when(request.getURI()).thenReturn(URI.create("http://localhost" + WsConstants.WS_PATH
			+ (query == null ? "" : "?" + query)));
		return request;
	}

	private WsTicketService.TicketMeta validMeta() {
		return new WsTicketService.TicketMeta(42L, "000000", "web", "access-xyz", 1L);
	}

	@Test
	void validTicketWithLiveSessionHandshakeOk() {
		when(wsTicketService.consume("good-ticket")).thenReturn(validMeta());
		stp.when(() -> StpUtil.getLoginIdByToken("access-xyz")).thenReturn(42L);
		Map<String, Object> attrs = new HashMap<>();

		boolean ok = interceptor.beforeHandshake(requestWithQuery("ticket=good-ticket"), response, handler, attrs);

		assertThat(ok).isTrue();
		assertThat(attrs.get(WsConstants.ATTR_SESSION_EPOCH)).isEqualTo(1L);
		assertThat(attrs.get(WsConstants.ATTR_USER_ID)).isEqualTo(42L);
		assertThat(attrs.get(WsConstants.ATTR_TENANT_ID)).isEqualTo("000000");
		// 属性放真实 access（按端踢线/登出断连仍按 token 匹配），不再是 URL 里的长效令牌
		assertThat(attrs.get(WsConstants.ATTR_TOKEN_VALUE)).isEqualTo("access-xyz");
		verify(response, never()).setStatusCode(any());
	}

	@Test
	void legacyTokenParamDirectConnectRejected() {
		// 旧直连形态：URL 带长效 access token、无 ticket —— consume(null) 为空必须拒（下线证明）
		when(wsTicketService.consume(anyString())).thenReturn(null);
		when(wsTicketService.consume(null)).thenReturn(null);
		Map<String, Object> attrs = new HashMap<>();

		boolean ok = interceptor.beforeHandshake(requestWithQuery("token=access-xyz"), response, handler, attrs);

		assertThat(ok).isFalse();
		assertThat(attrs).isEmpty();
		verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
	}

	@Test
	void consumedOrUnknownTicketRejected() {
		when(wsTicketService.consume("used-ticket")).thenReturn(null);
		boolean ok = interceptor.beforeHandshake(requestWithQuery("ticket=used-ticket"), response, handler,
			new HashMap<>());
		assertThat(ok).isFalse();
		verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
	}

	@Test
	void ticketBoundAccessLoggedOutRejected() {
		when(wsTicketService.consume("good-ticket")).thenReturn(validMeta());
		stp.when(() -> StpUtil.getLoginIdByToken("access-xyz")).thenReturn(null);

		boolean ok = interceptor.beforeHandshake(requestWithQuery("ticket=good-ticket"), response, handler,
			new HashMap<>());
		assertThat(ok).isFalse();
		verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
	}

	@Test
	void disabledTenantRejected() {
		when(wsTicketService.consume("good-ticket")).thenReturn(validMeta());
		stp.when(() -> StpUtil.getLoginIdByToken("access-xyz")).thenReturn(42L);
		when(tenantValidator.validate("000000")).thenReturn("租户已停用");

		boolean ok = interceptor.beforeHandshake(requestWithQuery("ticket=good-ticket"), response, handler,
			new HashMap<>());
		assertThat(ok).isFalse();
		verify(response).setStatusCode(HttpStatus.FORBIDDEN);
	}
}
