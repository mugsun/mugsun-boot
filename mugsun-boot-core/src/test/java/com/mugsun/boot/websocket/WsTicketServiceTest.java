package com.mugsun.boot.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** WS 一次性票据：签发后仅可消费一次，重复消费与未知票据一律拒绝。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WsTicketServiceTest {

	@Mock
	private StringRedisTemplate redis;
	@Mock
	private ValueOperations<String, String> values;

	private final Map<String, String> store = new HashMap<>();
	private WsTicketService service;

	@BeforeEach
	void setUp() {
		store.clear();
		when(redis.opsForValue()).thenReturn(values);
		when(values.get(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));
		doAnswer(inv -> {
			store.put(inv.getArgument(0), inv.getArgument(1));
			return null;
		}).when(values).set(anyString(), anyString(), any(Duration.class));
		when(redis.delete(anyString())).thenAnswer(inv -> store.remove(inv.getArgument(0)) != null);
		service = new WsTicketService(redis, new ObjectMapper());
	}

	@Test
	void consumeOnceThenGone() {
		String ticket = service.issue(42L, "000000", "web", "access-xyz");

		WsTicketService.TicketMeta meta = service.consume(ticket);
		assertThat(meta).isNotNull();
		assertThat(meta.userId()).isEqualTo(42L);
		assertThat(meta.tenantId()).isEqualTo("000000");
		assertThat(meta.deviceType()).isEqualTo("web");
		assertThat(meta.accessToken()).isEqualTo("access-xyz");

		// 一次性：第二次消费（含并发重放）必须被拒
		assertThat(service.consume(ticket)).isNull();
	}

	@Test
	void unknownAndBlankTicketsRejected() {
		assertThat(service.consume("no-such-ticket")).isNull();
		assertThat(service.consume(null)).isNull();
		assertThat(service.consume("")).isNull();
	}
}
