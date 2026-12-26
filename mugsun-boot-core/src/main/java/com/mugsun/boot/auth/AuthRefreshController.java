package com.mugsun.boot.auth;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.websocket.WsTicketService;
import com.mugsun.core.tool.api.R;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话续期与推送换票端点：
 * <ul>
 *   <li>{@code POST /auth/refresh}：公开端点，持 refreshToken 轮换换发新 access+refresh（旧值用后失效；盗用判定与宽限在服务层）</li>
 *   <li>{@code POST /auth/ws-ticket}：登录态端点，用当前 access 会话换一次性短时 WS 票据（绑定用户/租户/设备/当前 access）</li>
 * </ul>
 */
@RestController
@RequestMapping("/auth")
public class AuthRefreshController {

	private final AuthTokenSessionService authTokenSessionService;
	private final WsTicketService wsTicketService;

	public AuthRefreshController(AuthTokenSessionService authTokenSessionService, WsTicketService wsTicketService) {
		this.authTokenSessionService = authTokenSessionService;
		this.wsTicketService = wsTicketService;
	}

	/** 刷新令牌轮换：响应 {token, refreshToken, expiresIn} 与初次登录同形（客户端只认新的一对替换旧的） */
	@PostMapping("/refresh")
	public R<Map<String, Object>> refresh(@RequestBody(required = false) Map<String, String> body,
										  HttpServletRequest request) {
		String presented = body == null ? null : body.get("refreshToken");
		AuthTokenSessionService.TokenPair pair = authTokenSessionService.rotate(presented, request);
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("token", pair.token());
		data.put("refreshToken", pair.refreshToken());
		data.put("expiresIn", pair.expiresIn());
		return R.data(data);
	}

	/** WS 换票：以当前登录会话签发一次性短时 ticket（浏览器直连 WS 时拼在 query 中，拦截器消费后即焚） */
	@PostMapping("/ws-ticket")
	@SaCheckLogin
	public R<Map<String, Object>> wsTicket() {
		String tenantId = null;
		Object tenant = StpUtil.getSession().get(TenantContext.TENANT_SESSION_KEY);
		if (tenant != null) {
			tenantId = tenant.toString();
		}
		if (tenantId == null || tenantId.isBlank()) {
			tenantId = TenantContext.current();
		}
		String ticket = wsTicketService.issue(StpUtil.getLoginIdAsLong(), tenantId,
			StpUtil.getLoginDeviceType(), StpUtil.getTokenValue());
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("ticket", ticket);
		data.put("expiresIn", WsTicketService.TICKET_TTL_SECONDS);
		return R.data(data);
	}
}
