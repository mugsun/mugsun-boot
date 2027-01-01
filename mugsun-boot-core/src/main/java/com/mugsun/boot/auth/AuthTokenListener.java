package com.mugsun.boot.auth;

import com.mugsun.boot.auth.spi.AuthAccountPort.SessionEpochAdvanced;
import org.springframework.context.event.EventListener;
import cn.dev33.satoken.stp.StpUtil;

import cn.dev33.satoken.listener.SaTokenEventCenter;
import cn.dev33.satoken.listener.SaTokenListenerForSimple;
import com.mugsun.boot.websocket.WsMessageSender;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;

/**
 * Sa-Token 会话终局监听：登出/被踢/被替换时同步回收该端 refresh 会话并断开其推送连接。
 * <p>下沉到框架事件层统一回收，确保所有直接调用 {@code StpUtil.kickout/logout} 的路径都会同步失效 refresh，
 * 避免被踢会话仍能换发新 access。回调内禁止再调用任何 StpUtil 注销类 API（防事件递归）；删除 Redis 记录与关推送均吞异常防反噬主流程。
 */
@Component
public class AuthTokenListener extends SaTokenListenerForSimple {

	private static final Logger log = LoggerFactory.getLogger(AuthTokenListener.class);

	private final AuthTokenSessionService authTokenSessionService;
	private final WsMessageSender wsMessageSender;
	private static final int MAX_PENDING = 4096;
	private final LinkedHashMap<Long, SessionEpochAdvanced> pending = new LinkedHashMap<>();

	public AuthTokenListener(AuthTokenSessionService authTokenSessionService, WsMessageSender wsMessageSender) {
		this.authTokenSessionService = authTokenSessionService;
		this.wsMessageSender = wsMessageSender;
	}

	@EventListener
	public void onEpochAdvanced(SessionEpochAdvanced event) {
		synchronizeEpoch(event, true);
	}

	private void synchronizeEpoch(SessionEpochAdvanced event, boolean initial) {
		boolean retry = false;
		try {
			authTokenSessionService.revokeBefore(event.userId(), event.epoch());
		} catch (RuntimeException ex) {
			retry = true;
			log.warn("会话版本同步失败 errorType={}", ex.getClass().getSimpleName());
		}
		// 延迟重试只按版本撤销，不能再次踢掉此后新登录的终端。注销由注销流程负责首次踢出。
		if (initial && !event.cancelled()) {
			try {
				StpUtil.kickout(event.userId());
			} catch (RuntimeException ex) {
				retry = true;
				log.warn("会话踢出失败 errorType={}", ex.getClass().getSimpleName());
			}
		}
		try {
			String reason = event.cancelled() ? "账号已注销" : "您的账号已被强制下线";
			if (wsMessageSender instanceof WsMessageSender.EpochAware sender) {
				sender.closeBeforeEpoch(event.userId(), event.epoch(), reason);
			} else if (!initial || !event.cancelled()) {
				wsMessageSender.closeUser(event.userId(), null, reason);
			}
		} catch (RuntimeException ex) {
			retry = true;
			log.warn("会话关闭广播失败 errorType={}", ex.getClass().getSimpleName());
		}
		synchronized (pending) {
			var queued = pending.get(event.userId());
			if (queued != null && queued.epoch() > event.epoch()) {
				return;
			}
			pending.remove(event.userId());
			if (retry) {
				if (pending.size() >= MAX_PENDING) {
					pending.pollFirstEntry();
					log.warn("待同步会话已达上限，最早的会话将由版本缓存到期后复核");
				}
				pending.put(event.userId(), event);
			}
		}
	}

	@Scheduled(fixedDelay = 5000)
	public void retryPendingEpochs() {
		List<SessionEpochAdvanced> batch;
		synchronized (pending) {
			batch = pending.values().stream().limit(128).toList();
		}
		for (var event : batch) {
			synchronizeEpoch(event, false);
		}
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
