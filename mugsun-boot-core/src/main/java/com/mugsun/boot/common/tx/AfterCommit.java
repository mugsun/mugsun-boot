package com.mugsun.boot.common.tx;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 事务提交后回调：事务激活时注册提交后执行（避免回滚后执行到不存在数据的动作），否则立即执行。
 * <p>
 * 嵌套场景：
 * <ul>
 *   <li>在当前已提交事务的 {@code afterCommit} 回调内部直接再次调用本方法时，同一同步列表已进入提交阶段
 *       （Spring 不会再回调向该列表新增的同步），因此立即执行；</li>
 *   <li>若回调内部开启了 {@code REQUIRES_NEW} 新事务，Spring 会挂起旧同步列表并新建独立同步列表，
 *       此时应注册到新事务的提交后回调，等新事务真正提交后再触发（杜绝异步线程早于新事务提交查询导致漏读）。</li>
 * </ul>
 */
public final class AfterCommit {

	private static final ThreadLocal<TransactionSynchronization> FIRING_SYNC = new ThreadLocal<>();

	private AfterCommit() {
	}

	/** 当前线程是否正处于当前活跃事务同步的 afterCommit 回调中（尚未切入 REQUIRES_NEW 新事务）。 */
	public static boolean isCurrentSynchronizationCommitting() {
		TransactionSynchronization firing = FIRING_SYNC.get();
		return firing != null
			&& TransactionSynchronizationManager.isSynchronizationActive()
			&& TransactionSynchronizationManager.getSynchronizations().contains(firing);
	}

	public static void execute(Runnable action) {
		if (TransactionSynchronizationManager.isSynchronizationActive() && !isCurrentSynchronizationCommitting()) {
			TransactionSynchronization sync = new TransactionSynchronization() {
				@Override
				public void afterCommit() {
					TransactionSynchronization previous = FIRING_SYNC.get();
					FIRING_SYNC.set(this);
					try {
						action.run();
					} finally {
						if (previous == null) {
							FIRING_SYNC.remove();
						} else {
							FIRING_SYNC.set(previous);
						}
					}
				}
			};
			TransactionSynchronizationManager.registerSynchronization(sync);
		} else {
			action.run();
		}
	}
}
