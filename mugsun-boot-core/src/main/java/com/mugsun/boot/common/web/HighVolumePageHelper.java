package com.mugsun.boot.common.web;

import com.mybatisflex.core.BaseMapper;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 百万/千万级高频大表分页优化器（跨 PG / MySQL 8 / openGauss / 达梦 / 金仓五库方言通用）：
 * 1. 大表短 TTL 总数缓存：仅当真实 COUNT(*) >= 10,000 时缓存 5 秒，小表与单测始终实时计数；
 * 2. 深分页两阶段延迟关联：当 offset >= 1,000 时，先仅查索引列 id（Index-Only Scan），再按 id 集回表取 20 行，
 *    将千万行深分页回表量从 O(offset) 降至 O(pageSize)。
 */
public final class HighVolumePageHelper {

	public static final long COUNT_CACHE_THRESHOLD = 10_000L;
	public static final long COUNT_CACHE_TTL_MS = 5_000L;
	public static final long DEFERRED_JOIN_OFFSET = 1_000L;
	private static final int MAX_CACHE_ENTRIES = 2_048;

	private record CachedCount(long value, long expiresAtMs) {
	}

	private static final ConcurrentHashMap<String, CachedCount> COUNT_CACHE = new ConcurrentHashMap<>();

	private HighVolumePageHelper() {
	}

	/** 仅当大表（>=10,000 行）时启用短 TTL 总数缓存，避免小表或测试读到陈旧总数。 */
	public static long resolveTotalCount(String table, String tenantKey, String filterKey, LongSupplier counter) {
		String key = cacheKey(table, tenantKey, filterKey);
		long now = System.currentTimeMillis();
		CachedCount hit = COUNT_CACHE.get(key);
		if (hit != null && hit.expiresAtMs > now) {
			return hit.value;
		}
		long count = counter.getAsLong();
		if (count >= COUNT_CACHE_THRESHOLD) {
			if (COUNT_CACHE.size() >= MAX_CACHE_ENTRIES) {
				COUNT_CACHE.clear();
			}
			COUNT_CACHE.put(key, new CachedCount(count, now + COUNT_CACHE_TTL_MS));
		} else if (hit != null) {
			COUNT_CACHE.remove(key);
		}
		return count;
	}

	/** 写/删操作发生时主动失效指定表与租户的总数缓存。 */
	public static void evict(String table, String tenantKey) {
		String prefix = (table == null ? "" : table) + "|" + (tenantKey == null ? "*" : tenantKey) + "|";
		COUNT_CACHE.keySet().removeIf(k -> k.startsWith(prefix));
	}

	/** 清空全部缓存（供测试隔离使用）。 */
	public static void clearAll() {
		COUNT_CACHE.clear();
	}

	/** 当偏移量 >= 1,000 行时启用两阶段延迟关联，避免深分页丢弃大量堆表行。 */
	public static boolean shouldUseDeferredJoin(long pageNum, long pageSize) {
		long safeNum = Math.max(pageNum, 1L);
		long safeSize = Math.max(pageSize, 1L);
		return (safeNum - 1L) * safeSize >= DEFERRED_JOIN_OFFSET;
	}

	/** 按索引查出的有序 id 列表重排回表记录，确保严格保留原始排序。 */
	public static <T> Page<T> assembleDeferredPage(long pageNum, long pageSize, long totalRow,
												   List<Long> orderedIds, List<T> unorderedRows,
												   Function<T, Long> idExtractor) {
		if (orderedIds == null || orderedIds.isEmpty() || unorderedRows == null || unorderedRows.isEmpty()) {
			return new Page<>(List.of(), pageNum, pageSize, totalRow);
		}
		Map<Long, T> byId = new HashMap<>(unorderedRows.size() * 2);
		for (T row : unorderedRows) {
			Long id = idExtractor.apply(row);
			if (id != null) {
				byId.put(id, row);
			}
		}
		List<T> ordered = new ArrayList<>(orderedIds.size());
		for (Long id : orderedIds) {
			T row = byId.get(id);
			if (row != null) {
				ordered.add(row);
			}
		}
		return new Page<>(ordered, pageNum, pageSize, totalRow);
	}

	/**
	 * 高频大表按 id 倒序分页统一入口（浅分页复用缓存总数，深分页自动切换两阶段延迟关联）。
	 *
	 * @param filterQuerySupplier 每次调用返回一个全新的仅含 WHERE 条件的 QueryWrapper（不含 select/orderBy）
	 */
	public static <T> Page<T> paginateByIdDesc(BaseMapper<T> mapper,
											   String table,
											   String tenantKey,
											   String filterKey,
											   long pageNum,
											   long pageSize,
											   Supplier<QueryWrapper> filterQuerySupplier,
											   Function<T, Long> idExtractor) {
		return paginateByIdDesc(mapper, table, tenantKey, filterKey, pageNum, pageSize,
			filterQuerySupplier, idExtractor, (String[]) null);
	}

	/**
	 * 高频大表按 id 倒序分页统一入口（支持显式列投影，剥离 TEXT/JSONB 大字段）：
	 * 浅分页直接 {@code SELECT <columns>}；深分页第 2 阶段改走 {@code SELECT <columns> WHERE id IN (...)}，
	 * 彻底杜绝 {@code selectListByIds} 触发 {@code SELECT *} 回表读大字段。
	 *
	 * @param selectColumns 投影列名清单（可空；若非空且遗漏 {@code id} 会自动补齐以支撑保序重排）
	 */
	public static <T> Page<T> paginateByIdDesc(BaseMapper<T> mapper,
											   String table,
											   String tenantKey,
											   String filterKey,
											   long pageNum,
											   long pageSize,
											   Supplier<QueryWrapper> filterQuerySupplier,
											   Function<T, Long> idExtractor,
											   String... selectColumns) {
		long safeNum = PageBounds.num(pageNum);
		long safeSize = PageBounds.size(pageSize);
		long total = resolveTotalCount(table, tenantKey, filterKey,
			() -> mapper.selectCountByQuery(filterQuerySupplier.get()));
		if (total <= 0) {
			return new Page<>(List.of(), safeNum, safeSize, 0);
		}
		String[] cols = normalizeSelectColumns(selectColumns);
		if (!shouldUseDeferredJoin(safeNum, safeSize)) {
			QueryWrapper fullQuery = filterQuerySupplier.get();
			if (cols != null) {
				fullQuery.select(cols);
			}
			fullQuery.orderBy("id", false);
			return mapper.paginate(PageBounds.num(safeNum), PageBounds.size(safeSize), total, fullQuery);
		}
		QueryWrapper idQuery = filterQuerySupplier.get().select("id").orderBy("id", false);
		Page<Long> idPage = mapper.paginateAs(PageBounds.num(safeNum), PageBounds.size(safeSize), total, idQuery, Long.class);
		List<Long> ids = idPage == null || idPage.getRecords() == null ? List.of() : idPage.getRecords();
		if (ids.isEmpty()) {
			return new Page<>(List.of(), safeNum, safeSize, total);
		}
		List<T> rows = cols != null
			? mapper.selectListByQuery(QueryWrapper.create().select(cols).in("id", ids))
			: mapper.selectListByIds(ids);
		return assembleDeferredPage(safeNum, safeSize, total, ids, rows, idExtractor);
	}

	private static String[] normalizeSelectColumns(String... selectColumns) {
		if (selectColumns == null || selectColumns.length == 0) {
			return null;
		}
		List<String> normalized = new ArrayList<>(selectColumns.length + 1);
		boolean hasId = false;
		for (String col : selectColumns) {
			if (col == null || col.isBlank()) {
				continue;
			}
			String trimmed = col.trim();
			if ("id".equalsIgnoreCase(trimmed)) {
				hasId = true;
			}
			normalized.add(trimmed);
		}
		if (normalized.isEmpty()) {
			return null;
		}
		if (!hasId) {
			normalized.add(0, "id");
		}
		return normalized.toArray(String[]::new);
	}

	private static String cacheKey(String table, String tenantKey, String filterKey) {
		return (table == null ? "" : table) + "|" + (tenantKey == null ? "*" : tenantKey) + "|" + (filterKey == null ? "" : filterKey);
	}
}
