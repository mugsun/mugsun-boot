package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.track.entity.TrackErrorIssue;
import com.mugsun.boot.track.entity.TrackEventDef;
import com.mugsun.boot.track.entity.TrackVisualRule;
import com.mugsun.boot.track.mapper.TrackErrorIssueMapper;
import com.mugsun.boot.track.mapper.TrackEventDefMapper;
import com.mugsun.boot.track.mapper.TrackVisualRuleMapper;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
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

/**
 * 统计分析 / 访问路径 / 错误问题单 / 可视化圈选综合单测（零 Docker）：
 * 覆盖 {@link TrackAnalysisService}、{@link TrackJourneyService}、{@link TrackErrorIssueService}、
 * {@link TrackVisualService} 与 {@link TrackVisualRuleService} 的核心聚合、边界计算、校验与畸形容错。
 */
class TrackStatsAndJourneyServiceTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private JdbcTemplate jdbc;
	private StringRedisTemplate redis;
	private TrackTimezoneProperties timezones;

	@BeforeEach
	void setUp() {
		jdbc = mock(JdbcTemplate.class);
		redis = mock(StringRedisTemplate.class);
		timezones = new TrackTimezoneProperties();
		TenantContext.set("100001");
	}

	@AfterEach
	void tearDown() {
		TenantContext.clear();
	}

	// ==================== TrackAnalysisService ====================

	@SuppressWarnings("unchecked")
	private TrackAnalysisService newAnalysisService() {
		ObjectProvider<TrackAnalysisService> self = mock(ObjectProvider.class);
		TrackAnalysisService svc = new TrackAnalysisService(mock(DataSource.class), redis, self, timezones);
		ReflectionTestUtils.setField(svc, "jdbc", jdbc);
		when(self.getObject()).thenReturn(svc);
		return svc;
	}

	@Test
	void vitalsHistogramInterpolationAndMeanEstimateHandleEmptyNormalAndOverflowBuckets() {
		long[] msBounds = TrackConstants.VITALS_MS_BUCKET_BOUNDS;
		// 空直方图恒返回 0，无除零
		assertThat(TrackAnalysisService.interpolate(msBounds, new long[msBounds.length + 1], 0.50)).isEqualTo(0.0);
		assertThat(TrackAnalysisService.meanEstimate(msBounds, new long[msBounds.length + 1])).isEqualTo(0.0);

		// 单桶 [100, 250) 落 100 个样本：p50=175, p75=212.5, p95=242.5, mean=175
		long[] singleBucket = new long[msBounds.length + 1];
		singleBucket[1] = 100;
		assertThat(TrackAnalysisService.interpolate(msBounds, singleBucket, 0.50)).isCloseTo(175.0, within(0.01));
		assertThat(TrackAnalysisService.interpolate(msBounds, singleBucket, 0.75)).isCloseTo(212.5, within(0.01));
		assertThat(TrackAnalysisService.interpolate(msBounds, singleBucket, 0.95)).isCloseTo(242.5, within(0.01));
		assertThat(TrackAnalysisService.meanEstimate(msBounds, singleBucket)).isCloseTo(175.0, within(0.01));

		// 溢出桶返回末边界 30000
		long[] overflowOnly = new long[msBounds.length + 1];
		overflowOnly[msBounds.length] = 5;
		assertThat(TrackAnalysisService.interpolate(msBounds, overflowOnly, 0.50)).isEqualTo(30000.0);
		assertThat(TrackAnalysisService.meanEstimate(msBounds, overflowOnly)).isEqualTo(30000.0);
	}

	@Test
	void fillMissingDaysPadsGapsWithZeroRowsInAscendingOrder() {
		Map<String, Object> day2 = new LinkedHashMap<>();
		day2.put("date", "2026-12-02");
		day2.put("pv", 42L);
		day2.put("uv", 12L);
		day2.put("sessionCount", 15L);
		day2.put("bounceCount", 3L);
		day2.put("eventCount", 99L);

		List<Map<String, Object>> filled = TrackAnalysisService.fillMissingDays(
			List.of(day2), LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3));

		assertThat(filled).hasSize(3);
		assertThat(filled.get(0)).containsEntry("date", "2026-12-01").containsEntry("pv", 0L).containsEntry("eventCount", 0L);
		assertThat(filled.get(1)).containsEntry("date", "2026-12-02").containsEntry("pv", 42L).containsEntry("uv", 12L);
		assertThat(filled.get(2)).containsEntry("date", "2026-12-03").containsEntry("pv", 0L).containsEntry("bounceCount", 0L);
	}

	@Test
	@SuppressWarnings("unchecked")
	void analysisCachedOverviewCombinesHistoryTodayAndHandlesZeroSettledSessions() {
		TrackAnalysisService svc = newAnalysisService();
		when(jdbc.queryForList(contains("FROM track_stats_day"), any(Object[].class)))
			.thenReturn(List.of(Map.of("pv", 100L, "uv", 40L, "sc", 30L, "ec", 200L)));
		when(jdbc.queryForList(contains("count(*) FILTER (WHERE e.event_name = '$pageview')"), any(Object[].class)))
			.thenReturn(List.of(Map.of("pv", 25L, "uv", 10L, "sc", 8L, "ec", 50L)));
		when(jdbc.queryForList(contains("FROM track_session"), any(Object[].class)))
			.thenReturn(List.of(Map.of("total", 0L, "bounce", 0L, "avgDur", 0L)));
		when(jdbc.queryForList(contains("SELECT count(DISTINCT e.distinct_id) AS uv"), any(Object[].class)))
			.thenReturn(List.of(Map.of("uv", 46L)));
		when(jdbc.queryForList(contains("GROUP BY 1 ORDER BY \"value\" DESC"), any(Object[].class)))
			.thenReturn(List.of(Map.of("name", "direct", "value", 125L)));

		Map<String, Object> ov = svc.cachedOverview("ak_1", 7, "100001", "UTC");
		Map<String, Object> cards = (Map<String, Object>) ov.get("cards");
		assertThat(cards)
			.containsEntry("pv", 125L)
			.containsEntry("uv", 46L)
			.containsEntry("sessionCount", 38L)
			.containsEntry("eventCount", 250L)
			.containsEntry("bounceRate", 0.0)
			.containsEntry("settledSessionCount", 0L);
	}

	@Test
	void analysisCachedEdgePagesComputesEntryBounceRateAndExitRateSafely() {
		TrackAnalysisService svc = newAnalysisService();
		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(
				Map.of("pagePath", "/home", "sessions", 3L, "bounces", 1L),
				Map.of("pagePath", "/empty", "sessions", 0L, "bounces", 0L)));

		List<Map<String, Object>> entry = svc.cachedEdgePages("ak_1", 7, 10, TrackConstants.PAGES_TYPE_ENTRY, "100001", "UTC");
		assertThat(entry).hasSize(2);
		assertThat(entry.get(0)).containsEntry("pagePath", "/home").containsEntry("bounceRate", 0.3333);
		assertThat(entry.get(1)).containsEntry("pagePath", "/empty").containsEntry("bounceRate", 0.0);

		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(
				Map.of("pagePath", "/checkout", "sessions", 2L, "pv", 5L),
				Map.of("pagePath", "/zero-pv", "sessions", 0L, "pv", 0L)));
		List<Map<String, Object>> exit = svc.cachedEdgePages("ak_1", 7, 10, TrackConstants.PAGES_TYPE_EXIT, "100001", "UTC");
		assertThat(exit.get(0)).containsEntry("pagePath", "/checkout").containsEntry("exitRate", 0.4);
		assertThat(exit.get(1)).containsEntry("pagePath", "/zero-pv").containsEntry("exitRate", 0.0);
	}

	@Test
	void analysisCachedVitalsAggregatesMultipleMetricsAndIgnoresOutOfRangeBuckets() {
		TrackAnalysisService svc = newAnalysisService();
		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(
				Map.of("metric", "lcp", "bucket", 3, "c", 10L),
				Map.of("metric", "lcp", "bucket", 99, "c", 999L), // 越界桶忽略
				Map.of("metric", "cls", "bucket", 0, "c", 4L)));

		List<Map<String, Object>> vitals = svc.cachedVitals("ak_1", 7, null, "100001", "UTC");
		assertThat(vitals).hasSize(2);
		assertThat(vitals.get(0)).containsEntry("metric", "lcp").containsEntry("count", 10L);
		assertThat(vitals.get(1)).containsEntry("metric", "cls").containsEntry("count", 4L);
	}

	@Test
	@SuppressWarnings("unchecked")
	void analysisValidatesParametersAndDegradesGracefullyOnRedisOutage() {
		TrackAnalysisService svc = newAnalysisService();
		when(jdbc.queryForObject(
			eq("SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0"),
			eq(Long.class), any())).thenReturn(1L);
		when(jdbc.queryForObject(
			contains("FROM track_app WHERE app_key = ? AND is_deleted = 0 AND tenant_id = ?"),
			eq(Long.class), any(Object[].class))).thenReturn(1L);

		assertThatThrownBy(() -> svc.trend("ak_1", 7, "invalid_dim", null)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.overview("ak_1", 0)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.overview("ak_1", TrackConstants.ANALYSIS_DAYS_MAX + 1)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.pages("ak_1", 7, 10, "unknown_type")).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.pages("ak_1", TrackConstants.PAGES_EDGE_DAYS_MAX + 1, 10, "entry"))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.errorDetail("ak_1", "  ", 7, 1, 10)).isInstanceOf(ServiceException.class);

		StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
		ZSetOperations<String, String> zSetOps = mock(ZSetOperations.class);
		when(redis.opsForStream()).thenReturn(streamOps);
		when(redis.opsForZSet()).thenReturn(zSetOps);
		when(streamOps.reverseRange(anyString(), any(), any())).thenThrow(new RedisConnectionFailureException("down"));
		when(zSetOps.count(anyString(), anyDouble(), anyDouble())).thenThrow(new RedisConnectionFailureException("down"));

		assertThat(svc.eventsRealtime("ak_1", 20)).isEmpty();
		assertThat(svc.online("ak_1")).containsEntry("online", 0L).containsEntry("windowSeconds", 300L);
	}

	// ==================== TrackJourneyService ====================

	@SuppressWarnings("unchecked")
	private TrackJourneyService newJourneyService() {
		ObjectProvider<TrackJourneyService> self = mock(ObjectProvider.class);
		TrackJourneyService svc = new TrackJourneyService(mock(DataSource.class), self, timezones);
		ReflectionTestUtils.setField(svc, "jdbc", jdbc);
		when(self.getObject()).thenReturn(svc);
		return svc;
	}

	@Test
	void journeyRejectsInvalidStepsJsonControlCharsAdjacentDuplicatesAndInvalidStartOrDays() {
		TrackJourneyService svc = newJourneyService();
		when(jdbc.queryForObject(
			eq("SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0"),
			eq(Long.class), any())).thenReturn(1L);

		assertThatThrownBy(() -> svc.journey("ak_1", "not-json", 7, "any", 10)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.journey("ak_1", "{\"a\":1}", 7, "any", 10)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.journey("ak_1", "[\"/a\",\"/b\",\"/c\",\"/d\",\"/e\",\"/f\"]", 7, "any", 10))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.journey("ak_1", "[\"/a\",\"/a\"]", 7, "any", 10))
			.as("相邻两步相同必拒").isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.journey("ak_1", "[\" \"]", 7, "any", 10)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.journey("ak_1", "[\"/a\\nb\"]", 7, "any", 10))
			.as("含控制字符必拒").isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.journey("ak_1", "[\"/a\"]", 7, "middle", 10)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.journey("ak_1", "[\"/a\"]", 0, "any", 10)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.journey("ak_1", "[\"/a\"]", TrackConstants.JOURNEY_DAYS_MAX + 1, "any", 10))
			.isInstanceOf(ServiceException.class);
	}

	@Test
	@SuppressWarnings("unchecked")
	void journeyComputesStepCountsEndedSortedNextAndOthersConservation() {
		TrackJourneyService svc = newJourneyService();
		Map<String, Object> rEnded = new LinkedHashMap<>();
		rEnded.put("page", null);
		rEnded.put("sessions", 15L);
		rEnded.put("total", 200L);
		rEnded.put("n1", 100L);
		rEnded.put("n2", 60L);

		Map<String, Object> rBeta = new LinkedHashMap<>();
		rBeta.put("page", "/beta");
		rBeta.put("sessions", 10L);
		rBeta.put("total", 200L);
		rBeta.put("n1", 100L);
		rBeta.put("n2", 60L);

		Map<String, Object> rAlpha = new LinkedHashMap<>();
		rAlpha.put("page", "/alpha");
		rAlpha.put("sessions", 10L);
		rAlpha.put("total", 200L);
		rAlpha.put("n1", 100L);
		rAlpha.put("n2", 60L);

		Map<String, Object> rPay = new LinkedHashMap<>();
		rPay.put("page", "/pay");
		rPay.put("sessions", 20L);
		rPay.put("total", 200L);
		rPay.put("n1", 100L);
		rPay.put("n2", 60L);

		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(rEnded, rBeta, rAlpha, rPay));

		// limit=2：只保留前 2 个去向 (/pay=20, /alpha=10)，其余 (/beta=10 + 截断的 5) = 15 进 others
		// 守恒：shown(30) + ended(15) + others(15) == n2(60)
		Map<String, Object> res = svc.cachedJourney("ak_1", "[\"/home\",\"/cart\"]", 7, "entry", 2, "100001", "UTC");

		assertThat(res)
			.containsEntry("days", 7)
			.containsEntry("start", "entry")
			.containsEntry("unit", "session")
			.containsEntry("total", 200L)
			.containsEntry("ended", 15L)
			.containsEntry("others", 15L);
		List<Map<String, Object>> steps = (List<Map<String, Object>>) res.get("steps");
		assertThat(steps).hasSize(2);
		assertThat(steps.get(0)).containsEntry("page", "/home").containsEntry("sessions", 100L);
		assertThat(steps.get(1)).containsEntry("page", "/cart").containsEntry("sessions", 60L);

		List<Map<String, Object>> next = (List<Map<String, Object>>) res.get("next");
		assertThat(next).hasSize(2);
		assertThat(next.get(0)).containsEntry("page", "/pay").containsEntry("sessions", 20L);
		assertThat(next.get(1)).as("同会话数按页面字典序").containsEntry("page", "/alpha").containsEntry("sessions", 10L);
	}

	@Test
	void journeyWithoutStepsSetsOthersOnlyInEntryMode() {
		TrackJourneyService svc = newJourneyService();
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("page", "/landing");
		row.put("sessions", 30L);
		row.put("total", 50L);
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(row));

		Map<String, Object> anyMode = svc.cachedJourney("ak_1", "[]", 7, "any", 10, "100001", "UTC");
		assertThat(anyMode).containsEntry("ended", 0L).containsEntry("others", 0L);

		Map<String, Object> entryMode = svc.cachedJourney("ak_1", "[]", 7, "entry", 10, "100001", "UTC");
		assertThat(entryMode).containsEntry("ended", 0L).containsEntry("others", 20L);
	}

	// ==================== TrackErrorIssueService ====================

	private TrackErrorIssueService newErrorIssueService(TrackErrorIssueMapper mapper) {
		TrackErrorIssueService svc = new TrackErrorIssueService(mapper, mock(DataSource.class));
		ReflectionTestUtils.setField(svc, "jdbc", jdbc);
		return svc;
	}

	@Test
	void errorIssueUpsertQuietlySwallowsErrorsAndSkipsIncompleteEvents() {
		TrackErrorIssueService svc = newErrorIssueService(mock(TrackErrorIssueMapper.class));

		TrackIngestEvent noFp = new TrackIngestEvent();
		noFp.setAppKey("ak_1");
		noFp.setTenantId("100001");
		svc.upsertQuietly(noFp);

		TrackIngestEvent noTenant = new TrackIngestEvent();
		noTenant.setAppKey("ak_1");
		noTenant.setErrorFingerprint("fp_1");
		svc.upsertQuietly(noTenant);
		verify(jdbc, never()).update(anyString(), any(Object[].class));

		// DB 异常在 upsertQuietly 中静默吞掉不阻断消费链路
		TrackIngestEvent valid = new TrackIngestEvent();
		valid.setAppKey("ak_1");
		valid.setErrorFingerprint("fp_err");
		valid.setTenantId("100001");
		valid.setReceivedAtMs(1700000000000L);
		valid.setPropsJson("{malformed-json");
		doThrow(new RuntimeException("db timeout")).when(jdbc).update(anyString(), any(Object[].class));
		assertThatCode(() -> svc.upsertQuietly(valid)).doesNotThrowAnyException();
	}

	@Test
	void errorIssueUpsertParsesPropsEscapesReleaseAndRecountsMembers() {
		TrackErrorIssueService svc = newErrorIssueService(mock(TrackErrorIssueMapper.class));
		when(jdbc.queryForObject(contains("SELECT id FROM track_error_issue"), eq(Long.class), eq("ak_1"), eq("fp_1")))
			.thenReturn(9001L);

		TrackIngestEvent ev = new TrackIngestEvent();
		ev.setAppKey("ak_1");
		ev.setErrorFingerprint("fp_1");
		ev.setTenantId("100001");
		ev.setSessionId("sess_1");
		ev.setDistinctId("dist_1");
		ev.setEventId("evt_1");
		ev.setReceivedAtMs(1700000000000L);
		ev.setPropsJson("{\"message\":\"TypeError: x is null\",\"release\":\"v1.0\\\"rc\",\"stack\":\"at app.js:1\"}");

		svc.upsert(ev);

		// 1 次主表 upsert + 2 次 member 插入 (s/u) + 1 次计数重算
		verify(jdbc, times(4)).update(anyString(), any(Object[].class));
	}

	@Test
	void errorIssuePageValidatesStatusAndComputesReleaseFlags() {
		TrackErrorIssueService svc = newErrorIssueService(mock(TrackErrorIssueMapper.class));
		when(jdbc.queryForObject(contains("FROM track_app"), eq(Long.class), any(Object[].class))).thenReturn(1L);

		assertThatThrownBy(() -> svc.page("ak_1", null, "BOGUS", null, null, 1, 10))
			.isInstanceOf(ServiceException.class);

		when(jdbc.queryForObject(contains("SELECT count(*) FROM track_error_issue"), eq(Long.class), any(Object[].class)))
			.thenReturn(3L);
		Map<String, Object> rNew = new LinkedHashMap<>(Map.of("id", 1L, "firstRelease", "2.0", "lastRelease", "2.0", "regressed", 0));
		Map<String, Object> rReg = new LinkedHashMap<>(Map.of("id", 2L, "firstRelease", "1.0", "lastRelease", "2.0", "regressed", 1));
		Map<String, Object> rOng = new LinkedHashMap<>(Map.of("id", 3L, "firstRelease", "1.0", "lastRelease", "2.0", "regressed", 0));
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(new ArrayList<>(List.of(rNew, rReg, rOng)));

		Page<Map<String, Object>> page = svc.page("ak_1", "2.0", "open", null, false, 1, 10);
		assertThat(page.getTotalRow()).isEqualTo(3L);
		assertThat(page.getRecords().get(0))
			.containsEntry("releaseFlag", TrackConstants.ERROR_ISSUE_FLAG_NEW)
			.containsEntry("regressed", false);
		assertThat(page.getRecords().get(1))
			.containsEntry("releaseFlag", TrackConstants.ERROR_ISSUE_FLAG_REGRESSED)
			.containsEntry("regressed", true);
		assertThat(page.getRecords().get(2))
			.containsEntry("releaseFlag", TrackConstants.ERROR_ISSUE_FLAG_ONGOING)
			.containsEntry("regressed", false);
	}

	@Test
	void errorIssueDetailEnforcesIdorTenantAppOwnershipAndHandlesCorruptReleasesJson() {
		TrackErrorIssueMapper mapper = mock(TrackErrorIssueMapper.class);
		TrackErrorIssueService svc = newErrorIssueService(mapper);

		// id 必须带 appKey（防 IDOR）
		assertThatThrownBy(() -> svc.detail(10L, null, null)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.detail(null, "ak_1", null)).isInstanceOf(ServiceException.class);

		// 跨租户拒绝
		TrackErrorIssue otherTenant = sampleIssue(10L, "ak_1", "200002", 0, "[\"1.0\"]");
		when(mapper.selectOneById(10L)).thenReturn(otherTenant);
		assertThatThrownBy(() -> svc.detail(10L, "ak_1", null))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("不存在或无权访问");

		// 跨应用拒绝
		TrackErrorIssue otherApp = sampleIssue(11L, "ak_other", "100001", 0, "[\"1.0\"]");
		when(mapper.selectOneById(11L)).thenReturn(otherApp);
		assertThatThrownBy(() -> svc.detail(11L, "ak_1", null)).isInstanceOf(ServiceException.class);

		// 已软删拒绝
		TrackErrorIssue deleted = sampleIssue(12L, "ak_1", "100001", 1, "[\"1.0\"]");
		when(mapper.selectOneById(12L)).thenReturn(deleted);
		assertThatThrownBy(() -> svc.detail(12L, "ak_1", null)).isInstanceOf(ServiceException.class);

		// 正常返回 + 畸形 releases JSON 降级为空列表
		TrackErrorIssue corruptReleases = sampleIssue(13L, "ak_1", "100001", 0, "{not-an-array");
		when(mapper.selectOneById(13L)).thenReturn(corruptReleases);
		Map<String, Object> detail = svc.detail(13L, "ak_1", null);
		assertThat(detail).containsEntry("id", 13L).containsEntry("recentReleases", List.of());

		// 自然键查询 + 正常 JSON 数组
		TrackErrorIssue good = sampleIssue(14L, "ak_1", "100001", 0, "[\"1.0\",\"1.1\"]");
		when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(good);
		Map<String, Object> byFp = svc.detail(null, "ak_1", "fp_14");
		assertThat(byFp).containsEntry("recentReleases", List.of("1.0", "1.1"));
	}

	// ==================== TrackVisualService & TrackVisualRuleService ====================

	@SuppressWarnings("unchecked")
	@Test
	void visualCreateTokenRejectsUnsafeSchemesAndBuildsInspectUrl() {
		TrackVisualService svc = new TrackVisualService(
			mock(TrackVisualRuleMapper.class), mock(TrackEventDefMapper.class),
			mock(TrackVisualRuleService.class), mock(TrackEventDefService.class),
			redis, mock(DataSource.class));
		ReflectionTestUtils.setField(svc, "jdbc", jdbc);
		HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
		when(redis.opsForHash()).thenReturn(hashOps);
		when(jdbc.queryForObject(anyString(), eq(Long.class), any())).thenReturn(1L);
		when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of("100001"));

		// 非 http(s) 协议一律拒收（防 javascript:/data: XSS）
		assertThatThrownBy(() -> svc.createToken("ak_1", "javascript:alert(1)", 1L)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.createToken("ak_1", "data:text/html,<script>", 1L)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.createToken("ak_1", "/relative/only", 1L)).isInstanceOf(ServiceException.class);

		Map<String, Object> withQuery = svc.createToken("ak_1", "https://app.example.com/home?tab=1", 7L);
		assertThat((String) withQuery.get("token")).hasSize(TrackConstants.VISUAL_TOKEN_RANDOM_LEN);
		assertThat((String) withQuery.get("url")).startsWith("https://app.example.com/home?tab=1&__mst_inspect=");
		assertThat(withQuery.get("expireSeconds")).isEqualTo(TrackConstants.VISUAL_TOKEN_TTL_SECONDS);

		Map<String, Object> noTarget = svc.createToken("ak_1", null, 7L);
		assertThat(noTarget.get("url")).isNull();
	}

	@SuppressWarnings("unchecked")
	@Test
	void visualIngestDraftValidatesTokenRateLimitEventNameSelectorAndListCap() throws Exception {
		TrackVisualService svc = new TrackVisualService(
			mock(TrackVisualRuleMapper.class), mock(TrackEventDefMapper.class),
			mock(TrackVisualRuleService.class), mock(TrackEventDefService.class),
			redis, mock(DataSource.class));
		HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
		ValueOperations<String, String> valueOps = mock(ValueOperations.class);
		ListOperations<String, String> listOps = mock(ListOperations.class);
		when(redis.opsForHash()).thenReturn(hashOps);
		when(redis.opsForValue()).thenReturn(valueOps);
		when(redis.opsForList()).thenReturn(listOps);

		// 缺 token -> 400
		TrackCollectException noToken = catchThrowableOfType(TrackCollectException.class,
			() -> svc.ingestDraft(MAPPER.readTree("{}"), "10.0.0.1"));
		assertThat(noToken.getStatus()).isEqualTo(400);

		// token 过期 -> 401
		String tok = "0123456789abcdef0123456789abcdef0123456789abcdef";
		when(hashOps.entries(TrackConstants.VISUAL_TOKEN_KEY_PREFIX + tok)).thenReturn(Map.of());
		TrackCollectException expired = catchThrowableOfType(TrackCollectException.class,
			() -> svc.ingestDraft(MAPPER.readTree("{\"token\":\"" + tok + "\"}"), "10.0.0.1"));
		assertThat(expired.getStatus()).isEqualTo(401);

		// 有效 token，限流超界 -> 429
		when(hashOps.entries(TrackConstants.VISUAL_TOKEN_KEY_PREFIX + tok))
			.thenReturn(Map.of("appKey", "ak_1", "tenantId", "100001", "userId", "1"));
		when(valueOps.increment(anyString())).thenReturn((long) TrackConstants.VISUAL_DRAFT_RATE_LIMIT + 1);
		TrackCollectException limited = catchThrowableOfType(TrackCollectException.class,
			() -> svc.ingestDraft(MAPPER.readTree("{\"token\":\"" + tok + "\",\"event_name\":\"btn_click\",\"selector\":\"#go\"}"), "10.0.0.1"));
		assertThat(limited.getStatus()).isEqualTo(429);

		// 恢复限流，测非法事件名、缺 selector、草稿已满
		when(valueOps.increment(anyString())).thenReturn(1L);
		assertThat(catchThrowableOfType(TrackCollectException.class,
			() -> svc.ingestDraft(MAPPER.readTree("{\"token\":\"" + tok + "\",\"event_name\":\"$click\",\"selector\":\"#go\"}"), "10.0.0.1"))
			.getStatus()).isEqualTo(400);
		assertThat(catchThrowableOfType(TrackCollectException.class,
			() -> svc.ingestDraft(MAPPER.readTree("{\"token\":\"" + tok + "\",\"event_name\":\"btn_click\"}"), "10.0.0.1"))
			.getStatus()).isEqualTo(400);

		when(listOps.size(TrackConstants.VISUAL_DRAFT_KEY_PREFIX + tok)).thenReturn((long) TrackConstants.VISUAL_DRAFT_MAX_PER_TOKEN);
		assertThat(catchThrowableOfType(TrackCollectException.class,
			() -> svc.ingestDraft(MAPPER.readTree("{\"token\":\"" + tok + "\",\"event_name\":\"btn_click\",\"selector\":\"#go\"}"), "10.0.0.1"))
			.getStatus()).isEqualTo(400);

		// 正常写入草稿并续期两键 TTL
		when(listOps.size(TrackConstants.VISUAL_DRAFT_KEY_PREFIX + tok)).thenReturn(0L);
		svc.ingestDraft(MAPPER.readTree("{\"token\":\"" + tok + "\",\"event_name\":\"btn_click\",\"selector\":\"button.buy\"}"), "10.0.0.1");
		verify(listOps).rightPush(eq(TrackConstants.VISUAL_DRAFT_KEY_PREFIX + tok), contains("\"eventName\":\"btn_click\""));
		verify(redis).expire(eq(TrackConstants.VISUAL_DRAFT_KEY_PREFIX + tok), eq(Duration.ofSeconds(TrackConstants.VISUAL_TOKEN_TTL_SECONDS)));
	}

	@SuppressWarnings("unchecked")
	@Test
	void visualDraftsSkipsCorruptJsonAndConfirmEnforcesTenantAndEvictsCaches() {
		TrackVisualRuleMapper ruleMapper = mock(TrackVisualRuleMapper.class);
		TrackEventDefMapper defMapper = mock(TrackEventDefMapper.class);
		TrackVisualRuleService ruleCache = mock(TrackVisualRuleService.class);
		TrackEventDefService defCache = mock(TrackEventDefService.class);
		TrackVisualService svc = new TrackVisualService(ruleMapper, defMapper, ruleCache, defCache, redis, mock(DataSource.class));

		HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
		ListOperations<String, String> listOps = mock(ListOperations.class);
		when(redis.opsForHash()).thenReturn(hashOps);
		when(redis.opsForList()).thenReturn(listOps);

		String tok = "tok_abc12345";
		String goodDraft = "{\"draftId\":\"d1\",\"eventName\":\"buy_now\",\"selector\":\"#buy\",\"routePath\":\"/item\"}";
		when(hashOps.entries(TrackConstants.VISUAL_TOKEN_KEY_PREFIX + tok))
			.thenReturn(Map.of("appKey", "ak_1", "tenantId", "100001", "userId", "1"));
		when(listOps.range(TrackConstants.VISUAL_DRAFT_KEY_PREFIX + tok, 0, -1))
			.thenReturn(List.of(goodDraft, "{corrupt-json"));

		List<Map<String, Object>> drafts = svc.drafts(tok);
		assertThat(drafts).hasSize(1);
		assertThat(drafts.get(0)).containsEntry("draftId", "d1").containsEntry("eventName", "buy_now");

		// 跨租户确认拒绝
		TenantContext.set("999999");
		assertThatThrownBy(() -> svc.confirmDraft(tok, "d1", null, 1L)).isInstanceOf(ServiceException.class);

		// 本租户确认成新规则 + 自动补 track_event_def + 清除草稿与双缓存
		TenantContext.set("100001");
		when(ruleMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);
		when(defMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);

		TrackVisualRule rule = svc.confirmDraft(tok, "d1", null, 55L);
		assertThat(rule.getEventName()).isEqualTo("buy_now");
		assertThat(rule.getSelector()).isEqualTo("#buy");
		assertThat(rule.getTenantId()).isEqualTo("100001");
		verify(ruleMapper).insertSelective(any(TrackVisualRule.class));
		verify(defMapper).insertSelective(any(TrackEventDef.class));
		verify(listOps).remove(TrackConstants.VISUAL_DRAFT_KEY_PREFIX + tok, 1, goodDraft);
		verify(ruleCache).evict("ak_1");
		verify(defCache).evict("ak_1", "buy_now");

		// 并发撞唯一键转友好 400
		doThrow(new DuplicateKeyException("uk_visual_rule")).when(ruleMapper).insertSelective(any(TrackVisualRule.class));
		assertThatThrownBy(() -> svc.confirmDraft(tok, "d1", null, 55L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("规则已存在");
	}

	@Test
	void visualRuleServiceCachesRulesAndInvalidatesOnEvict() {
		TrackVisualRuleMapper mapper = mock(TrackVisualRuleMapper.class);
		TrackVisualRuleService cacheSvc = new TrackVisualRuleService(mapper);

		TrackVisualRule r = new TrackVisualRule();
		r.setEventName("cta_click");
		r.setSelector("button.cta");
		r.setRoutePath("/home");
		r.setMatchText("立即试用");
		when(mapper.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(r));

		List<Map<String, Object>> first = cacheSvc.enabledRules("ak_1");
		List<Map<String, Object>> second = cacheSvc.enabledRules("ak_1");
		assertThat(first).hasSize(1);
		assertThat(first.get(0)).containsEntry("event", "cta_click").containsEntry("selector", "button.cta");
		assertThat(second).isSameAs(first);
		verify(mapper, times(1)).selectListByQuery(any(QueryWrapper.class));

		cacheSvc.evict("ak_1");
		cacheSvc.enabledRules("ak_1");
		verify(mapper, times(2)).selectListByQuery(any(QueryWrapper.class));
	}

	@Test
	@SuppressWarnings("unchecked")
	void analysisCachedOverviewNonUtcQueriesEventsDirectlyAndComputesBounceRate() {
		TrackAnalysisService svc = newAnalysisService();
		when(jdbc.queryForList(contains("AT TIME ZONE ?"), any(Object[].class)))
			.thenReturn(List.of(Map.of("pv", 80L, "ec", 150L, "sc", 20L)));
		when(jdbc.queryForList(contains("FROM track_session"), any(Object[].class)))
			.thenReturn(List.of(Map.of("total", 10L, "bounce", 3L, "avgDur", 4200L)));
		when(jdbc.queryForList(contains("SELECT count(DISTINCT e.distinct_id) AS uv"), any(Object[].class)))
			.thenReturn(List.of(Map.of("uv", 18L)));
		when(jdbc.queryForList(contains("GROUP BY 1 ORDER BY \"value\" DESC"), any(Object[].class)))
			.thenReturn(List.of());

		Map<String, Object> ov = svc.cachedOverview("ak_1", 7, "100001", "Asia/Shanghai");
		Map<String, Object> cards = (Map<String, Object>) ov.get("cards");
		assertThat(cards)
			.containsEntry("pv", 80L)
			.containsEntry("uv", 18L)
			.containsEntry("sessionCount", 20L)
			.containsEntry("eventCount", 150L)
			.containsEntry("avgSessionDurationMs", 4200L)
			.containsEntry("bounceRate", 0.3)
			.containsEntry("settledSessionCount", 10L);
	}

	@Test
	void analysisEventsPageAndErrorsPageClampPageSizeAndReturnTotals() {
		TrackAnalysisService svc = newAnalysisService();
		when(jdbc.queryForObject(
			eq("SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0"),
			eq(Long.class), any())).thenReturn(1L);
		when(jdbc.queryForObject(contains("SELECT count(DISTINCT e.event_name)"), eq(Long.class), any(Object[].class)))
			.thenReturn(2L);
		when(jdbc.queryForObject(contains("SELECT count(DISTINCT error_fingerprint)"), eq(Long.class), any(Object[].class)))
			.thenReturn(1L);
		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(Map.of("eventName", "$pageview", "eventCount", 99L)));

		Page<Map<String, Object>> evPage = svc.eventsPage("ak_1", "$pageview", 7, 1, 9999);
		assertThat(evPage.getTotalRow()).isEqualTo(2L);
		assertThat(evPage.getPageSize()).isEqualTo(TrackConstants.QUERY_PAGE_SIZE_MAX);

		Page<Map<String, Object>> errPage = svc.errorsPage("ak_1", 7, 1, 0);
		assertThat(errPage.getTotalRow()).isEqualTo(1L);
		assertThat(errPage.getPageSize()).isEqualTo(10L);
	}

	@SuppressWarnings("unchecked")
	@Test
	void visualDiscardDraftAndRuleRemoveEnforceExistenceAndEvictCache() {
		TrackVisualRuleMapper ruleMapper = mock(TrackVisualRuleMapper.class);
		TrackVisualRuleService ruleCache = mock(TrackVisualRuleService.class);
		TrackVisualService svc = new TrackVisualService(
			ruleMapper, mock(TrackEventDefMapper.class), ruleCache, mock(TrackEventDefService.class),
			redis, mock(DataSource.class));

		HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
		ListOperations<String, String> listOps = mock(ListOperations.class);
		when(redis.opsForHash()).thenReturn(hashOps);
		when(redis.opsForList()).thenReturn(listOps);

		String tok = "tok_discard_1";
		String rawDraft = "{\"draftId\":\"d9\",\"eventName\":\"cancel_btn\",\"selector\":\"#cancel\"}";
		when(hashOps.entries(TrackConstants.VISUAL_TOKEN_KEY_PREFIX + tok))
			.thenReturn(Map.of("appKey", "ak_1", "tenantId", "100001", "userId", "1"));
		when(listOps.range(TrackConstants.VISUAL_DRAFT_KEY_PREFIX + tok, 0, -1)).thenReturn(List.of(rawDraft));

		String msg = svc.discardDraft(tok, "d9");
		assertThat(msg).contains("cancel_btn");
		verify(listOps).remove(TrackConstants.VISUAL_DRAFT_KEY_PREFIX + tok, 1, rawDraft);

		assertThatThrownBy(() -> svc.discardDraft(tok, "missing_id")).isInstanceOf(ServiceException.class);

		when(ruleMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);
		assertThatThrownBy(() -> svc.ruleRemove(404L)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> svc.ruleSubmit(null, Map.of(), 1L)).isInstanceOf(ServiceException.class);

		TrackVisualRule existing = new TrackVisualRule();
		existing.setId(88L);
		existing.setAppKey("ak_1");
		when(ruleMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(existing);
		TrackVisualRule removed = svc.ruleRemove(88L);
		assertThat(removed.getId()).isEqualTo(88L);
		verify(ruleMapper).deleteByQuery(any(QueryWrapper.class));
		verify(ruleCache).evict("ak_1");
	}

	private static TrackErrorIssue sampleIssue(long id, String appKey, String tenantId, int isDeleted, String releases) {
		TrackErrorIssue issue = new TrackErrorIssue();
		issue.setId(id);
		issue.setAppKey(appKey);
		issue.setFingerprint("fp_" + id);
		issue.setTitle("boom");
		issue.setStatus(TrackConstants.ERROR_ISSUE_STATUS_OPEN);
		issue.setTenantId(tenantId);
		issue.setIsDeleted(isDeleted);
		issue.setReleases(releases);
		issue.setFirstSeenAt(LocalDateTime.of(2026, 12, 1, 0, 0));
		issue.setLastSeenAt(LocalDateTime.of(2026, 12, 2, 0, 0));
		return issue;
	}
}
