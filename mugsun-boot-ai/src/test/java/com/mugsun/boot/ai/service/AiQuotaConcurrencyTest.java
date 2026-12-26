package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.entity.AiQuota;
import com.mugsun.boot.ai.mapper.AiQuotaMapper;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AI 配额并发扣减真实竞态复现测试：
 * 模拟 20 线程并发消费，老实现 read-modify-write（select + update）会直接丢失更新导致 usedTokens < 2000。
 */
class AiQuotaConcurrencyTest {

	@Test
	void concurrentConsumeDoesNotLoseUpdates() throws Exception {
		AiModuleService moduleService = mock(AiModuleService.class);
		AiQuotaMapper mapper = mock(AiQuotaMapper.class);

		AtomicLong dbTokens = new AtomicLong(0);
		AtomicReference<BigDecimal> dbAmount = new AtomicReference<>(BigDecimal.ZERO);

		when(mapper.selectListByQuery(any(QueryWrapper.class))).thenAnswer(inv -> {
			AiQuota snapshot = new AiQuota();
			snapshot.setId(99L);
			snapshot.setTenantId("000000");
			snapshot.setStatus(AiConstants.STATUS_ENABLE);
			snapshot.setUsedTokens(dbTokens.get());
			snapshot.setUsedAmount(dbAmount.get());
			Thread.sleep(5);
			return List.of(snapshot);
		});
		when(mapper.addUsageAtomic(
			org.mockito.ArgumentMatchers.eq(99L),
			org.mockito.ArgumentMatchers.eq("000000"),
			org.mockito.ArgumentMatchers.anyLong(),
			any(BigDecimal.class)))
			.thenAnswer(inv -> {
				long deltaTokens = inv.getArgument(2);
				BigDecimal deltaAmt = inv.getArgument(3);
				dbTokens.addAndGet(deltaTokens);
				dbAmount.updateAndGet(cur -> cur.add(deltaAmt));
				return 1;
			});
		when(mapper.update(any(AiQuota.class))).thenAnswer(inv -> {
			AiQuota updated = inv.getArgument(0);
			dbTokens.set(updated.getUsedTokens());
			if (updated.getUsedAmount() != null) {
				dbAmount.set(updated.getUsedAmount());
			}
			return 1;
		});

		AiQuotaBizService service = new AiQuotaBizService(moduleService, mapper);

		int threads = 20;
		CountDownLatch ready = new CountDownLatch(threads);
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(threads);
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			for (int i = 0; i < threads; i++) {
				pool.submit(() -> {
					ready.countDown();
					try {
						start.await();
						service.consume("000000", 100L, new BigDecimal("0.05"));
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					} finally {
						done.countDown();
					}
				});
			}
			ready.await();
			start.countDown();
			done.await();
		} finally {
			pool.shutdownNow();
		}

		org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never()).update(any(AiQuota.class));
		assertThat(dbTokens.get())
			.as("20 个并发线程各消费 100 token 必须精确累计为 2000，不能发生读改写丢失更新")
			.isEqualTo(2000L);
		assertThat(dbAmount.get()).isEqualByComparingTo("1.00");
	}
}
