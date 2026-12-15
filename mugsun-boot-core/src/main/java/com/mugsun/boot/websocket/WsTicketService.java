package com.mugsun.boot.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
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

	/** 票据有效期（秒）：仅覆盖「换票 → 浏览器建连」窗口 */
	public static final long TICKET_TTL_SECONDS = 300L;

	private static final String TICKET_PREFIX = "mugsun:ws:ticket:";
	private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
	private static final SecureRandom RANDOM = new SecureRandom();

	private final StringRedisTemplate redis;
	private final ObjectMapper objectMapper;

	public WsTicketService(StringRedisTemplate redis, ObjectMapper objectMapper) {
		this.redis = redis;
		this.objectMapper = objectMapper;
	}

	/** 票据元数据（绑定签发时的登录会话） */
	public record TicketMeta(Long userId, String tenantId, String deviceType, String accessToken) {
	}

	/** 签发一次性票据（登录态调用；同一会话可多次换票，各自独立一次性、互不影响） */
	public String issue(Long userId, String tenantId, String deviceType, String accessToken) {
		String ticket = randomStr(40);
		Map<String, Object> meta = new LinkedHashMap<>();
		meta.put("userId", userId);
		meta.put("tenantId", tenantId);
		meta.put("deviceType", deviceType);
		meta.put("accessToken", accessToken);
		redis.opsForValue().set(TICKET_PREFIX + ticket, writeJson(meta), Duration.ofSeconds(TICKET_TTL_SECONDS));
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
		if (meta == null) {
			return null;
		}
		Object uid = meta.get("userId");
		Long userId = uid instanceof Number n ? n.longValue() : null;
		if (userId == null) {
			return null;
		}
		return new TicketMeta(userId, toStr(meta.get("tenantId")), toStr(meta.get("deviceType")),
			toStr(meta.get("accessToken")));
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
			return objectMapper.readValue(json, Map.class);
		} catch (Exception e) {
			return null;
		}
	}

	private static String toStr(Object v) {
		return v == null || v.toString().isBlank() ? null : v.toString();
	}
}
