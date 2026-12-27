package com.mugsun.boot.system.service;

import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.SqlDialect;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;

/**
 * {@link LocalSystemAnalyticsPort} 六方言 SQL 兼容性单元测试：验证 {@code dept_user} 使用 {@link SqlDialect#castVarchar}，
 * {@code user_growth_7d} 使用 {@link SqlDialect#formatDate}，杜绝裸 {@code CAST(... AS VARCHAR)} / {@code CAST(... AS DATE)}。
 */
class LocalSystemAnalyticsPortTest {

	private final LocalSystemAnalyticsPort port = new LocalSystemAnalyticsPort();

	@Test
	void deptUserUsesDialectCastVarcharAcrossDialectsAndHonorsLimit() {
		for (SqlDialect dialect : SqlDialect.values()) {
			List<String> capturedSql = new ArrayList<>();
			Row r1 = new Row();
			r1.set("name", "研发部");
			r1.set("key", "101");
			r1.set("value", 6L);
			Row r2 = new Row();
			r2.set("name", "产品部");
			r2.set("key", "102");
			r2.set("value", 3L);

			try (MockedStatic<DbDialects> dialects = mockStatic(DbDialects.class);
				 MockedStatic<Db> db = mockStatic(Db.class)) {
				dialects.when(DbDialects::current).thenReturn(dialect);
				db.when(() -> Db.selectListBySql(anyString(), any())).thenAnswer(inv -> {
					capturedSql.add(inv.getArgument(0));
					return List.of(r1, r2);
				});

				List<Map<String, Object>> rows = port.queryDataset("dept_user", "100001", Map.of("limit", "1"));
				assertThat(capturedSql).hasSize(1);
				assertThat(capturedSql.get(0))
					.contains(dialect.castVarchar("d.id"))
					.doesNotContain("AS VARCHAR)");
				assertThat(rows).hasSize(1);
				assertThat(rows.get(0)).containsEntry("name", "研发部").containsEntry("key", "101").containsEntry("value", 6L);
			}
		}
	}

	@Test
	void userGrowth7dUsesDialectFormatDateAcrossDialects() {
		for (SqlDialect dialect : SqlDialect.values()) {
			List<String> capturedSql = new ArrayList<>();
			try (MockedStatic<DbDialects> dialects = mockStatic(DbDialects.class);
				 MockedStatic<Db> db = mockStatic(Db.class)) {
				dialects.when(DbDialects::current).thenReturn(dialect);
				db.when(() -> Db.selectListBySql(anyString(), any())).thenAnswer(inv -> {
					capturedSql.add(inv.getArgument(0));
					return List.of();
				});

				port.queryDataset("user_growth_7d", null, Map.of());
				assertThat(capturedSql).hasSize(1);
				assertThat(capturedSql.get(0))
					.contains(dialect.formatDate("create_time"))
					.doesNotContain("CAST(create_time AS DATE)");
			}
		}
	}
}
