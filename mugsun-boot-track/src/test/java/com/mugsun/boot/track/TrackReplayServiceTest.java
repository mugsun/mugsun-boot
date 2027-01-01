package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.system.service.ParamService;
import com.mugsun.boot.track.entity.TrackApp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 会话回放摄入服务单测：gzip/明文摄入、rrweb 事件计数/时长/type=2 全量快照统计、超限/畸形拒收与配额/幂等回滚（零 Docker）。 */
class TrackReplayServiceTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private TrackAppService appService;
	private TrackReplayConsumer consumer;
	private ParamService paramService;
	private StringRedisTemplate redis;
	private ValueOperations<String, String> valueOps;
	private TrackIngestMetrics metrics;
	private TrackStorageGuard storageGuard;
	private TrackReplayService service;

	@SuppressWarnings("unchecked")
	@BeforeEach
	void setUp() {
		appService = mock(TrackAppService.class);
		consumer = mock(TrackReplayConsumer.class);
		paramService = mock(ParamService.class);
		redis = mock(StringRedisTemplate.class);
		valueOps = mock(ValueOperations.class);
		metrics = mock(TrackIngestMetrics.class);
		storageGuard = mock(TrackStorageGuard.class);
		when(redis.opsForValue()).thenReturn(valueOps);
		service = new TrackReplayService(appService, consumer, paramService, redis, metrics, storageGuard);

		TrackApp app = new TrackApp();
		app.setAppKey("ak_replay_1");
		app.setEnabled(1);
		app.setReplayEnabled(1);
		app.setTenantId("100001");
		when(appService.findCollectable("ak_replay_1")).thenReturn(Optional.of(app));
		when(valueOps.increment(anyString())).thenReturn(1L);
		when(valueOps.increment(anyString(), anyLong())).thenAnswer(inv -> inv.getArgument(1));
		when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
		when(redis.hasKey(anyString())).thenReturn(false);
		when(storageGuard.reserve(eq(TrackStorageGuard.Channel.REPLAY), anyString(), anyLong()))
			.thenReturn(mock(TrackStorageGuard.Reservation.class));
		when(consumer.offer(any(TrackReplayBlock.class))).thenReturn(true);
	}

	@Test
	void segmentsReuseZeroWithoutCollidingWithLegacyOrAnotherSegment() throws Exception {
		var seen = new HashSet<String>();
		when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
			.thenAnswer(inv -> seen.add(inv.getArgument(0)));
		var req = (ObjectNode) envelope("ak_replay_1", "sess_1", 0, false, b64("[]"));
		assertThat(service.ingest(req, "ip")).containsEntry("duplicated", false);
		req.put("segmentId", "tab-a");
		assertThat(service.ingest(req, "ip")).containsEntry("duplicated", false);
		assertThat(service.ingest(req, "ip")).containsEntry("duplicated", true);
		req.remove("segmentId");
		req.put("segment_id", "tab-b");
		assertThat(service.ingest(req, "ip")).containsEntry("duplicated", false);
		String prefix = TrackConstants.REPLAY_SEQ_KEY_PREFIX + "ak_replay_1:sess_1:";
		assertThat(seen).containsExactlyInAnyOrder(prefix + "0", prefix + "tab-a:0", prefix + "tab-b:0");
		var blocks = ArgumentCaptor.forClass(TrackReplayBlock.class);
		verify(consumer, times(3)).offer(blocks.capture());
		assertThat(blocks.getAllValues()).extracting(TrackReplayBlock::getSegmentId)
			.containsExactly("", "tab-a", "tab-b");
		for (TrackReplayBlock block : blocks.getAllValues()) {
			block.setReceivedAtMs(0);
		}
		assertThat(blocks.getAllValues()).extracting(TrackReplayStorage::blockPath)
			.containsExactly("replay/ak_replay_1/197001/sess_1/", "replay/ak_replay_1/197001/sess_1/tab-a/",
				"replay/ak_replay_1/197001/sess_1/tab-b/");
	}

	@Test
	void invalidOrAmbiguousSegmentNeverFallsBackToLegacy() throws Exception {
		var req = (ObjectNode) envelope("ak_replay_1", "sess_1", 0, false, b64("[]"));
		for (String value : new String[]{"", "../a", "a:b", "a".repeat(65)}) {
			assertStatus(400, req.put("segmentId", value));
		}
		assertStatus(400, req.put("segmentId", 1));
		assertStatus(400, req.putNull("segmentId"));
		assertStatus(400, req.put("segmentId", "a").put("segment_id", "b"));
		verify(consumer, never()).offer(any());
	}

	@Test
	void rejectsInvalidAppKeySessionIdSeqAndMissingOrOversizePayload() throws Exception {
		assertStatus(400, envelope("../bad", "sess_1", 0, true, "e30="));
		assertStatus(400, envelope("a".repeat(33), "sess_1", 0, true, "e30="));
		assertStatus(400, envelope("ak_replay_1", "../bad", 0, true, "e30="));
		assertStatus(400, envelope("ak_replay_1", "s".repeat(37), 0, true, "e30="));
		assertStatus(400, envelope("ak_replay_1", "sess_1", -1, true, "e30="));
		assertStatus(400, envelope("ak_replay_1", "sess_1", TrackConstants.REPLAY_SEQ_MAX + 1, true, "e30="));

		JsonNode noSeq = MAPPER.readTree("{\"app_key\":\"ak_replay_1\",\"session_id\":\"sess_1\",\"payload\":\"W10=\"}");
		assertStatus(400, noSeq);

		JsonNode noPayload = MAPPER.readTree("{\"app_key\":\"ak_replay_1\",\"session_id\":\"sess_1\",\"seq\":0}");
		assertStatus(400, noPayload);

		String hugeB64 = "A".repeat(TrackConstants.REPLAY_PAYLOAD_B64_MAX_LEN + 1);
		assertStatus(413, envelope("ak_replay_1", "sess_1", 0, false, hugeB64));
	}

	@Test
	void rejectsMissingDisabledAppOrAppWithReplayDisabled() throws Exception {
		when(appService.findCollectable("ak_unknown")).thenReturn(Optional.empty());
		TrackCollectException missing = assertStatus(400, envelope("ak_unknown", "sess_1", 0, false, b64("[]")));
		assertThat(missing.getReason()).isEqualTo(TrackRejectReason.APP_DISABLED);

		TrackApp noReplay = new TrackApp();
		noReplay.setAppKey("ak_noreplay");
		noReplay.setEnabled(1);
		noReplay.setReplayEnabled(0);
		when(appService.findCollectable("ak_noreplay")).thenReturn(Optional.of(noReplay));
		TrackCollectException disabled = assertStatus(400, envelope("ak_noreplay", "sess_1", 0, false, b64("[]")));
		assertThat(disabled.getReason()).isEqualTo(TrackRejectReason.REPLAY_DISABLED);
	}

	@Test
	void enforcesRateLimitAndFailsOpenWhenRateLimitRedisFails() throws Exception {
		when(paramService.getValue(TrackConstants.PARAM_RATE_LIMIT)).thenReturn("5");
		// 回放限流阈值 = collect × 2 = 10；第 11 次触发 429
		when(valueOps.increment(contains(TrackConstants.REPLAY_RATE_LIMIT_KEY_PREFIX))).thenReturn(11L);
		assertStatus(429, envelope("ak_replay_1", "sess_1", 0, false, b64("[]")));
		verify(metrics).ratelimited();

		// Redis 限流键异常时 fail-open 放行
		when(valueOps.increment(contains(TrackConstants.REPLAY_RATE_LIMIT_KEY_PREFIX)))
			.thenThrow(new RedisConnectionFailureException("redis down"));
		Map<String, Object> res = service.ingest(envelope("ak_replay_1", "sess_1", 0, false, b64("[]")), "127.0.0.1");
		assertThat(res).containsEntry("accepted", true).containsEntry("duplicated", false);
	}

	@Test
	void rejectsBannedSessionWith413AndCountsDrop() throws Exception {
		when(redis.hasKey(TrackConstants.REPLAY_BAN_KEY_PREFIX + "ak_replay_1:sess_banned")).thenReturn(true);

		assertStatus(413, envelope("ak_replay_1", "sess_banned", 1, false, b64("[]")));
		verify(metrics).dropped("replay_banned", 1);
		verify(consumer, never()).offer(any());
	}

	@Test
	void ingestsGzippedRrwebBlockAndComputesEventCountDurationAndFullSnapshots() throws Exception {
		String rrwebJson = "["
			+ "{\"type\":4,\"timestamp\":1700000001000,\"data\":{}},"
			+ "{\"type\":2,\"timestamp\":1700000001200,\"data\":{\"node\":{}}},"
			+ "{\"type\":3,\"timestamp\":1700000003500,\"data\":{}},"
			+ "{\"type\":2,\"timestamp\":1700000006000,\"data\":{\"node\":{}}}"
			+ "]";
		byte[] gz = gzip(rrwebJson.getBytes(StandardCharsets.UTF_8));
		JsonNode req = envelope("ak_replay_1", "sess_ok", 0, true, Base64.getEncoder().encodeToString(gz));

		Map<String, Object> res = service.ingest(req, "10.0.0.1");

		assertThat(res).containsEntry("accepted", true).containsEntry("duplicated", false);
		ArgumentCaptor<TrackReplayBlock> cap = ArgumentCaptor.forClass(TrackReplayBlock.class);
		verify(consumer).offer(cap.capture());
		TrackReplayBlock block = cap.getValue();
		assertThat(block.getAppKey()).isEqualTo("ak_replay_1");
		assertThat(block.getSessionId()).isEqualTo("sess_ok");
		assertThat(block.getSeq()).isEqualTo(0);
		assertThat(block.getRrwebEvents()).isEqualTo(4);
		assertThat(block.getPageCount()).as("type=2 全量快照数").isEqualTo(2);
		assertThat(block.getDurationMs()).isEqualTo(5000L);
		assertThat(block.getFirstEventTs()).isEqualTo(1700000001000L);
		assertThat(block.getLastEventTs()).isEqualTo(1700000006000L);
		assertThat(block.getDecompressedBytes()).isEqualTo(rrwebJson.getBytes(StandardCharsets.UTF_8).length);
		assertThat(block.getGzBytes()).isEqualTo(gz);
		assertThat(block.getTenantId()).isEqualTo("100001");
		verify(metrics).replayReceived(1);
	}

	@Test
	void ingestsPlainPagehideBlockAndCompressesToValidGzipForStorage() throws Exception {
		String rrwebJson = "[{\"type\":2,\"timestamp\":2000},{\"type\":3,\"timestamp\":2750}]";
		JsonNode req = envelope("ak_replay_1", "sess_plain", 3, false, b64(rrwebJson));

		Map<String, Object> res = service.ingest(req, "10.0.0.2");
		assertThat(res).containsEntry("accepted", true).containsEntry("duplicated", false);

		ArgumentCaptor<TrackReplayBlock> cap = ArgumentCaptor.forClass(TrackReplayBlock.class);
		verify(consumer).offer(cap.capture());
		TrackReplayBlock block = cap.getValue();
		assertThat(block.getRrwebEvents()).isEqualTo(2);
		assertThat(block.getPageCount()).isEqualTo(1);
		assertThat(block.getDurationMs()).isEqualTo(750L);
		// 服务端补压后的字节可完整解压回原 JSON
		assertThat(gunzipToString(block.getGzBytes())).isEqualTo(rrwebJson);
	}

	@Test
	void handlesEmptyRrwebArrayAndBlankAppTenantFallback() throws Exception {
		TrackApp blankTenantApp = new TrackApp();
		blankTenantApp.setAppKey("ak_blank_t");
		blankTenantApp.setEnabled(1);
		blankTenantApp.setReplayEnabled(1);
		blankTenantApp.setTenantId("  ");
		when(appService.findCollectable("ak_blank_t")).thenReturn(Optional.of(blankTenantApp));

		Map<String, Object> res = service.ingest(envelope("ak_blank_t", "sess_empty", 0, false, b64("[]")), "10.0.0.3");
		assertThat(res).containsEntry("accepted", true).containsEntry("duplicated", false);

		ArgumentCaptor<TrackReplayBlock> cap = ArgumentCaptor.forClass(TrackReplayBlock.class);
		verify(consumer).offer(cap.capture());
		TrackReplayBlock block = cap.getValue();
		assertThat(block.getRrwebEvents()).isEqualTo(0);
		assertThat(block.getDurationMs()).isEqualTo(0L);
		assertThat(block.getPageCount()).isEqualTo(0);
		assertThat(block.getFirstEventTs()).isEqualTo(block.getReceivedAtMs());
		assertThat(block.getLastEventTs()).isEqualTo(block.getReceivedAtMs());
		assertThat(block.getTenantId()).isEqualTo(TenantConstants.DEFAULT_TENANT_ID);
	}

	@Test
	void rejectsInvalidBase64CorruptGzipInvalidJsonAndNonArrayPayload() throws Exception {
		assertStatus(400, envelope("ak_replay_1", "sess_1", 0, true, "!!!not-base64!!!"));
		assertStatus(400, envelope("ak_replay_1", "sess_1", 0, true, b64("not-a-gzip-stream")));
		assertStatus(400, envelope("ak_replay_1", "sess_1", 0, false, b64("{broken-json")));
		assertStatus(400, envelope("ak_replay_1", "sess_1", 0, false, b64("{\"type\":2}")));
	}

	@Test
	void rejectsZipBombExceedingDecompressedBlockLimit() throws Exception {
		byte[] bomb = new byte[TrackConstants.REPLAY_BLOCK_MAX_BYTES + 64];
		Arrays.fill(bomb, (byte) ' ');
		byte[] gzBomb = gzip(bomb);
		// 压缩后体积远小于 base64 上限，触发有界 gunzip 的 413 保护
		String b64Bomb = Base64.getEncoder().encodeToString(gzBomb);
		assertThat(b64Bomb.length()).isLessThan(TrackConstants.REPLAY_PAYLOAD_B64_MAX_LEN);

		assertStatus(413, envelope("ak_replay_1", "sess_bomb", 0, true, b64Bomb));
		verify(consumer, never()).offer(any());
	}

	@Test
	void dropsDuplicateSeqBlockWithoutOfferingToConsumer() throws Exception {
		String seqKey = TrackConstants.REPLAY_SEQ_KEY_PREFIX + "ak_replay_1:sess_dup:2";
		when(valueOps.setIfAbsent(eq(seqKey), anyString(), any(Duration.class))).thenReturn(false);

		Map<String, Object> res = service.ingest(envelope("ak_replay_1", "sess_dup", 2, false, b64("[]")), "10.0.0.1");
		assertThat(res).containsEntry("accepted", true).containsEntry("duplicated", true);
		verify(metrics).replayDuplicated(1);
		verify(consumer, never()).offer(any());
	}

	@Test
	void bansSessionWhenCumulativeSizeExceedsParamLimit() throws Exception {
		when(paramService.getValue(TrackConstants.PARAM_REPLAY_SESSION_MAX)).thenReturn("50");
		when(valueOps.increment(eq(TrackConstants.REPLAY_SIZE_KEY_PREFIX + "ak_replay_1:sess_big"), anyLong()))
			.thenReturn(100L);

		assertStatus(413, envelope("ak_replay_1", "sess_big", 0, false, b64("[{\"type\":2,\"timestamp\":1}]")));
		verify(valueOps).set(eq(TrackConstants.REPLAY_BAN_KEY_PREFIX + "ak_replay_1:sess_big"),
			eq("1"), eq(Duration.ofSeconds(TrackConstants.REPLAY_KEY_TTL_SECONDS)));
		verify(metrics).dropped("replay_session_oversize", 1);
		verify(consumer, never()).offer(any());
	}

	@Test
	void failsClosedAndUnmarksSeqKeyWhenSizeAccountingRedisFails() throws Exception {
		String seqKey = TrackConstants.REPLAY_SEQ_KEY_PREFIX + "ak_replay_1:sess_err:0";
		when(valueOps.increment(eq(TrackConstants.REPLAY_SIZE_KEY_PREFIX + "ak_replay_1:sess_err"), anyLong()))
			.thenThrow(new RedisConnectionFailureException("size redis down"));

		assertStatus(503, envelope("ak_replay_1", "sess_err", 0, false, b64("[]")));
		verify(redis).execute(eq(TrackDedupLease.FINISH), eq(java.util.List.of(seqKey)), anyString(), eq("0"));
		verify(consumer, never()).offer(any());
	}

	@Test
	void unmarksSeqKeyWhenStorageQuotaRejects429() throws Exception {
		String seqKey = TrackConstants.REPLAY_SEQ_KEY_PREFIX + "ak_replay_1:sess_quota:0";
		when(storageGuard.reserve(eq(TrackStorageGuard.Channel.REPLAY), eq("ak_replay_1"), anyLong()))
			.thenThrow(new TrackCollectException(429, "配额已耗尽", TrackRejectReason.STORAGE_FULL));

		assertStatus(429, envelope("ak_replay_1", "sess_quota", 0, false, b64("[]")));
		verify(redis).execute(eq(TrackDedupLease.FINISH), eq(java.util.List.of(seqKey)), anyString(), eq("0"));
		verify(consumer, never()).offer(any());
	}

	@Test
	void releasesQuotaAndUnmarksSeqKeyWhenConsumerQueueIsFull() throws Exception {
		String seqKey = TrackConstants.REPLAY_SEQ_KEY_PREFIX + "ak_replay_1:sess_full:0";
		TrackStorageGuard.Reservation reservation = mock(TrackStorageGuard.Reservation.class);
		when(storageGuard.reserve(eq(TrackStorageGuard.Channel.REPLAY), eq("ak_replay_1"), anyLong()))
			.thenReturn(reservation);
		when(consumer.offer(any(TrackReplayBlock.class))).thenReturn(false);

		assertStatus(503, envelope("ak_replay_1", "sess_full", 0, false, b64("[]")));
		verify(storageGuard).release(reservation);
		verify(redis).execute(eq(TrackDedupLease.FINISH), eq(java.util.List.of(seqKey)), anyString(), eq("0"));
		verify(metrics).dropped("replay_queue_full", 1);
	}

	@Test
	void propagatesDiskRoom503BeforeDecodingPayload() throws Exception {
		doThrow(new TrackCollectException(503, "空间不足", TrackRejectReason.STORAGE_FULL))
			.when(storageGuard).assertDiskRoom(TrackStorageGuard.Channel.REPLAY);

		assertStatus(503, envelope("ak_replay_1", "sess_disk", 0, true, "!!!not-even-decoded!!!"));
		verify(consumer, never()).offer(any());
	}

	@Test
	void defaultsGzipToTrueWhenOmittedAndAcceptsMaxSeqBoundary() throws Exception {
		byte[] gz = gzip("[{\"type\":2,\"timestamp\":5000}]".getBytes(StandardCharsets.UTF_8));
		String json = MAPPER.writeValueAsString(Map.of(
			"app_key", "ak_replay_1",
			"session_id", "sess_max_seq",
			"seq", TrackConstants.REPLAY_SEQ_MAX,
			"payload", Base64.getEncoder().encodeToString(gz)));
		Map<String, Object> res = service.ingest(MAPPER.readTree(json), "10.0.0.9");
		assertThat(res).containsEntry("accepted", true).containsEntry("duplicated", false);

		ArgumentCaptor<TrackReplayBlock> cap = ArgumentCaptor.forClass(TrackReplayBlock.class);
		verify(consumer).offer(cap.capture());
		assertThat(cap.getValue().getSeq()).isEqualTo(TrackConstants.REPLAY_SEQ_MAX);
		assertThat(cap.getValue().getPageCount()).isEqualTo(1);
	}

	@Test
	void ignoresEventsMissingOrNonNumericTimestampsWithoutFailing() throws Exception {
		String mixed = "[{\"type\":2},{\"type\":3,\"timestamp\":\"not-a-number\"},{\"type\":3,\"timestamp\":9000}]";
		Map<String, Object> res = service.ingest(
			envelope("ak_replay_1", "sess_mixed", 1, false, b64(mixed)), "10.0.0.10");
		assertThat(res).containsEntry("accepted", true).containsEntry("duplicated", false);

		ArgumentCaptor<TrackReplayBlock> cap = ArgumentCaptor.forClass(TrackReplayBlock.class);
		verify(consumer).offer(cap.capture());
		assertThat(cap.getValue().getRrwebEvents()).isEqualTo(3);
		assertThat(cap.getValue().getPageCount()).isEqualTo(1);
		assertThat(cap.getValue().getDurationMs()).isEqualTo(0L);
		assertThat(cap.getValue().getFirstEventTs()).isEqualTo(9000L);
		assertThat(cap.getValue().getLastEventTs()).isEqualTo(9000L);
	}

	private TrackCollectException assertStatus(int expectedStatus, JsonNode req) {
		TrackCollectException ex = catchThrowableOfType(TrackCollectException.class,
			() -> service.ingest(req, "127.0.0.1"));
		assertThat(ex).as("期望抛出 HTTP %d TrackCollectException", expectedStatus).isNotNull();
		assertThat(ex.getStatus()).isEqualTo(expectedStatus);
		return ex;
	}

	private static JsonNode envelope(String appKey, String sessionId, long seq, boolean gzip, String payload) throws Exception {
		String json = MAPPER.writeValueAsString(Map.of(
			"app_key", appKey,
			"session_id", sessionId,
			"seq", seq,
			"gzip", gzip,
			"payload", payload
		));
		return MAPPER.readTree(json);
	}

	private static String b64(String text) {
		return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
	}

	private static byte[] gzip(byte[] raw) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
			gz.write(raw);
		}
		return out.toByteArray();
	}

	private static String gunzipToString(byte[] gz) throws Exception {
		try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	@Test
	void acceptedBlockCarriesItsQuotaUntilPublicationOrTerminalDrop() throws Exception {
		var reservation = mock(TrackStorageGuard.Reservation.class);
		when(storageGuard.reserve(eq(TrackStorageGuard.Channel.REPLAY), anyString(), anyLong())).thenReturn(reservation);
		service.ingest(envelope("ak_replay_1", "s1", 0, false, b64("[]")), "127.0.0.1");
		var queued = ArgumentCaptor.forClass(TrackReplayBlock.class);
		verify(consumer).offer(queued.capture());
		verify(storageGuard, never()).release(any());
		var store = mock(TrackReplayStore.class);
		var storage = mock(TrackReplayStorage.class);
		var worker = new TrackReplayConsumer(storage, store, metrics);
		var block = queued.getValue();
		block.setAttempts(TrackConstants.CONSUME_MAX_RETRY);
		when(store.persistBlock(block, storage, null)).thenThrow(new IllegalStateException("v1"));
		worker.flush(block);
		worker.stop();
		verify(storageGuard).release(reservation);
		verify(redis).execute(eq(TrackDedupLease.FINISH),
			eq(java.util.List.of(TrackConstants.REPLAY_SEQ_KEY_PREFIX + "ak_replay_1:s1:0")), anyString(), eq("0"));
	}
}
