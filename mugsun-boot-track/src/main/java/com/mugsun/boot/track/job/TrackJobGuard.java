package com.mugsun.boot.track.job;

import com.mugsun.core.lock.template.LockHandle;
import com.mugsun.core.lock.template.LockTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * 埋点调度任务的互斥（G88 LogCleanJob 同款范式）：多副本部署时同一任务只在一个节点执行，用通用的分布式锁（{@link LockTemplate}）。
 * <p>锁在任务执行期间自动续期；持锁节点宕机后没人续期，锁在一个租期（默认 30 秒）内自己放开。
 * <p>Redis 不可用时 fail-open 放行（rollup 全窗口幂等覆盖，并发重算结果一致，不构成正确性风险）。
 * <p>当 {@code mugsun.track.flyway-enabled=false}（且未显式设 {@code mugsun.track.jobs-enabled=true}）时自动跳过定时调度，
 * 避免无埋点库部署（如信创单库环境）出现 {@code HikariPool-2} 无限重连日志风暴。
 */
@Component
public class TrackJobGuard {

	private static final Logger log = LoggerFactory.getLogger(TrackJobGuard.class);

	private final LockTemplate lockTemplate;
	private final boolean schedulingDisabled;

	@Autowired
	public TrackJobGuard(LockTemplate lockTemplate,
						 @Value("${mugsun.track.jobs-enabled:${mugsun.track.flyway-enabled:true}}") boolean jobsEnabled) {
		this.lockTemplate = lockTemplate;
		this.schedulingDisabled = !jobsEnabled;
	}

	public TrackJobGuard(LockTemplate lockTemplate) {
		this(lockTemplate, true);
	}

	/** 定时调度是否被禁用（例如 {@code mugsun.track.flyway-enabled=false} 无埋点库部署）。 */
	public boolean isSchedulingDisabled() {
		return schedulingDisabled;
	}

	/**
	 * 持锁执行动作；未获锁（他节点在跑）返回 {@code lockMissFallback} 跳过本轮。
	 *
	 * @param lockName 锁名，见 {@code TrackConstants.LOCK_*}
	 */
	public <T> T withLock(String lockName, Supplier<T> action, T lockMissFallback) {
		return withLock(lockName, action, lockMissFallback, false);
	}

	/**
	 * 故障时关闭的持锁执行：锁服务不可用时<b>跳过本轮</b>而不是无锁执行。
	 * 供分区维护这类「并发执行会重复搬数/重复插行」的任务用——幂等重算类任务用上面的 withLock 放行即可。
	 */
	public <T> T withLockFailClosed(String lockName, Supplier<T> action, T lockMissFallback) {
		return withLock(lockName, action, lockMissFallback, true);
	}

	private <T> T withLock(String lockName, Supplier<T> action, T lockMissFallback, boolean failClosed) {
		Optional<LockHandle> lock;
		try {
			lock = lockTemplate.tryLock(lockName);
		} catch (RuntimeException e) {
			if (failClosed) {
				log.error("调度锁 Redis 不可用，本轮跳过（该任务并发执行不安全）：{}", e.getMessage());
				return lockMissFallback;
			}
			// Redis 故障降级：直接执行（任务均为幂等重算，并发执行结果一致）
			log.warn("调度锁 Redis 不可用，本次放行执行（幂等任务无副作用）：{}", e.getMessage());
			return action.get();
		}
		if (lock.isEmpty()) {
			return lockMissFallback;
		}
		try (LockHandle ignored = lock.get()) {
			return action.get();
		}
	}
}
