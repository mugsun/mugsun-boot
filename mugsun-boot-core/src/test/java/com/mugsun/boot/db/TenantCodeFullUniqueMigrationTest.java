package com.mugsun.boot.db;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 基线租户编码唯一约束段（不连库）：各套方言均保证 uk_tenant_code 全量唯一（uk_tenant_ds_code 不动），且查重先于 DDL */
class TenantCodeFullUniqueMigrationTest {

	private static String read(String dir) {
		return MigrationBaseline.section(dir, "tenant-code-full-unique");
	}

	@ParameterizedTest
	@ValueSource(strings = {"migration", "migration-og", "migration-dm"})
	void restoresFullUniqueAfterDuplicateCheck(String dir) throws Exception {
		String sql = read(dir);
		String body = sql.lines().filter(l -> !l.trim().startsWith("--")).reduce("", (a, b) -> a + b + "\n");
		assertThat(body).contains("CREATE UNIQUE INDEX uk_tenant_code ON sys_tenant (tenant_code);");
		assertThat(body).as("数据源编号索引保持只约束未删除行，V11 不动").doesNotContain("uk_tenant_ds_code");
		assertThat(body).doesNotContain("is_deleted");
		assertThat(body.indexOf("V11 升级中止")).isPositive().isLessThan(body.indexOf("DROP INDEX"));
	}

	@org.junit.jupiter.api.Test
	void mysqlRestoresFullUniqueOnTenantCode() {
		String body = read("migration-mysql").lines()
			.filter(l -> !l.trim().startsWith("--"))
			.reduce("", (a, b) -> a + b + "\n");
		assertThat(body).contains("DROP INDEX uk_tenant_code ON sys_tenant;");
		assertThat(body).contains("CREATE UNIQUE INDEX uk_tenant_code ON sys_tenant (tenant_code);");
		assertThat(body).as("数据源编号索引保持只约束未删除行，V11 不动").doesNotContain("uk_tenant_ds_code");
		assertThat(body).doesNotContain("is_deleted");
	}
}
