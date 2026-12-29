package com.mugsun.boot.monitor;

import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.system.service.ParamService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * {@link LocalLogCleanPort} 分批短事务清理 TDD 单测：
 * 覆盖 BATCH_SIZE=2000 / MAX_BATCHES=500、每批独立短事务按 id 删除、
 * 10 张日志与流水表全覆盖以及操作日志哈希链截断锚点在全清与提前封顶时的安全性。
 */
class LocalLogCleanPortTest {

	@Test
	@DisplayName("公开常量满足 BATCH_SIZE=2000 与 MAX_BATCHES=500")
	void batchConstantsMatchDbaBlueprint() {
		assertThat(LocalLogCleanPort.BATCH_SIZE).isEqualTo(2_000);
		assertThat(LocalLogCleanPort.MAX_BATCHES).isEqualTo(500);
	}

	@Test
	@DisplayName("全量 10 张日志/流水表按 id 分批短事务删除，操作日志清完后精确推进锚点")
	void cleansAllTenTablesInShortTransactionsAndAdvancesChainAnchor() {
		ParamService paramService = mock(ParamService.class);
		Map<String, List<Long>> store = new LinkedHashMap<>();
		// 模拟 sys_api_log 需 3 批（batchSize=2: 2+2+1=5）
		store.put("sys_api_log", new ArrayList<>(List.of(1L, 2L, 3L, 4L, 5L)));
		store.put("sys_error_log", new ArrayList<>(List.of(10L, 11L)));
		store.put("sys_oper_log", new ArrayList<>(List.of(100L, 101L, 102L)));
		store.put("sys_login_log", new ArrayList<>(List.of(201L)));
		store.put("sys_usual_log", new ArrayList<>(List.of(301L, 302L)));
		store.put("sys_data_audit", new ArrayList<>(List.of(401L)));
		store.put("sys_api_key_log", new ArrayList<>(List.of(501L)));
		store.put("sys_oauth_log", new ArrayList<>(List.of(601L)));
		store.put("sys_rate_limit_log", new ArrayList<>(List.of(701L)));
		store.put("sys_notify_record", new ArrayList<>(List.of(801L, 802L)));

		AtomicInteger txCount = new AtomicInteger();
		List<Integer> batchSizes = new ArrayList<>();
		LocalLogCleanPort.BatchDbOps ops = new LocalLogCleanPort.BatchDbOps() {
			@Override
			public LocalLogCleanPort.OperAnchor findOperAnchor(LocalDateTime operDeadline) {
				return new LocalLogCleanPort.OperAnchor(102L, "hash-102");
			}

			@Override
			public LocalLogCleanPort.OperAnchor findOperAnchorUpTo(LocalDateTime operDeadline, long maxId) {
				return new LocalLogCleanPort.OperAnchor(maxId, "hash-" + maxId);
			}

			@Override
			public List<Long> selectExpiredIds(String table, String timeColumn, LocalDateTime deadline,
											   Long maxIdInclusive, int limit) {
				List<Long> all = store.getOrDefault(table, List.of());
				List<Long> matched = all.stream()
					.filter(id -> maxIdInclusive == null || id <= maxIdInclusive)
					.limit(limit)
					.toList();
				return matched;
			}

			@Override
			public int deleteByIdsInNewTx(String table, List<Long> ids) {
				txCount.incrementAndGet();
				batchSizes.add(ids.size());
				List<Long> list = store.get(table);
				int removed = 0;
				for (Long id : ids) {
					if (list.remove(id)) {
						removed++;
					}
				}
				return removed;
			}
		};

		LocalLogCleanPort port = new LocalLogCleanPort(paramService, ops, 2, 500, 0L);
		Map<String, Integer> res = port.cleanExpired(30, 180);

		assertThat(res)
			.containsEntry("apiLog", 5)
			.containsEntry("errorLog", 2)
			.containsEntry("operLog", 3)
			.containsEntry("loginLog", 1)
			.containsEntry("usualLog", 2)
			.containsEntry("dataAudit", 1)
			.containsEntry("apiKeyLog", 1)
			.containsEntry("oauthLog", 1)
			.containsEntry("rateLimitLog", 1)
			.containsEntry("notifyRecord", 2);
		// 每批均不超过 batchSize=2，且每批独立短事务
		assertThat(batchSizes).allSatisfy(sz -> assertThat(sz).isLessThanOrEqualTo(2));
		assertThat(txCount.get()).isGreaterThanOrEqualTo(12);
		verify(paramService).setValue(MonitorConstants.PARAM_CHAIN_ANCHOR, "102:hash-102");
	}

	@Test
	@DisplayName("命中 MAX_BATCHES 封顶提前停止时，操作日志锚点仅推进到实际已删最大 id，严防假断链")
	void respectsMaxBatchesCapAndAdvancesOperAnchorOnlyToDeletedBoundary() {
		ParamService paramService = mock(ParamService.class);
		// 10 条过期操作日志，每批 2 条，最多 2 批 -> 仅删 101..104，105..110 仍在库中
		List<Long> operIds = new ArrayList<>(List.of(101L, 102L, 103L, 104L, 105L, 106L));
		LocalLogCleanPort.BatchDbOps ops = new LocalLogCleanPort.BatchDbOps() {
			@Override
			public LocalLogCleanPort.OperAnchor findOperAnchor(LocalDateTime operDeadline) {
				return new LocalLogCleanPort.OperAnchor(106L, "hash-106");
			}

			@Override
			public LocalLogCleanPort.OperAnchor findOperAnchorUpTo(LocalDateTime operDeadline, long maxId) {
				return new LocalLogCleanPort.OperAnchor(maxId, "hash-" + maxId);
			}

			@Override
			public List<Long> selectExpiredIds(String table, String timeColumn, LocalDateTime deadline,
											   Long maxIdInclusive, int limit) {
				if (!"sys_oper_log".equals(table)) {
					return List.of();
				}
				return operIds.stream().filter(id -> id <= maxIdInclusive).limit(limit).toList();
			}

			@Override
			public int deleteByIdsInNewTx(String table, List<Long> ids) {
				operIds.removeAll(ids);
				return ids.size();
			}
		};

		LocalLogCleanPort port = new LocalLogCleanPort(paramService, ops, 2, 2, 0L);
		Map<String, Integer> res = port.cleanExpired(30, 180);

		assertThat(res.get("operLog")).isEqualTo(4);
		assertThat(operIds).containsExactly(105L, 106L);
		// 锚点绝不能跳到未删完的 106，只能推进到已删边界 104
		verify(paramService).setValue(MonitorConstants.PARAM_CHAIN_ANCHOR, "104:hash-104");
	}
}
