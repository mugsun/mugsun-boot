package com.mugsun.boot.common.mask;

import java.util.List;
import java.util.function.Supplier;

/**
 * 请求权限快照只用于输出，缺失时隐藏受控字段。实体查询、更新始终使用原值。
 * {@link #maskedRead} 仅用于审计，在作用域内即使是超管也只能得到脱敏值。
 */
public final class FieldMaskContext {

	private static final ThreadLocal<List<String>> HOLDER = new ThreadLocal<>();
	private static final ThreadLocal<Boolean> MASK_ONLY = new ThreadLocal<>();

	private FieldMaskContext() {
	}

	/** 缓存当前用户权限码快照 */
	public static void resolve(List<String> permissions) {
		HOLDER.set(permissions);
	}

	/** 读取权限码快照，未解析返回 null */
	public static List<String> current() {
		return HOLDER.get();
	}

	/** 清理快照，防止线程复用泄漏 */
	public static void clear() {
		HOLDER.remove();
	}

	/** 是否处于恒脱敏读模式 */
	public static boolean isMaskOnly() {
		return Boolean.TRUE.equals(MASK_ONLY.get());
	}

	/** 恒脱敏读：作用域内所有受控字段恒取脱敏值（供审计快照等内部读，与角色无关、不落明文） */
	public static <T> T maskedRead(Supplier<T> supplier) {
		Boolean previous = MASK_ONLY.get();
		MASK_ONLY.set(Boolean.TRUE);
		try {
			return supplier.get();
		} finally {
			if (previous == null) {
				MASK_ONLY.remove();
			} else {
				MASK_ONLY.set(previous);
			}
		}
	}
}
