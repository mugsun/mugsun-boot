package com.mugsun.boot.auth;

import cn.dev33.satoken.listener.SaTokenEventCenter;
import cn.dev33.satoken.listener.SaTokenListenerForSimple;
import com.mugsun.boot.websocket.WsMessageSender;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Sa-Token 会话终局监听：登出/被踢/被替换时同步回收该端 refresh 会话并断开其推送连接。
 * <p>此前各调用点直接 {@code StpUtil.kickout/logout} 不经过登录服务，refresh 若只在登录/登出端点回收，
 * 被踢用户的 refresh 仍能换发新 access —— 本监听把回收下沉到框架事件层，所有现存与将来的踢线路径自动覆盖。
 * 回调内禁止再调用任何 StpUtil 注销类 API（防事件递归）；删除 Redis 记录与关推送均吞异常防反噬主流程。
 */
@Component
public class AuthTokenListener extends SaTokenListenerForSimple {

	private static final Logger log = LoggerFactory.getLogger(AuthTokenListener.class);

	private final AuthTokenSessionService authTokenSessionService;
	private final WsMessageSender wsMessageSender;

	public AuthTokenListener(AuthTokenSessionService authTokenSessionService, WsMessageSender wsMessageSender) {
		this.authTokenSessionService = authTokenSessionService;
		this.wsMessageSender = wsMessageSender;
	}

	/** 注册进事件中心（starter 若已自动收集本 bean 先摘除再注册，保证有且仅有一份） */
	@PostConstruct
	public void register() {
		SaTokenEventCenter.removeListener(getClass());
		if (!SaTokenEventCenter.hasListener(this)) {
			SaTokenEventCenter.registerListener(this);
		}
	}

	@Override
	public void doLogout(String loginType, Object loginId, String tokenValue) {
		afterTerminal(tokenValue, "已登出");
	}

	@Override
	public void doKickout(String loginType, Object loginId, String tokenValue) {
		afterTerminal(tokenValue, "您的账号已被强制下线");
	}

	@Override
	public void doReplaced(String loginType, Object loginId, String tokenValue) {
		afterTerminal(tokenValue, "会话已被新登录替换");
	}

	private void afterTerminal(String tokenValue, String closeReason) {
		if (tokenValue == null || tokenValue.isBlank()) {
			return;
		}
		try {
			authTokenSessionService.revokeByAccessToken(tokenValue);
		} catch (Exception e) {
			log.warn("回收 refresh 会话失败 token={}", mask(tokenValue), e);
		}
		try {
			wsMessageSender.closeUser(null, tokenValue, closeReason);
		} catch (Exception e) {
			log.warn("断开推送会话失败 token={}", mask(tokenValue), e);
		}
	}

	private static String mask(String token) {
		return token.length() <= 8 ? "***" : token.substring(0, 4) + "****" + token.substring(token.length() - 4);
	}
}
