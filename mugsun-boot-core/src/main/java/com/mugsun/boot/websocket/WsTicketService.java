package com.mugsun.boot.websocket;

import com.mugsun.boot.auth.spi.SessionEpochPort;

import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * WebSocket 一次性握手票据：登录态换票（TTL 5 分钟），握手时原子消费（用后即焚）。
 * 票据绑定 userId + 租户 + 设备类型 + 当前 access token；拦截器凭票据内的 access token
 * 复核会话仍有效才放行，长效 access token 本身不再出现在 WS URL 查询串中。
 */
@Service
public class WsTicketService {

	private static final Logger log = LoggerFactory.getLogger(WsTicketService.class);

	/** 票据有效期（秒）：仅覆盖「换票 → 浏览器建连」窗口 */
	public static final long TICKET_TTL_SECONDS = 300L;

	private static final String TICKET_PREFIX = "mugsun:ws:ticket:";
	private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
	private static final SecureRandom RANDOM = new SecureRandom();

	private final StringRedisTemplate redis;
	private final ObjectMapper objectMapper;
	private final SessionEpochPort sessions;

	public WsTicketService(StringRedisTemplate redis, ObjectMapper objectMapper, SessionEpochPort sessions) {
		this.sessions = sessions;
		this.redis = redis;
		this.objectMapper = objectMapper;
	}

	/** 票据元数据（绑定签发时的登录会话） */
	public record TicketMeta(Long userId, String tenantId, String deviceType, String accessToken, long sessionEpoch) {
	}

	/** 签发一次性票据（登录态调用；同一会话可多次换票，各自独立一次性、互不影响） */
	public String issue(Long userId, String tenantId, String deviceType, String accessToken) {
		String ticket = randomStr(40);
		Map<String, Object> meta = new LinkedHashMap<>();
		meta.put("userId", userId);
		meta.put("epoch", sessions.currentEpoch(userId));
		meta.put("tenantId", tenantId);
		meta.put("deviceType", deviceType);
		meta.put("accessToken", accessToken);
		redis.opsForValue().set(TICKET_PREFIX + ticket, writeJson(meta), Duration.ofSeconds(TICKET_TTL_SECONDS));
		log.debug("WS ticket action=issued tenantId={} ttlSeconds={}", tenantId, TICKET_TTL_SECONDS);
		return ticket;
	}

	/**
	 * 原子消费：先读出再删除，只有删成功的调用方拿到元数据（并发重用时仅一方成功）；
	 * 不存在/已消费/已过期返回 null。
	 */
	public TicketMeta consume(String ticket) {
		if (ticket == null || ticket.isBlank()) {
			return null;
		}
		String key = TICKET_PREFIX + ticket;
		String json = redis.opsForValue().get(key);
		if (json == null) {
			return null;
		}
		Boolean removed = redis.delete(key);
		if (!Boolean.TRUE.equals(removed)) {
			return null;
		}
		Map<String, Object> meta = readJsonQuietly(json);
		Long userId = toLong(meta.get("userId"));
		Long epoch = toLong(meta.get("epoch"));
		if (userId == null || epoch == null || epoch < 1) {
			return null;
		}
		log.debug("WS ticket action=consumed tenantId={}", meta.get("tenantId"));
		return new TicketMeta(userId, toStr(meta.get("tenantId")), toStr(meta.get("deviceType")),
			toStr(meta.get("accessToken")), epoch);
	}

	/** 兼容生产全局 ObjectMapper（Long 序列化为 String 防 JS 精度丢失）与默认 ObjectMapper（Number） */
	private static Long toLong(Object v) {
		if (v instanceof Number n) {
			return n.longValue();
		}
		if (v == null) {
			return null;
		}
		try {
			return Long.valueOf(v.toString().trim());
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private String randomStr(int len) {
		StringBuilder sb = new StringBuilder(len);
		for (int i = 0; i < len; i++) {
			sb.append(CHARS.charAt(RANDOM.nextInt(CHARS.length())));
		}
		return sb.toString();
	}

	private String writeJson(Map<String, Object> map) {
		try {
			return objectMapper.writeValueAsString(map);
		} catch (Exception e) {
			throw new IllegalStateException("票据元数据序列化失败", e);
		}
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> readJsonQuietly(String json) {
		try {
			Map<String, Object> parsed = objectMapper.readValue(json, Map.class);
			return parsed != null ? parsed : Map.of();
		} catch (Exception e) {
			return Map.of();
		}
	}

	private static String toStr(Object v) {
		return v == null || v.toString().isBlank() ? null : v.toString();
	}
}
