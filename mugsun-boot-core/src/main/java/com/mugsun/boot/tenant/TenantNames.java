package com.mugsun.boot.tenant;

import com.mugsun.boot.config.BizTables;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 按租户编号聚合的图表数据（[{name,value}]，name 为 tenant_id）：把 name 换成租户名称，没有名称时保留编号。
 * 运行时优先走 {@link com.mugsun.boot.tenant.spi.TenantLookupPort}，无注入时回落本地表查询。
 */
public final class TenantNames {

	private static volatile Supplier<Map<String, String>> nameSupplier;

	private TenantNames() {
	}

	/** 由 Spring 启动期绑定租户名称查询源（传 null 恢复默认回落） */
	public static void setNameSupplier(Supplier<Map<String, String>> supplier) {
		nameSupplier = supplier;
	}

	public static List<Row> label(List<Row> rows) {
		if (rows == null || rows.isEmpty()) {
			return rows;
		}
		Supplier<Map<String, String>> supplier = nameSupplier;
		Map<String, String> names = supplier != null
			? supplier.get()
			: toNameMap(Db.selectListBySql(nameSql(BizTables.of("sys_tenant"))));
		if (names == null || names.isEmpty()) {
			return rows;
		}
		for (Row row : rows) {
			Object code = row.get("name");
			String name = code == null ? null : names.get(code.toString());
			if (name != null) {
				row.set("name", name);
			}
		}
		return rows;
	}

	/** 列名用带引号的小写别名：达梦/金仓等未加引号的列名会返回大写，Row.get 区分大小写会取到 null。 */
	static String nameSql(String table) {
		return "SELECT tenant_code AS \"tenant_code\", tenant_name AS \"tenant_name\" FROM " + table + " WHERE is_deleted = 0";
	}

	static Map<String, String> toNameMap(List<Row> tenants) {
		Map<String, String> names = new HashMap<>();
		for (Row t : tenants) {
			Object code = t.get("tenant_code");
			Object name = t.get("tenant_name");
			if (code != null && name != null && !name.toString().isBlank()) {
				names.put(code.toString(), name.toString().trim());
			}
		}
		return names;
	}
}
