package com.mugsun.boot.websocket;

import com.mugsun.boot.auth.spi.SessionEpochPort;

import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.common.constant.WsConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.WebSocketSessionDecorator;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 本节点在线会话表：sessionId / userId 双索引；全部下行经装饰会话串行化发送（超时 + 缓冲上限保护）。
 * 集群下各节点只持有本机连接，跨节点投递经 Redis 扇出（见 WsRedisMessageListener）。
 */
@Component
public class WsSessionManager {

	private static final Logger log = LoggerFactory.getLogger(WsSessionManager.class);

	/** sessionId → 装饰会话 */
	private final ConcurrentHashMap<String, WebSocketSession> idSessions = new ConcurrentHashMap<>();
	/** userId → 该用户各端会话（多端在线） */
	private final ConcurrentHashMap<Long, CopyOnWriteArrayList<WebSocketSession>> userSessions = new ConcurrentHashMap<>();

	private final ObjectMapper objectMapper;

	private final SessionEpochPort sessions;

	public WsSessionManager(ObjectMapper objectMapper, SessionEpochPort sessions) {
		this.sessions = sessions;
		this.objectMapper = objectMapper;
	}

	/** 连接建立：包装为并发安全会话（发送串行化 + 超时/缓冲保护）后登记双索引 */
	private boolean current(WebSocketSession session) {
		var attrs = session.getAttributes();
		try {
			if (attrs.get(WsConstants.ATTR_USER_ID) instanceof Long uid
				&& attrs.get(WsConstants.ATTR_SESSION_EPOCH) instanceof Long epoch
				&& epoch > 0 && epoch == sessions.currentEpoch(uid)) {
				return true;
			}
		} catch (RuntimeException ex) {
			log.warn("读取推送会话版本失败 errorType={}", ex.getClass().getSimpleName());
		}
		String json = serialize(WsFrame.of(WsConstants.FORCE_OFFLINE, Map.of("reason", "登录已失效，请重新登录")));
		if (json == null || sendQuietly(session, json)) {
			closeAndRemove(session, CloseStatus.NORMAL);
		}
		return false;
	}

	public void add(WebSocketSession session) {
		// 装饰器超时参数为 int，常量按毫秒语义保留 long
		WebSocketSession decorated = new ConcurrentWebSocketSessionDecorator(
			session, (int) WsConstants.SEND_TIMEOUT_MS, WsConstants.SEND_BUFFER_BYTES);
		if (!current(decorated)) {
			return;
		}
		String sid = session.getId();
		Object userId = session.getAttributes().get(WsConstants.ATTR_USER_ID);
		if (userId instanceof Long uid) {
			userSessions.compute(uid, (id, sessions) -> {
				var current = sessions == null ? new CopyOnWriteArrayList<WebSocketSession>() : sessions;
				WebSocketSession previous = idSessions.put(sid, decorated);
				if (previous != null) {
					current.remove(previous);
				}
				current.add(decorated);
				traceIndex("add", uid, sid, current.size());
				return current;
			});
		} else {
			idSessions.put(sid, decorated);
		}
	}

	/** 连接关闭/异常：摘除双索引（按 sessionId 匹配，容忍重复调用） */
	public void remove(WebSocketSession session) {
		String sid = session.getId();
		Object userId = session.getAttributes().get(WsConstants.ATTR_USER_ID);
		if (userId instanceof Long uid) {
			userSessions.computeIfPresent(uid, (id, sessions) -> {
				WebSocketSession current = idSessions.get(sid);
				// 延迟到达的关闭回调不能删除同一编号的新连接。
				if (current != null && WebSocketSessionDecorator.unwrap(current) == WebSocketSessionDecorator.unwrap(session)) {
					idSessions.remove(sid, current);
					sessions.remove(current);
					traceIndex("remove", uid, sid, sessions.size());
				}
				return sessions.isEmpty() ? null : sessions;
			});
		} else {
			idSessions.computeIfPresent(sid, (id, current) ->
				WebSocketSessionDecorator.unwrap(current) == WebSocketSessionDecorator.unwrap(session) ? null : current);
		}
	}

	private void traceIndex(String op, long uid, String sid, int count) {
		log.debug("ws.index op={} uid={} sid={} userCount={} totalCount={}", op, uid, sid, count, idSessions.size());
	}

	/** 心跳应答：经装饰会话串行发出，避免与下行推送并发写冲突 */
	public void pong(String sessionId) {
		WebSocketSession session = idSessions.get(sessionId);
		if (session != null && current(session)) {
			sendQuietly(session, WsConstants.PONG);
		}
	}

	/** 推给指定用户的全部在线端 */
	public void sendToUser(Long userId, WsFrame frame) {
		List<WebSocketSession> list = userId == null ? null : userSessions.get(userId);
		if (list == null) {
			return;
		}
		String json = serialize(frame);
		if (json == null) {
			return;
		}
		for (WebSocketSession session : list) {
			sendQuietly(session, json);
		}
	}

	/** 推给指定租户的全部在线连接（按握手时写入的租户属性匹配） */
	public void sendToTenantUsers(String tenantId, WsFrame frame) {
		if (tenantId == null) {
			return;
		}
		String json = serialize(frame);
		if (json == null) {
			return;
		}
		for (WebSocketSession session : idSessions.values()) {
			if (tenantId.equals(session.getAttributes().get(WsConstants.ATTR_TENANT_ID))) {
				sendQuietly(session, json);
			}
		}
	}

	/** 推给本节点全部在线连接 */
	public void sendToAll(WsFrame frame) {
		String json = serialize(frame);
		if (json == null) {
			return;
		}
		for (WebSocketSession session : idSessions.values()) {
			sendQuietly(session, json);
		}
	}

	/** 强制下线：先发强制下线帧再关闭；tokenValue 非空按令牌踢单端，否则按 userId 踢全端 */
	public void closeUserSessions(Long userId, String tokenValue, String reason) {
		closeUserSessions(userId, tokenValue, reason, null);
	}

	void closeUserSessions(Long userId, String tokenValue, String reason, Long beforeEpoch) {
		List<WebSocketSession> targets;
		if (tokenValue != null && !tokenValue.isBlank()) {
			targets = idSessions.values().stream()
				.filter(s -> tokenValue.equals(s.getAttributes().get(WsConstants.ATTR_TOKEN_VALUE)))
				.toList();
		} else if (userId != null) {
			List<WebSocketSession> list = userSessions.get(userId);
			targets = list == null ? List.of() : List.copyOf(list);
		} else {
			return;
		}
		if (targets.isEmpty()) {
			return;
		}
		String json = serialize(
			WsFrame.of(WsConstants.FORCE_OFFLINE, Map.of("reason", reason == null ? "" : reason)));
		for (WebSocketSession session : targets) {
			if (beforeEpoch != null && session.getAttributes().get(WsConstants.ATTR_SESSION_EPOCH) instanceof Long epoch
				&& epoch >= beforeEpoch) {
				continue;
			}
			if (json == null || sendQuietly(session, json)) {
				closeAndRemove(session, CloseStatus.NORMAL);
			}
		}
	}

	/** 发送失败先关闭传输，再摘除索引，避免遗留不可达的长连接。 */
	private boolean sendQuietly(WebSocketSession session, String text) {
		try {
			if (!session.isOpen()) {
				remove(session);
				return false;
			}
			session.sendMessage(new TextMessage(text));
			return true;
		} catch (Exception e) {
			log.debug("ws.send sid={} error={}", session.getId(), e.getClass().getSimpleName());
			closeAndRemove(session, CloseStatus.SERVER_ERROR);
			return false;
		}
	}

	private void closeAndRemove(WebSocketSession session, CloseStatus status) {
		try {
			session.close(status);
		} catch (Exception e) {
			log.debug("ws.close sid={} error={}", session.getId(), e.getClass().getSimpleName());
		} finally {
			remove(session);
		}
	}

	private String serialize(WsFrame frame) {
		try {
			return objectMapper.writeValueAsString(frame);
		} catch (Exception e) {
			log.warn("推送帧序列化失败 type={}", frame == null ? null : frame.getType(), e);
			return null;
		}
	}
}
