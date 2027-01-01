package com.mugsun.boot.common.tx;

import com.mugsun.core.lock.template.LockHandle;
import com.mugsun.core.lock.template.LockTemplate;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.function.Supplier;

/** 让持锁区间覆盖事务的提交和回滚。未进入事务时由调用线程释放。 */
public final class TransactionLocks {

	private TransactionLocks() {
	}

	public static <T> T execute(LockTemplate locks, String name, Supplier<ServiceException> busy, Supplier<T> action) {
		LockHandle handle = locks.tryLock(name).orElseThrow(busy);
		boolean deferred = false;
		try {
			if (TransactionSynchronizationManager.isActualTransactionActive()
					&& TransactionSynchronizationManager.isSynchronizationActive()) {
				locks.releaseAfterTransaction(handle);
				deferred = true;
			}
			return action.get();
		} finally {
			if (!deferred) {
				handle.close();
			}
		}
	}
}
