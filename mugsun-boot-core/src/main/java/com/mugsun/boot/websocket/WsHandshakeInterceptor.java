package com.mugsun.boot.websocket;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.constant.WsConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;

/**
 * 握手鉴权：只认一次性短时 ticket（登录态经换票端点签发、TTL 5 分钟、绑定 userId+租户+设备类型+当前 access）。
 * 长效 access token 直连（?token=）已下线：不再从查询串读取并校验。
 * 校验通过才把用户/租户/真实 access（供按端踢线与登出断连）写入会话属性；无效/已消费/会话已失效一律拒绝。
 */
@Component
public class WsHandshakeInterceptor implements HandshakeInterceptor {

	private static final Logger log = LoggerFactory.getLogger(WsHandshakeInterceptor.class);

	private final com.mugsun.boot.tenant.TenantValidator tenantValidator;
	private final WsTicketService wsTicketService;

	public WsHandshakeInterceptor(com.mugsun.boot.tenant.TenantValidator tenantValidator,
								  WsTicketService wsTicketService) {
		this.tenantValidator = tenantValidator;
		this.wsTicketService = wsTicketService;
	}

	@Override
	public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
								   WebSocketHandler wsHandler, Map<String, Object> attributes) {
		String ticket = UriComponentsBuilder.fromUri(request.getURI()).build()
			.getQueryParams().getFirst(WsConstants.TICKET_PARAM);
		WsTicketService.TicketMeta meta = wsTicketService.consume(ticket);
		if (meta == null || meta.userId() == null || meta.accessToken() == null || meta.accessToken().isBlank()) {
			log.debug("WS handshake result=rejected status=401 reason=invalid-ticket");
			response.setStatusCode(HttpStatus.UNAUTHORIZED);
			return false;
		}
		// 票据里绑定的 access 必须仍是该用户的有效登录会话（被踢/登出/过期后拒绝，防票据脱离会话生命周期）
		Object loginId = StpUtil.getLoginIdByToken(meta.accessToken());
		if (loginId == null || !String.valueOf(meta.userId()).equals(loginId.toString())) {
			log.debug("WS handshake result=rejected status=401 reason=invalid-session tenantId={}", meta.tenantId());
			response.setStatusCode(HttpStatus.UNAUTHORIZED);
			return false;
		}
		attributes.put(WsConstants.ATTR_USER_ID, meta.userId());
		attributes.put(WsConstants.ATTR_SESSION_EPOCH, meta.sessionEpoch());
		String tenantId = meta.tenantId();
		if (tenantId != null && !tenantId.isBlank()) {
			// 握手即校验租户生命周期：停用/过期/已删租户的用户连接一律拒绝（防停用租户持续收推送）
			String tenantInvalid = tenantValidator.validate(tenantId);
			if (tenantInvalid != null) {
				log.debug("WS handshake result=rejected status=403 reason=invalid-tenant tenantId={}", tenantId);
				response.setStatusCode(HttpStatus.FORBIDDEN);
				return false;
			}
			attributes.put(WsConstants.ATTR_TENANT_ID, tenantId);
		}
		attributes.put(WsConstants.ATTR_TOKEN_VALUE, meta.accessToken());
		return true;
	}

	@Override
	public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
							   WebSocketHandler wsHandler, Exception exception) {
	}
}
