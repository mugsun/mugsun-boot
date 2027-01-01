package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.system.service.ParamService;
import com.mugsun.boot.track.controller.TrackCollectController;
import com.mugsun.boot.track.entity.TrackApp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TrackCollectBatchTest {

	private final TrackEventConsumer consumer = mock(TrackEventConsumer.class);
	private final ParamService params = mock(ParamService.class);
	private final TrackIngestMetrics metrics = mock(TrackIngestMetrics.class);
	private final TrackIntegrationHealth health = mock(TrackIntegrationHealth.class);
	private final StringRedisTemplate redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
	private TrackCollectController controller;

	@BeforeEach
	void setUp() {
		TrackAppService apps = mock(TrackAppService.class);
		TrackApp app = new TrackApp();
		app.setAppKey("app");
		when(apps.findCollectable("app")).thenReturn(Optional.of(app));
		when(params.getValue(TrackConstants.PARAM_BATCH_MAX)).thenReturn("2");
		when(redis.opsForValue().setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
		when(consumer.offer(any())).thenReturn(true);
		var service = new TrackIngestService(apps, mock(TrackEventDefService.class), consumer, params, redis, metrics, health);
		controller = new TrackCollectController(service, apps, null, null, null, null, params, health);
	}

	@Test
	void rejectsEntireOversizeBatchBeforeClaimingEventIds() throws Exception {
		when(params.getValue(TrackConstants.PARAM_BATCH_MAX)).thenReturn("50");
		assertThat(collect(100, 413)).isEqualTo(Map.of("accepted", 0, "received", 0, "batchMax", 50));
		verifyNoInteractions(consumer);
		verify(redis.opsForValue(), never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
		verify(metrics).dropped("batch_too_large", 100);
		verify(health).rejected(eq("app"), eq(TrackRejectReason.BATCH_TOO_LARGE), anyString());
	}

	@Test
	void acceptsExactLimitAndReportsOnlyActualOffers() throws Exception {
		assertThat(collect(2, 200)).isEqualTo(Map.of("accepted", 2, "received", 2, "rejected", 0));
		verify(consumer, times(2)).offer(any());
	}

	@Test
	void duplicateIsNotCountedAsEnqueuedAndReportedAsRejected() throws Exception {
		when(redis.opsForValue().setIfAbsent(anyString(), anyString(), any(Duration.class)))
			.thenReturn(true, false);
		assertThat(collect(2, 200)).isEqualTo(Map.of("accepted", 1, "received", 1, "rejected", 1));
		verify(consumer).offer(any());
	}

	@Test
	void allRejectedBatchReturnsTerminal200WithZeroAcceptedAndFullRejected() throws Exception {
		when(redis.opsForValue().setIfAbsent(anyString(), anyString(), any(Duration.class)))
			.thenReturn(false, false);
		assertThat(collect(2, 200)).isEqualTo(Map.of("accepted", 0, "received", 0, "rejected", 2));
		verifyNoInteractions(consumer);
	}

	@Test
	void queuePressureReturns503AndTheExactAcceptedCount() throws Exception {
		when(consumer.offer(any())).thenReturn(true, false);
		assertThat(collect(2, 503)).isEqualTo(Map.of("accepted", 1, "received", 1));
		verify(metrics).received(1);
		verify(health).record("app", Map.of(TrackRejectReason.QUEUE_FULL, 1L), Map.of());
		verify(health, never()).rejected(eq("app"), eq(TrackRejectReason.QUEUE_FULL), any());
		verify(redis).execute(eq(TrackDedupLease.FINISH),
			eq(List.of(TrackConstants.IDEMPOTENT_KEY_PREFIX + "app:e1")), anyString(), eq("0"));
	}

	private Object collect(int count, int status) throws Exception {
		List<Object> events = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			events.add(Map.of("event_id", "e" + i, "event", "click", "session_id", "s",
				"distinct_id", "d", "ts", System.currentTimeMillis()));
		}
		var request = new MockHttpServletRequest("POST", "/track/collect");
		request.setContent(new ObjectMapper().writeValueAsBytes(Map.of("app_key", "app", "events", events)));
		var response = controller.collect(request);
		assertThat(response.getStatusCode().value()).isEqualTo(status);
		assertThat(response.getBody().getCode()).isEqualTo(status);
		return response.getBody().getData();
	}
}
