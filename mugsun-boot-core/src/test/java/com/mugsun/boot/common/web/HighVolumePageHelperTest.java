package com.mugsun.boot.common.web;

import com.mybatisflex.core.paginate.Page;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 千万级大表分页优化器（HighVolumePageHelper）TDD 单测：
 * 1. 小表（total < 10,000）不缓存 COUNT(*)，保证业务与测试零陈旧；
 * 2. 大表（total >= 10,000）在 TTL 内复用 COUNT(*) 且支持显式失效；
 * 3. 深分页（offset >= 1,000）走两阶段延迟关联（先索引查 ID 再按 ID 集回表）并保持原始倒序。
 */
class HighVolumePageHelperTest {

	@AfterEach
	void tearDown() {
		HighVolumePageHelper.clearAll();
	}

	@Test
	void smallTableNeverCachesCount() {
		AtomicInteger countCalls = new AtomicInteger();
		long c1 = HighVolumePageHelper.resolveTotalCount("sys_oper_log", "000000", "all", () -> {
			countCalls.incrementAndGet();
			return 42L;
		});
		long c2 = HighVolumePageHelper.resolveTotalCount("sys_oper_log", "000000", "all", () -> {
			countCalls.incrementAndGet();
			return 43L;
		});
		assertThat(c1).isEqualTo(42L);
		assertThat(c2).isEqualTo(43L);
		assertThat(countCalls.get()).isEqualTo(2);
	}

	@Test
	void largeTableCachesCountWithinTtlAndRespectsEvict() {
		AtomicInteger countCalls = new AtomicInteger();
		long c1 = HighVolumePageHelper.resolveTotalCount("sys_oper_log", "000000", "all", () -> {
			countCalls.incrementAndGet();
			return 2_800_000L;
		});
		long c2 = HighVolumePageHelper.resolveTotalCount("sys_oper_log", "000000", "all", () -> {
			countCalls.incrementAndGet();
			return 2_800_005L;
		});
		assertThat(c1).isEqualTo(2_800_000L);
		assertThat(c2).isEqualTo(2_800_000L);
		assertThat(countCalls.get()).isEqualTo(1);

		HighVolumePageHelper.evict("sys_oper_log", "000000");
		long c3 = HighVolumePageHelper.resolveTotalCount("sys_oper_log", "000000", "all", () -> {
			countCalls.incrementAndGet();
			return 2_800_010L;
		});
		assertThat(c3).isEqualTo(2_800_010L);
		assertThat(countCalls.get()).isEqualTo(2);
	}

	@Test
	void deepOffsetTriggersDeferredJoinAndPreservesIdOrder() {
		assertThat(HighVolumePageHelper.shouldUseDeferredJoin(1, 20)).isFalse();
		assertThat(HighVolumePageHelper.shouldUseDeferredJoin(50, 20)).isFalse();
		assertThat(HighVolumePageHelper.shouldUseDeferredJoin(51, 20)).isTrue();
		assertThat(HighVolumePageHelper.shouldUseDeferredJoin(10_000, 20)).isTrue();

		List<Long> orderedIds = List.of(300L, 200L, 100L);
		// 模拟数据库 IN 查询乱序返回
		List<String> fetchedUnordered = List.of("100:a", "300:c", "200:b");
		Page<String> page = HighVolumePageHelper.assembleDeferredPage(
			10_000L, 20L, 2_800_000L, orderedIds, fetchedUnordered, s -> Long.valueOf(s.split(":")[0]));

		assertThat(page.getTotalRow()).isEqualTo(2_800_000L);
		assertThat(page.getPageNumber()).isEqualTo(10_000L);
		assertThat(page.getRecords()).containsExactly("300:c", "200:b", "100:a");
	}
}
