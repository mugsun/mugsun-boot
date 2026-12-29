package com.mugsun.boot.monitor;

import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.demo.ConditionalOnNotDemo;
import com.mugsun.boot.log.spi.LogCleanPort;
import com.mugsun.boot.system.service.ParamService;
import com.mugsun.core.lock.template.LockHandle;
import com.mugsun.core.lock.template.LockTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * 日志保留期清理调度（固定 tick + 内存节流 + 分布式锁）：
 * 定期通过 {@link LogCleanPort} 清理超保留期日志，解耦定时任务服务与日志库表的直接访问。
 */
@Component
@ConditionalOnNotDemo
public class LogCleanJob {

	private static final Logger log = LoggerFactory.getLogger(LogCleanJob.class);

	private final ParamService paramService;
	private final LockTemplate lockTemplate;
	private final LogCleanPort logCleanPort;

	private volatile long lastCleanAt;

	/** 只读演示模式：日志库保留期下限 180 天（访问日志留存 ≥6 个月） */
	static final int DEMO_MIN_RETENTION_DAYS = 180;

	private final boolean demo;

	public LogCleanJob(ParamService paramService, LockTemplate lockTemplate, LogCleanPort logCleanPort,
					   @org.springframework.beans.factory.annotation.Value("${" + com.mugsun.boot.demo.DemoConstants.ENABLED_PROPERTY + ":false}") boolean demo) {
		this.paramService = paramService;
		this.lockTemplate = lockTemplate;
		this.logCleanPort = logCleanPort;
		this.demo = demo;
	}

	@Scheduled(initialDelay = 60_000L, fixedDelay = MonitorConstants.CLEAN_TICK_MS)
	public void tick() {
		long now = System.currentTimeMillis();
		if (now - lastCleanAt < MonitorConstants.CLEAN_INTERVAL_MS) {
			return;
		}
		lastCleanAt = now;
		cleanExpired();
	}

	/** 供 PowerJob 处理器手动触发：立即执行一次保留期清理，返回各表清理条数（不经节流） */
	public Map<String, Integer> cleanNow() {
		return doClean();
	}

	void cleanExpired() {
		doClean();
	}

	private Map<String, Integer> doClean() {
		Optional<LockHandle> lock = lockTemplate.tryLock(MonitorConstants.CLEAN_LOCK_NAME);
		if (lock.isEmpty()) {
			return Map.of();
		}
		try (LockHandle ignored = lock.get()) {
			int apiErrorDays = clampedDays(
				paramService.getValue(MonitorConstants.PARAM_RETENTION_DAYS), MonitorConstants.DEFAULT_RETENTION_DAYS);
			int operDays = clampedDays(
				paramService.getValue(MonitorConstants.PARAM_OPER_RETENTION_DAYS), MonitorConstants.DEFAULT_OPER_RETENTION_DAYS);
			Map<String, Integer> cleaned = logCleanPort.cleanExpired(apiErrorDays, operDays);
			int total = cleaned.values().stream().mapToInt(v -> v == null ? 0 : v).sum();
			log.info("日志保留期清理完成（共 {} 条）：api_log {}，error_log {}，oper_log {}，login_log {}，usual_log {}，data_audit {}，api_key_log {}，oauth_log {}，rate_limit_log {}，notify_record {}（api/error 保留 {} 天，audit/oper 保留 {} 天）",
				total,
				cleaned.getOrDefault("apiLog", 0), cleaned.getOrDefault("errorLog", 0), cleaned.getOrDefault("operLog", 0),
				cleaned.getOrDefault("loginLog", 0), cleaned.getOrDefault("usualLog", 0), cleaned.getOrDefault("dataAudit", 0),
				cleaned.getOrDefault("apiKeyLog", 0), cleaned.getOrDefault("oauthLog", 0),
				cleaned.getOrDefault("rateLimitLog", 0), cleaned.getOrDefault("notifyRecord", 0),
				apiErrorDays, operDays);
			return cleaned;
		}
	}

	private int clampedDays(String value, int def) {
		int days;
		try {
			days = value == null ? def : Integer.parseInt(value.trim());
		} catch (NumberFormatException e) {
			return def;
		}
		int v = days < 1 || days > 3650 ? def : days;
		return retentionFloor(v, demo);
	}

	static int retentionFloor(int days, boolean demo) {
		return demo ? Math.max(days, DEMO_MIN_RETENTION_DAYS) : days;
	}
}
