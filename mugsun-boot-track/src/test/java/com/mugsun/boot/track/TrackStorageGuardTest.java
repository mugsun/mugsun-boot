package com.mugsun.boot.track;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.db.MigrationBaseline;
import com.mugsun.boot.system.service.ParamService;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.dromara.x.file.storage.spring.SpringFileStorageProperties;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;

/** 存储容量闸：磁盘余量低于下限 503、单应用/全平台当日配额超出 429 且拒收的字节不计入、退回、Redis 故障拒收 */
class TrackStorageGuardTest {

	private static final long GB = 1L << 30;
	private static final long DAY_MS = 86_400_000L;
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

	private final Map<String, Long> counters = new HashMap<>();
	private final Map<String, String> params = new HashMap<>();
	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
	private final ParamService paramService = mock(ParamService.class);
	private final TrackIngestMetrics metrics = mock(TrackIngestMetrics.class);
	private final AtomicLong free = new AtomicLong(50 * GB);
	private final AtomicInteger freeReads = new AtomicInteger();
	private final AtomicLong now = new AtomicLong(1_795_000_000_000L);
	private Path dir = Path.of("/data/files");
	private final TrackStorageGuard guard;

	TrackStorageGuardTest() {
		when(redis.execute(eq(TrackStorageGuard.RESERVE), anyList(), any(Object[].class))).thenAnswer(inv -> {
			List<String> keys = inv.getArgument(1);
			long bytes = Long.parseLong(inv.getArgument(2));
			long app = counters.getOrDefault(keys.getFirst(), 0L) + bytes;
			long total = counters.getOrDefault(keys.getLast(), 0L) + bytes;
			if (app > Long.parseLong(inv.getArgument(3))) return 1L;
			if (total > Long.parseLong(inv.getArgument(4))) return 2L;
			counters.put(keys.getFirst(), app);
			counters.put(keys.getLast(), total);
			return 0L;
		});
		when(redis.execute(eq(TrackStorageGuard.RELEASE), anyList(), any(Object[].class))).thenAnswer(inv -> {
			List<String> keys = inv.getArgument(1);
			long bytes = Long.parseLong(inv.getArgument(2));
			keys.subList(0, 2).forEach(k -> counters.computeIfPresent(k, (key, count) -> count - bytes));
			return 1L;
		});
		when(paramService.getValue(anyString())).thenAnswer(inv -> params.get(inv.<String>getArgument(0)));
		guard = new TrackStorageGuard(redis, paramService, metrics, () -> dir,
			p -> {
				freeReads.incrementAndGet();
				return free.get();
			},
			now::get);
	}

	@Test
	void diskBelowMinFreeRejects503AndReadingIsCached() {
		free.set(4 * GB);
		TrackCollectException e = catchThrowableOfType(TrackCollectException.class,
			() -> guard.assertDiskRoom(TrackStorageGuard.Channel.REPLAY));
		assertThat(e.getStatus()).as("默认下限 5GB，剩 4GB 应拒收").isEqualTo(503);
		assertThat(e.getReason()).isEqualTo(TrackRejectReason.STORAGE_FULL);
		assertThat(e.getMessage()).contains("存储空间不足").contains("回放");
		verify(metrics).dropped("replay_disk_low", 1);

		free.set(40 * GB);
		now.addAndGet(TrackConstants.STORAGE_FREE_CHECK_INTERVAL_MS - 1);
		assertThatThrownBy(() -> guard.assertDiskRoom(TrackStorageGuard.Channel.API_BODY))
			.as("缓存期内复用上次读数").isInstanceOf(TrackCollectException.class);
		verify(metrics).dropped("api_body_disk_low", 1);
		assertThat(freeReads.get()).isEqualTo(1);

		now.addAndGet(1);
		guard.assertDiskRoom(TrackStorageGuard.Channel.API_BODY);
		assertThat(freeReads.get()).as("缓存到期重读，空间腾出来后恢复接收").isEqualTo(2);
	}

	@Test
	void minFreeParamTakesEffectWithoutWaitingForCache() {
		free.set(40 * GB);
		guard.assertDiskRoom(TrackStorageGuard.Channel.REPLAY);
		params.put(TrackConstants.PARAM_STORAGE_MIN_FREE, String.valueOf(41 * GB));
		assertThatThrownBy(() -> guard.assertDiskRoom(TrackStorageGuard.Channel.REPLAY))
			.isInstanceOf(TrackCollectException.class);
		assertThat(freeReads.get()).as("只缓存余量读数，下限每次现读").isEqualTo(1);
	}

	@Test
	void unreadableOrRemoteStorageIsNotBlocked() {
		free.set(-1);
		guard.assertDiskRoom(TrackStorageGuard.Channel.REPLAY);
		dir = null;
		now.addAndGet(TrackConstants.STORAGE_FREE_CHECK_INTERVAL_MS);
		guard.assertDiskRoom(TrackStorageGuard.Channel.REPLAY);
		assertThat(freeReads.get()).as("默认平台不在本机磁盘时不读余量").isEqualTo(1);
		verify(metrics, never()).dropped(anyString(), anyLong());
	}

	@Test
	void appQuotaRejects429WithoutCountingRejectedBytes() {
		params.put(TrackConstants.PARAM_STORAGE_APP_DAILY_MAX, "100");
		guard.reserve(TrackStorageGuard.Channel.REPLAY, "ak1", 60);
		TrackCollectException e = catchThrowableOfType(TrackCollectException.class,
			() -> guard.reserve(TrackStorageGuard.Channel.API_BODY, "ak1", 60));
		assertThat(e.getStatus()).isEqualTo(429);
		assertThat(e.getReason()).isEqualTo(TrackRejectReason.STORAGE_FULL);
		assertThat(e.getMessage()).startsWith("该应用今日").contains("响应体");
		verify(metrics).dropped("api_body_quota_exceeded", 1);
		assertThat(counters).containsEntry(appCounter("ak1"), 60L).containsEntry(platformCounter(), 60L);

		guard.reserve(TrackStorageGuard.Channel.REPLAY, "ak2", 60);
		assertThat(counters).as("另一个应用不受影响").containsEntry(appCounter("ak2"), 60L);

		now.addAndGet(DAY_MS);
		guard.reserve(TrackStorageGuard.Channel.REPLAY, "ak1", 60);
		assertThat(counters).as("第二天重新计").containsEntry(appCounter("ak1"), 60L);
	}

	@Test
	void platformQuotaRejects429AndRollsBackAppCounter() {
		params.put(TrackConstants.PARAM_STORAGE_DAILY_MAX, "100");
		guard.reserve(TrackStorageGuard.Channel.REPLAY, "ak1", 60);
		TrackCollectException e = catchThrowableOfType(TrackCollectException.class,
			() -> guard.reserve(TrackStorageGuard.Channel.REPLAY, "ak2", 60));
		assertThat(e.getStatus()).isEqualTo(429);
		assertThat(e.getMessage()).startsWith("平台今天的");
		verify(metrics).dropped("replay_quota_exceeded", 1);
		assertThat(counters).doesNotContainKey(appCounter("ak2")).containsEntry(platformCounter(), 60L);
	}

	@Test
	void releaseReturnsReservedBytes() {
		TrackStorageGuard.Reservation reservation = guard.reserve(TrackStorageGuard.Channel.API_BODY, "ak1", 500);
		guard.release(reservation);
		assertThat(counters).containsEntry(appCounter("ak1"), 0L).containsEntry(platformCounter(), 0L);
	}

	@Test
	void redisFailureFailsClosed() {
		// 配额记账故障关闭（503），不 fail-open 无界放行写入
		org.mockito.Mockito.doThrow(new RedisConnectionFailureException("down")).when(redis)
			.execute(eq(TrackStorageGuard.RESERVE), anyList(), any(Object[].class));
		org.assertj.core.api.Assertions.assertThatThrownBy(
			() -> guard.reserve(TrackStorageGuard.Channel.REPLAY, "ak1", 500))
			.isInstanceOf(TrackCollectException.class)
			.satisfies(e -> org.assertj.core.api.Assertions.assertThat(((TrackCollectException) e).getStatus()).isEqualTo(503));
		verify(metrics).dropped("storage_quota_unavailable", 1);
	}

	@Test
	void localStorageDirFollowsDefaultPlatform() {
		SpringFileStorageProperties.SpringLocalPlusConfig local = new SpringFileStorageProperties.SpringLocalPlusConfig();
		local.setPlatform("local-plus-1");
		local.setStoragePath("/var/lib/mugsun/files/");
		SpringFileStorageProperties props = new SpringFileStorageProperties();
		props.setLocalPlus(List.of(local));
		assertThat(TrackStorageGuard.localStorageDir("local-plus-1", props)).isEqualTo(Path.of("/var/lib/mugsun/files/"));
		assertThat(TrackStorageGuard.localStorageDir("minio-1", props)).isNull();
		assertThat(TrackStorageGuard.localStorageDir(null, props)).isNull();
	}

	@Test
	void migrationsSeedTheSameDefaultsAsCode() {
		Map<String, Long> defaults = Map.of(
			TrackConstants.PARAM_STORAGE_DAILY_MAX, TrackConstants.DEFAULT_STORAGE_DAILY_MAX_BYTES,
			TrackConstants.PARAM_STORAGE_APP_DAILY_MAX, TrackConstants.DEFAULT_STORAGE_APP_DAILY_MAX_BYTES,
			TrackConstants.PARAM_STORAGE_MIN_FREE, TrackConstants.DEFAULT_STORAGE_MIN_FREE_BYTES);
		for (String dir : List.of("migration", "migration-dm", "migration-og")) {
			String sql = MigrationBaseline.section(dir, "track-storage-quota-params");
			defaults.forEach((key, value) ->
				assertThat(sql).as(dir + " " + key).contains("'" + key + "', '" + value + "'"));
		}
	}

	private String platformCounter() {
		return TrackConstants.STORAGE_QUOTA_KEY_PREFIX + "{" + DAY.format(Instant.ofEpochMilli(now.get())) + "}";
	}

	private String appCounter(String appKey) {
		return platformCounter() + ":" + appKey;
	}

	@Test
	void clusterKeysShareOneUtcSlotAndOnlyOneScriptIsSentPerOperation() {
		var reservation = guard.reserve(TrackStorageGuard.Channel.REPLAY, "v1", 50);
		String tag = "{" + DAY.format(Instant.ofEpochMilli(now.get())) + "}";
		assertThat(reservation.appCounter()).contains(tag);
		assertThat(reservation.platformCounter()).endsWith(tag);
		verify(redis).execute(eq(TrackStorageGuard.RESERVE),
			eq(List.of(reservation.appCounter(), reservation.platformCounter())), eq("50"), anyString(),
			anyString(), eq(Long.toString(TrackConstants.STORAGE_QUOTA_KEY_TTL_SECONDS)));
		String lua = TrackStorageGuard.RESERVE.getScriptAsString();
		assertThat(lua.indexOf("return 1")).isBetween(0, lua.indexOf("'INCRBY'"));
		assertThat(lua.indexOf("return 2")).isBetween(0, lua.indexOf("'INCRBY'"));
		assertThat(lua).contains("KEYS[1]", "KEYS[2]", "'EXPIRE'", "'TTL'");
		now.addAndGet(DAY_MS);
		guard.release(reservation);
		guard.release(reservation);
		verify(redis).execute(eq(TrackStorageGuard.RELEASE),
			org.mockito.ArgumentMatchers.<List<String>>argThat(keys -> keys.size() == 3
				&& keys.stream().allMatch(k -> k.contains(tag))), eq("50"), anyString());
		verify(redis, never()).opsForValue();
		assertThat(counters).containsEntry(reservation.appCounter(), 0L).containsEntry(reservation.platformCounter(), 0L);
	}

	@Test
	void ambiguousRefundRetriesWithTheSameReceipt() {
		var reservation = guard.reserve(TrackStorageGuard.Channel.REPLAY, "v1", 50);
		org.mockito.Mockito.doThrow(new RedisConnectionFailureException("v1")).doReturn(1L)
			.when(redis).execute(eq(TrackStorageGuard.RELEASE), anyList(), any(Object[].class));
		guard.release(reservation);
		org.mockito.ArgumentCaptor<List<String>> keys = org.mockito.ArgumentCaptor.captor();
		verify(redis, org.mockito.Mockito.times(2)).execute(eq(TrackStorageGuard.RELEASE), keys.capture(), any(Object[].class));
		assertThat(keys.getAllValues()).hasSize(2).allMatch(k -> k.equals(keys.getValue()));
		assertThat(TrackStorageGuard.RELEASE.getScriptAsString()).contains("KEYS[3]", "'EXISTS'", "'DECRBY'");
	}

	@Test
	void localQuotaIsAtomicAcrossConcurrentAppsAndReleaseIsIdempotent() throws Exception {
		var local = new TrackStorageGuard(null, paramService, metrics, () -> null, p -> 0, now::get);
		params.put(TrackConstants.PARAM_STORAGE_DAILY_MAX, "100");
		params.put(TrackConstants.PARAM_STORAGE_APP_DAILY_MAX, "60");
		var receipts = new java.util.concurrent.ConcurrentLinkedQueue<TrackStorageGuard.Reservation>();
		try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
			var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
			for (int i = 0; i < 64; i++) {
				String app = i % 2 == 0 ? "s1" : "v1";
				tasks.add(pool.submit(() -> {
					try {
						receipts.add(local.reserve(TrackStorageGuard.Channel.REPLAY, app, 10));
					} catch (TrackCollectException e) {
						assertThat(e.getStatus()).isEqualTo(429);
					}
				}));
			}
			for (var task : tasks) task.get();
		}
		assertThat(receipts).hasSize(10);
		assertThat(receipts.stream().filter(r -> r.appCounter().endsWith(":s1")).count()).isBetween(4L, 6L);
		receipts.forEach(local::release);
		receipts.forEach(local::release);
		local.reserve(TrackStorageGuard.Channel.API_BODY, "v1", 60);
		local.reserve(TrackStorageGuard.Channel.REPLAY, "s1", 40);
		assertThatThrownBy(() -> local.reserve(TrackStorageGuard.Channel.REPLAY, "s1", 1))
			.isInstanceOf(TrackCollectException.class);
	}

	@Test
	void redisClusterCrc16MatchesForAllActualReserveAndRefundKeysAcrossUtcRollover() {
		var first = guard.reserve(TrackStorageGuard.Channel.REPLAY, "v1", 1);
		now.addAndGet(DAY_MS);
		var second = guard.reserve(TrackStorageGuard.Channel.API_BODY, "s1", 1);
		guard.release(first);
		guard.release(second);
		org.mockito.ArgumentCaptor<List<String>> charged = org.mockito.ArgumentCaptor.captor();
		org.mockito.ArgumentCaptor<List<String>> refunded = org.mockito.ArgumentCaptor.captor();
		verify(redis, org.mockito.Mockito.times(2)).execute(eq(TrackStorageGuard.RESERVE), charged.capture(), any(Object[].class));
		verify(redis, org.mockito.Mockito.times(2)).execute(eq(TrackStorageGuard.RELEASE), refunded.capture(), any(Object[].class));
		for (int i = 0; i < 2; i++) {
			var debit = charged.getAllValues().get(i);
			var credit = refunded.getAllValues().get(i);
			assertThat(debit).hasSize(2);
			assertThat(credit).hasSize(3).startsWith(debit.toArray(String[]::new));
			assertThat(credit.stream().map(io.lettuce.core.cluster.SlotHash::getSlot).distinct().count()).isOne();
		}
	}
}
