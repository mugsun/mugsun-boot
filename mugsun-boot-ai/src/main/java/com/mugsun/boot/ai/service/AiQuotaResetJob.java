package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.mapper.AiQuotaMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.lock.template.LockTemplate;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

@Component
public class AiQuotaResetJob {
	private final AiQuotaMapper quotas;
	private final LockTemplate locks;

	public AiQuotaResetJob(AiQuotaMapper quotas, LockTemplate locks) {
		this.quotas = quotas;
		this.locks = locks;
	}

	@Scheduled(fixedDelay = 60000)
	public void reset() {
		var lock = locks.tryLock("ai:quota:reset");
		if (lock.isEmpty()) {
			return;
		}
		try (var ignored = lock.get()) {
			var now = LocalDateTime.now();
			var due = TenantContext.ignore(() -> quotas.selectListByQuery(QueryWrapper.create()
				.eq("status", 1).where("(reset_time IS NULL OR reset_time <= ?)", now)
				.orderBy("id", true).limit(500)));
			for (var row : due) {
				TenantContext.execute(row.getTenantId(), () -> quotas.advance(row.getId(), row.getTenantId(),
					row.getPeriod(), now, AiQuotaBizService.nextReset(row.getPeriod(), now)));
			}
		}
	}
}
