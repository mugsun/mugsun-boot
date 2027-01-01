package com.mugsun.boot.websocket;

import com.mugsun.boot.auth.spi.SessionEpochPort;

import com.mugsun.boot.common.constant.WsConstants;
import com.mugsun.boot.support.TestJson;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class WsSessionManagerTest {

	private final SessionEpochPort sessions = mock(SessionEpochPort.class);
	private final WsSessionManager manager = new WsSessionManager(TestJson.prodJsonMapper(), sessions);

	@org.junit.jupiter.api.BeforeEach
	void initialEpoch() {
		when(sessions.currentEpoch(7L)).thenReturn(1L);
	}

	@Test
	void missedBroadcastClosesBothHeartbeatAndReconnect() throws Exception {
		var old = session("s1");
		var handler = new MessageWebSocketHandler(manager, false);
		handler.afterConnectionEstablished(old);
		when(sessions.currentEpoch(7L)).thenReturn(2L);
		handler.handleTextMessage(old, new TextMessage(WsConstants.PING));
		var reconnect = session("s1");
		handler.afterConnectionEstablished(reconnect);
		for (var ws : java.util.List.of(old, reconnect)) {
			verify(ws).sendMessage(org.mockito.ArgumentMatchers.argThat(msg ->
				msg instanceof TextMessage text && text.getPayload().contains(WsConstants.FORCE_OFFLINE)));
			verify(ws).close(CloseStatus.NORMAL);
		}
	}
	private final WsFrame frame = WsFrame.of("v1", "v2");

	private WebSocketSession session(String sid) {
		var session = mock(WebSocketSession.class);
		when(session.getId()).thenReturn(sid);
		when(session.getAttributes()).thenReturn(Map.of(WsConstants.ATTR_USER_ID, 7L, WsConstants.ATTR_SESSION_EPOCH, 1L));
		when(session.isOpen()).thenReturn(true);
		return session;
	}

	@Test
	void delayedRedisCloseOnlyDisconnectsEarlierEpochs() throws Exception {
		var old = session("s1");
		manager.add(old);
		var fresh = session("s2");
		when(sessions.currentEpoch(7L)).thenReturn(2L);
		when(fresh.getAttributes()).thenReturn(Map.of(WsConstants.ATTR_USER_ID, 7L, WsConstants.ATTR_SESSION_EPOCH, 2L));
		manager.add(fresh);
		var json = TestJson.prodJsonMapper();
		var redis = mock(StringRedisTemplate.class);
		var listener = new WsRedisMessageListener(json, manager);
		when(redis.convertAndSend(eq(WsConstants.REDIS_CHANNEL), anyString())).thenAnswer(inv -> {
			String payload = inv.getArgument(1);
			listener.onMessage(new DefaultMessage(new byte[0], payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)), null);
			return 1L;
		});
		var sender = new RedisWsMessageSender(redis, json);
		sender.closeBeforeEpoch(7L, 2L, "v1");
		verify(old).close(CloseStatus.NORMAL);
		verify(fresh, never()).close(any());
	}

	@Test
	void disconnectRacingReconnectKeepsNewTransportReachable() throws Exception {
		try (var pool = Executors.newFixedThreadPool(2)) {
			for (int i = 0; i < 50; i++) {
				var old = session("old");
				var next = session("new");
				manager.add(old);
				var ready = new CountDownLatch(2);
				var start = new CountDownLatch(1);
				var disconnect = pool.submit(() -> {
					ready.countDown();
					assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
					manager.remove(old);
					return null;
				});
				var reconnect = pool.submit(() -> {
					ready.countDown();
					assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
					manager.add(next);
					return null;
				});
				assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
				start.countDown();
				disconnect.get(5, TimeUnit.SECONDS);
				reconnect.get(5, TimeUnit.SECONDS);
				manager.sendToUser(7L, frame);
				verify(next).sendMessage(any(TextMessage.class));
				manager.closeUserSessions(7L, null, "done");
				verify(next).close(CloseStatus.NORMAL);
				verify(old, never()).sendMessage(any());
			}
		}
	}

	@Test
	void lateCloseCannotDetachReplacementWithSameId() throws Exception {
		var old = session("s1");
		var next = session("s1");
		manager.add(old);
		manager.add(next);
		manager.remove(old);
		manager.pong("s1");
		manager.sendToUser(7L, frame);
		verify(next, times(2)).sendMessage(any());
	}

	@Test
	void failedSendClosesTransportAndDetachesBothIndexesEvenIfCloseFails() throws Exception {
		var broken = session("s1");
		doThrow(new IOException("send")).when(broken).sendMessage(any());
		doThrow(new IOException("close")).when(broken).close(any());
		manager.add(broken);
		manager.sendToUser(7L, frame);
		verify(broken).close(CloseStatus.SERVER_ERROR);
		manager.pong("s1");
		manager.sendToUser(7L, frame);
		verify(broken).sendMessage(any());
	}
}
