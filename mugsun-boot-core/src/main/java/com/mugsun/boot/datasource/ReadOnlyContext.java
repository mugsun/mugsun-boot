package com.mugsun.boot.datasource;

import java.util.function.Supplier;

/**
 * 读写分离线程上下文：提供「强制走主库」逃生口（如刚写入后的强一致读），支持嵌套可重入。
 */
public final class ReadOnlyContext {

	private static final ThreadLocal<Integer> FORCE_PRIMARY_DEPTH = ThreadLocal.withInitial(() -> 0);
	private static final ThreadLocal<Integer> READ_ONLY_DEPTH = ThreadLocal.withInitial(() -> 0);

	private ReadOnlyContext() {
	}

	/** 在当前作用域内强制走主库（忽略内部嵌套的 {@link ReadOnly} 路由） */
	public static <T> T forcePrimary(Supplier<T> action) {
		FORCE_PRIMARY_DEPTH.set(FORCE_PRIMARY_DEPTH.get() + 1);
		try {
			return action.get();
		} finally {
			int next = FORCE_PRIMARY_DEPTH.get() - 1;
			if (next <= 0) {
				FORCE_PRIMARY_DEPTH.remove();
			} else {
				FORCE_PRIMARY_DEPTH.set(next);
			}
		}
	}

	public static void forcePrimary(Runnable action) {
		forcePrimary(() -> {
			action.run();
			return null;
		});
	}

	public static boolean isPrimaryForced() {
		return FORCE_PRIMARY_DEPTH.get() > 0;
	}

	public static boolean isReadOnlyActive() {
		return READ_ONLY_DEPTH.get() > 0;
	}

	static void enterReadOnly() {
		READ_ONLY_DEPTH.set(READ_ONLY_DEPTH.get() + 1);
	}

	static void exitReadOnly() {
		int next = READ_ONLY_DEPTH.get() - 1;
		if (next <= 0) {
			READ_ONLY_DEPTH.remove();
		} else {
			READ_ONLY_DEPTH.set(next);
		}
	}
}
