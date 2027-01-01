package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.mapper.AiQuotaReservationMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

@Component
public class AiQuotaReservationSweeperJob {
	private static final Logger log = LoggerFactory.getLogger(AiQuotaReservationSweeperJob.class);
	private final AiQuotaReservationMapper reservations;
	private final AiQuotaBizService quotas;
	private final AiSettlementService settlement;
	private static final int PENDING_BATCH = 100;
	private Long lastPendingId;

	public AiQuotaReservationSweeperJob(AiQuotaReservationMapper reservations, AiQuotaBizService quotas,
									   AiSettlementService settlement) {
		this.reservations = reservations;
		this.quotas = quotas;
		this.settlement = settlement;
	}

	@Scheduled(fixedDelay = 60000)
	public void sweep() {
		// 按主键轮询，持续失败的一批记录不能阻塞其后的请求。
		var query = QueryWrapper.create().eq("reservation_status", "PENDING_SETTLE");
		if (lastPendingId != null) {
			query.gt("id", lastPendingId);
		}
		var pending = TenantContext.ignore(() -> reservations.selectListByQuery(query.orderBy("id", true).limit(PENDING_BATCH)));
		lastPendingId = pending.size() < PENDING_BATCH ? null : pending.getLast().getId();
		for (var row : pending) {
			try {
				TenantContext.execute(row.getTenantId(), () -> settlement.reconcilePending(row));
			} catch (RuntimeException e) {
				log.warn("AI 待结算重试失败 id={} errorType={}", row.getId(), e.getClass().getSimpleName());
			}
		}
		var due = TenantContext.ignore(() -> reservations.selectListByQuery(QueryWrapper.create()
			.eq("reservation_status", "RESERVED").lt("expire_at", LocalDateTime.now())
			.orderBy("expire_at", true).limit(200)));
		for (var row : due) {
			try {
				TenantContext.execute(row.getTenantId(), () -> quotas.expire(row));
			} catch (RuntimeException e) {
				log.warn("AI 预留回收失败 id={}", row.getId(), e);
			}
		}
	}
}
