package com.mugsun.boot.common.web;

import com.mugsun.core.tool.exception.ServiceException;

import java.util.Collection;

/**
 * 分页与批量查询边界收敛：防恶意/误传超大 pageSize、超大批量 ID 列表或未转义 LIKE 通配符导致 OOM 或慢查询拖垮连接池。
 */
public final class PageBounds {

	public static final long DEFAULT_MAX_SIZE = 500L;
	public static final int MAX_BATCH_IDS = 200;

	private PageBounds() {
	}

	/** 规范页码（最小为 1）。 */
	public static long num(long pageNum) {
		return Math.max(pageNum, 1L);
	}

	/** 规范每页条数到 [1, 500]。 */
	public static long size(long pageSize) {
		return size(pageSize, DEFAULT_MAX_SIZE);
	}

	/** 规范每页条数到 [1, max]（max 至少为 1）。 */
	public static long size(long pageSize, long max) {
		long upper = Math.max(max, 1L);
		return Math.min(Math.max(pageSize, 1L), upper);
	}

	/** 限制单次批量操作条数不超过 200。 */
	public static void requireBatchLimit(Collection<?> ids) {
		if (ids != null && ids.size() > MAX_BATCH_IDS) {
			throw new ServiceException("单次最多批量操作 200 条记录，请分批处理");
		}
	}

	/** 转义 SQL LIKE 通配符（\、%、_）。 */
	public static String escapeLike(String raw) {
		if (raw == null) {
			return "";
		}
		return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
	}
}
