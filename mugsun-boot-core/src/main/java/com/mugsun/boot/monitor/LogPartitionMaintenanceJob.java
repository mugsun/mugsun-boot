package com.mugsun.boot.monitor;

import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.demo.ConditionalOnNotDemo;
import com.mugsun.core.lock.template.LockHandle;
import com.mugsun.core.lock.template.LockTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * PostgreSQL 日志按月分区自动预建任务（启动自动触发 + 定时月度巡检 + 分布式锁防多节点并发）：
 * 仅在 {@code mugsun.log.partition.enabled=true} 且目标表为 PG 原生分区表（{@code relkind='p'}）时执行，
 * 普通表与非 PG 方言零操作安全跳过。
 */
@Component
@ConditionalOnNotDemo
public class LogPartitionMaintenanceJob {

	private static final Logger log = LoggerFactory.getLogger(LogPartitionMaintenanceJob.class);

	private final LogPartitionProperties properties;
	private final LogPartitionManager partitionManager;
	private final LockTemplate lockTemplate;

	private volatile YearMonth lastMaintainedMonth;

	public LogPartitionMaintenanceJob(LogPartitionProperties properties,
									  LogPartitionManager partitionManager,
									  LockTemplate lockTemplate) {
		this.properties = properties;
		this.partitionManager = partitionManager;
		this.lockTemplate = lockTemplate;
	}

	/** 应用就绪后幂等预建当月及未来 3 个月分区（异常仅记录告警，绝不阻塞启动） */
	@EventListener(ApplicationReadyEvent.class)
	public void onApplicationReady() {
		if (!properties.isEnabled()) {
			return;
		}
		try {
			maintainFor(YearMonth.now());
		} catch (RuntimeException e) {
			log.warn("启动期日志月度分区预建跳过（待定时调度重试）：{}", e.getMessage());
		}
	}

	/** 每日凌晨低峰巡检：跨月自动预建未来 3 个月分区，防 1 号窗口期服务重启漏建 */
	@Scheduled(cron = "${mugsun.log.partition.cron:0 15 2 * * ?}")
	public void scheduledMaintain() {
		if (!properties.isEnabled()) {
			return;
		}
		YearMonth current = YearMonth.now();
		if (current.equals(lastMaintainedMonth)) {
			return;
		}
		maintainFor(current);
	}

	/** 手动或 PowerJob 触发：立即执行一轮分区预建（绕过内存月度节流，仍走分布式锁） */
	public Map<String, Integer> maintainNow() {
		if (!properties.isEnabled()) {
			return Map.of();
		}
		return maintainFor(YearMonth.now());
	}

	Map<String, Integer> maintainFor(YearMonth baseMonth) {
		Optional<LockHandle> lock = lockTemplate.tryLock(MonitorConstants.PARTITION_LOCK_NAME);
		if (lock.isEmpty()) {
			log.debug("未获取日志分区维护锁，跳过本轮预建");
			return Map.of();
		}
		try (LockHandle ignored = lock.get()) {
			Map<String, Integer> created = partitionManager.prebuildUpcomingPartitions(baseMonth);
			lastMaintainedMonth = baseMonth;
			if (!created.isEmpty()) {
				int total = created.values().stream().mapToInt(v -> v == null ? 0 : v).sum();
				log.info("PG 日志月度分区维护完成（基准月 {}，新建 {} 个分区）：{}", baseMonth, total, created);
			}
			return new LinkedHashMap<>(created);
		}
	}
}
