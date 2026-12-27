package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.config.BizTables;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.system.spi.FormSchemaSnapshot;
import com.mugsun.boot.system.spi.OverviewCounts;
import com.mugsun.boot.system.spi.ReportDatasetMeta;
import com.mugsun.boot.system.spi.SystemAnalyticsPort;
import com.mugsun.boot.tenant.TenantNames;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统域聚合统计与无状态报表数据集本地实现：集中承载对 sys_user / sys_dept / sys_role 的白名单聚合查询。
 */
@Service
public class LocalSystemAnalyticsPort implements SystemAnalyticsPort {

	private static final List<ReportDatasetMeta> DATASETS = List.of(
		new ReportDatasetMeta("user_status", "用户状态分布", "org", "按启用/停用状态汇总账号数量", List.of("name", "key", "value")),
		new ReportDatasetMeta("tenant_user", "租户用户数", "tenant", "按租户统计未删除账号分布", List.of("name", "key", "value")),
		new ReportDatasetMeta("dept_user", "部门人员分布", "org", "按部门汇总在岗成员数量", List.of("name", "key", "value")),
		new ReportDatasetMeta("role_user", "角色授权分布", "security", "按角色统计已授权用户数量", List.of("name", "key", "value")),
		new ReportDatasetMeta("user_growth_7d", "近 7 天新增用户", "growth", "近 7 天每日新建账号趋势", List.of("name", "key", "value"))
	);

	@Override
	public OverviewCounts overviewCounts(String tenantId) {
		return new OverviewCounts(
			countTable(BizTables.of("sys_user"), tenantId),
			countTable(BizTables.of("sys_dept"), tenantId),
			countTable(BizTables.of("sys_role"), tenantId)
		);
	}

	@Override
	public List<ReportDatasetMeta> listDatasets() {
		return DATASETS;
	}

	@Override
	public boolean supportsDataset(String key) {
		if (key == null || key.isBlank()) {
			return false;
		}
		return DATASETS.stream().anyMatch(d -> d.key().equals(key));
	}

	@Override
	public List<Map<String, Object>> queryDataset(String key, String tenantId, Map<String, String> filters) {
		if (key == null || key.isBlank()) {
			return List.of();
		}
		String userTbl = BizTables.of("sys_user");
		String deptTbl = BizTables.of("sys_dept");
		String roleTbl = BizTables.of("sys_role");
		String userRoleTbl = BizTables.of("sys_user_role");
		List<Row> rows = switch (key) {
			case "user_status" -> tenantId == null
				? Db.selectListBySql(
					"SELECT CASE status WHEN 1 THEN '启用' ELSE '停用' END AS \"name\", "
						+ "CASE status WHEN 1 THEN 'enabled' ELSE 'disabled' END AS \"key\", count(*) AS \"value\" "
						+ "FROM " + userTbl + " WHERE is_deleted = 0 GROUP BY status ORDER BY status")
				: Db.selectListBySql(
					"SELECT CASE status WHEN 1 THEN '启用' ELSE '停用' END AS \"name\", "
						+ "CASE status WHEN 1 THEN 'enabled' ELSE 'disabled' END AS \"key\", count(*) AS \"value\" "
						+ "FROM " + userTbl + " WHERE is_deleted = 0 AND tenant_id = ? GROUP BY status ORDER BY status",
					tenantId);
			case "tenant_user" -> {
				List<Row> raw = Db.selectListBySql(
					"SELECT COALESCE(tenant_id, '未分配') AS \"name\", "
						+ "CASE WHEN tenant_id IS NULL THEN 'unassigned' ELSE NULL END AS \"key\", count(*) AS \"value\" "
						+ "FROM " + userTbl + " WHERE is_deleted = 0 GROUP BY tenant_id ORDER BY tenant_id");
				boolean labelTenant = filters != null && "true".equalsIgnoreCase(filters.get("labelTenant"));
				yield labelTenant ? TenantNames.label(raw) : raw;
			}
			case "dept_user" -> {
				String idExpr = DbDialects.current().castVarchar("d.id");
				yield tenantId == null
					? Db.selectListBySql(
						"SELECT d.dept_name AS \"name\", " + idExpr + " AS \"key\", count(u.id) AS \"value\" "
							+ "FROM " + deptTbl + " d LEFT JOIN " + userTbl + " u ON u.dept_id = d.id AND u.is_deleted = 0 "
							+ "WHERE d.is_deleted = 0 GROUP BY d.id, d.dept_name ORDER BY count(u.id) DESC, d.id ASC")
					: Db.selectListBySql(
						"SELECT d.dept_name AS \"name\", " + idExpr + " AS \"key\", count(u.id) AS \"value\" "
							+ "FROM " + deptTbl + " d LEFT JOIN " + userTbl + " u ON u.dept_id = d.id AND u.is_deleted = 0 "
							+ "WHERE d.is_deleted = 0 AND d.tenant_id = ? GROUP BY d.id, d.dept_name ORDER BY count(u.id) DESC, d.id ASC",
						tenantId);
			}
			case "role_user" -> tenantId == null
				? Db.selectListBySql(
					"SELECT r.role_name AS \"name\", r.role_code AS \"key\", count(ur.user_id) AS \"value\" "
						+ "FROM " + roleTbl + " r LEFT JOIN " + userRoleTbl + " ur ON ur.role_id = r.id AND ur.is_deleted = 0 "
						+ "WHERE r.is_deleted = 0 GROUP BY r.id, r.role_name, r.role_code ORDER BY count(ur.user_id) DESC, r.id ASC")
				: Db.selectListBySql(
					"SELECT r.role_name AS \"name\", r.role_code AS \"key\", count(ur.user_id) AS \"value\" "
						+ "FROM " + roleTbl + " r LEFT JOIN " + userRoleTbl + " ur ON ur.role_id = r.id AND ur.is_deleted = 0 "
						+ "WHERE r.is_deleted = 0 AND r.tenant_id = ? GROUP BY r.id, r.role_name, r.role_code ORDER BY count(ur.user_id) DESC, r.id ASC",
					tenantId);
			case "user_growth_7d" -> {
				LocalDateTime since = LocalDate.now().minusDays(6).atStartOfDay();
				String dayExpr = DbDialects.current().formatDate("create_time");
				yield tenantId == null
					? Db.selectListBySql(
						"SELECT " + dayExpr + " AS \"name\", " + dayExpr + " AS \"key\", count(*) AS \"value\" "
							+ "FROM " + userTbl + " WHERE is_deleted = 0 AND create_time >= ? "
							+ "GROUP BY " + dayExpr + " ORDER BY " + dayExpr + " ASC", since)
					: Db.selectListBySql(
						"SELECT " + dayExpr + " AS \"name\", " + dayExpr + " AS \"key\", count(*) AS \"value\" "
							+ "FROM " + userTbl + " WHERE is_deleted = 0 AND tenant_id = ? AND create_time >= ? "
							+ "GROUP BY " + dayExpr + " ORDER BY " + dayExpr + " ASC", tenantId, since);
			}
			default -> List.of();
		};
		return normalizeRows(rows, filters);
	}

	@Override
	public FormSchemaSnapshot findActiveForm(String formKey, String tenantId) {
		if (formKey == null || formKey.isBlank()) {
			return null;
		}
		String tenant = tenantId == null || tenantId.isBlank() ? TenantConstants.DEFAULT_TENANT_ID : tenantId;
		List<Row> rows = Db.selectListBySql(
			"select name as \"n\", form_schema as \"s\", form_option as \"o\" "
				+ "from " + BizTables.of("sys_form") + " where form_key = ? and is_deleted = 0 and status = 1"
				+ " and tenant_id in (?, ?) order by case when tenant_id = ? then 0 else 1 end",
			formKey, tenant, TenantConstants.DEFAULT_TENANT_ID, tenant);
		if (rows.isEmpty()) {
			return null;
		}
		Row form = rows.get(0);
		String schema = form.getString("s");
		if (schema == null) {
			return null;
		}
		return new FormSchemaSnapshot(form.getString("n"), schema, form.getString("o"));
	}

	private long countTable(String table, String tenantId) {
		Row row = tenantId == null
			? Db.selectOneBySql("select count(*) as \"c\" from " + table + " where is_deleted = 0")
			: Db.selectOneBySql("select count(*) as \"c\" from " + table + " where is_deleted = 0 and tenant_id = ?", tenantId);
		return longVal(row, "c");
	}

	private static List<Map<String, Object>> normalizeRows(List<Row> rows, Map<String, String> filters) {
		String keyword = filters == null ? null : filters.get("keyword");
		String kw = keyword == null ? "" : keyword.trim().toLowerCase();
		int limit = 200;
		if (filters != null && filters.get("limit") != null) {
			try {
				limit = Math.max(1, Math.min(500, Integer.parseInt(filters.get("limit").trim())));
			} catch (NumberFormatException ignored) {
				// 保持默认上限
			}
		}
		List<Map<String, Object>> result = new ArrayList<>();
		for (Row row : rows) {
			Object nameObj = getIgnoreCase(row, "name");
			Object keyObj = getIgnoreCase(row, "key");
			Object valObj = getIgnoreCase(row, "value");
			String nameStr = nameObj == null ? "" : String.valueOf(nameObj);
			if (!kw.isEmpty() && !nameStr.toLowerCase().contains(kw)) {
				continue;
			}
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("name", nameObj == null ? null : nameStr);
			item.put("key", keyObj == null ? null : String.valueOf(keyObj));
			item.put("value", valObj instanceof Number n ? n.longValue() : 0L);
			result.add(item);
			if (result.size() >= limit) {
				break;
			}
		}
		return result;
	}

	private static Object getIgnoreCase(Row row, String col) {
		Object v = row.get(col);
		if (v == null) {
			v = row.get(col.toUpperCase());
		}
		if (v == null) {
			v = row.get(col.toLowerCase());
		}
		return v;
	}

	private static long longVal(Row row, String col) {
		if (row == null) {
			return 0;
		}
		Long v = row.getLong(col);
		if (v == null) {
			v = row.getLong(col.toUpperCase());
		}
		if (v == null) {
			v = row.getLong(col.toLowerCase());
		}
		return v == null ? 0 : v;
	}
}
