package com.mugsun.boot.auth;

import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.stp.parameter.SaLoginParameter;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.common.constant.AuthConstants;
import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.tenant.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

@Component
class SaAccessSessions {
	void login(String access, AuthAccount user, String tenantId, String clientId, long accessTimeout,
								  HttpServletRequest request) {
		String sessionTenant = tenantId == null || tenantId.isBlank() ? user.tenantId() : tenantId;
		StpUtil.login(user.id(), new SaLoginParameter()
			.setToken(access)
			.setDeviceType(clientId)
			.setTimeout(accessTimeout)
			.setActiveTimeout(AuthTokenSessionService.ACTIVE_TIMEOUT_SECONDS)
			.setTerminalExtra(MonitorConstants.TERMINAL_EXTRA_IP, ClientIpResolver.clientIp(request))
			.setTerminalExtra(MonitorConstants.TERMINAL_EXTRA_UA, truncateUa(request)));
		StpUtil.getSession().set(TenantContext.TENANT_SESSION_KEY, sessionTenant);
		StpUtil.getSession().set(AuthConstants.MUST_CHANGE_PASSWORD_SESSION_KEY,
			com.mugsun.boot.security.SecurityPolicyService.isMustChangePassword(user.mustChangePassword()));
		if (!access.equals(StpUtil.getTokenValue())) {
			throw new IllegalStateException("会话标识与预留值不一致");
		}
	}

	private String truncateUa(HttpServletRequest request) {
		String ua = request == null ? null : request.getHeader("User-Agent");
		return ua != null && ua.length() > MonitorConstants.UA_MAX_LEN
			? ua.substring(0, MonitorConstants.UA_MAX_LEN) : ua;
	}

	long remaining(String access, Long uid) {
		Object loginId = StpUtil.getLoginIdByToken(access);
		return uid.toString().equals(String.valueOf(loginId)) ? StpUtil.getTokenTimeout(access) : 0L;
	}

	void logout(String access) {
		StpUtil.logoutByTokenValue(access);
	}
}
