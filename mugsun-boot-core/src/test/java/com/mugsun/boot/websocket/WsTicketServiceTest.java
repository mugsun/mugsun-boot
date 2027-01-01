package com.mugsun.boot.websocket;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.support.TestJson;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** WS 一次性票据：签发长度、TTL、原子消费、并发重放拒绝、损坏数据容错与生产大 Long 同构反序列化。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WsTicketServiceTest {

	@Mock
	private StringRedisTemplate redis;
	@Mock
	private ValueOperations<String, String> values;

	private final Map<String, String> store = new HashMap<>();
	private final Map<String, Duration> ttls = new HashMap<>();
	@Mock
	private com.mugsun.boot.auth.spi.SessionEpochPort sessions;
	private WsTicketService service;

	@BeforeEach
	void setUp() {
		when(sessions.currentEpoch(org.mockito.ArgumentMatchers.anyLong())).thenReturn(1L);
		store.clear();
		ttls.clear();
		when(redis.opsForValue()).thenReturn(values);
		when(values.get(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));
		doAnswer(inv -> {
			store.put(inv.getArgument(0), inv.getArgument(1));
			ttls.put(inv.getArgument(0), inv.getArgument(2));
			return null;
		}).when(values).set(anyString(), anyString(), any(Duration.class));
		when(redis.delete(anyString())).thenAnswer(inv -> store.remove(inv.getArgument(0)) != null);
		service = new WsTicketService(redis, TestJson.prodJsonMapper(), sessions);
	}

	@Test
	void consumeOnceThenGoneAndChecksTicketLengthAndTtl() {
		String ticket = service.issue(42L, "000000", "web", "access-xyz");
		assertThat(ticket).hasSize(40).matches("[A-Za-z0-9]{40}");
		assertThat(ttls.get("mugsun:ws:ticket:" + ticket)).isEqualTo(Duration.ofSeconds(WsTicketService.TICKET_TTL_SECONDS));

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
		assertThat(service.consume("   ")).isNull();
	}

	@Test
	void consumesTicketWhenObjectMapperSerializesSnowflakeLongAsString() {
		WsTicketService prodService = new WsTicketService(redis, TestJson.prodJsonMapper(), sessions);
		long snowflakeUid = 117511537009000132L;
		String ticket = prodService.issue(snowflakeUid, null, null, null);
		assertThat(store.get("mugsun:ws:ticket:" + ticket)).contains("\"117511537009000132\"");

		WsTicketService.TicketMeta meta = prodService.consume(ticket);
		assertThat(meta).isNotNull();
		assertThat(meta.userId()).isEqualTo(snowflakeUid);
		assertThat(meta.tenantId()).isNull();
		assertThat(meta.deviceType()).isNull();
		assertThat(meta.accessToken()).isNull();
	}

	@Test
	void concurrentDeleteRaceReturnsNull() {
		String ticket = service.issue(7L, "000000", "web", "tok");
		when(redis.delete("mugsun:ws:ticket:" + ticket)).thenReturn(false);

		assertThat(service.consume(ticket)).isNull();
	}

	@Test
	void corruptedJsonOrInvalidUserIdInRedisReturnsNull() {
		store.put("mugsun:ws:ticket:bad-json", "{not-json");
		assertThat(service.consume("bad-json")).isNull();

		store.put("mugsun:ws:ticket:missing-uid", "{\"tenantId\":\"000000\"}");
		assertThat(service.consume("missing-uid")).isNull();

		store.put("mugsun:ws:ticket:missing-uid-with-epoch", "{\"tenantId\":\"000000\",\"epoch\":1}");
		assertThat(service.consume("missing-uid-with-epoch")).isNull();

		store.put("mugsun:ws:ticket:bad-uid", "{\"userId\":\"not-a-number\"}");
		assertThat(service.consume("bad-uid")).isNull();

		store.put("mugsun:ws:ticket:bad-uid-with-epoch", "{\"userId\":\"not-a-number\",\"epoch\":1}");
		assertThat(service.consume("bad-uid-with-epoch")).isNull();
	}

	@Test
	void writeJsonFailureThrowsIllegalStateException() throws Exception {
		ObjectMapper broken = mock(ObjectMapper.class);
		when(broken.writeValueAsString(any())).thenThrow(new JacksonException("boom") {});
		WsTicketService failing = new WsTicketService(redis, broken, sessions);

		assertThatThrownBy(() -> failing.issue(1L, "000000", "web", "tok"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("票据元数据序列化失败");
	}
}
