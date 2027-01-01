package com.mugsun.boot.db;

import db.migration.V17__gis_feature_wrap_index;
import org.flywaydb.core.Flyway;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** H2 不支持 PG 的匿名块、部分索引和指定冲突目标。仅在测试临时目录适配旧版脚本，V21 原样执行。 */
public final class H2Flyway {
	private H2Flyway() {}

	public static Flyway migrations(DataSource source, Path temp, String target) throws IOException {
		var resources = new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*__*.sql");
		for (var resource : resources) {
			String name = resource.getFilename();
			String sql = resource.getContentAsString(StandardCharsets.UTF_8);
			if (name.startsWith("V1__") || name.startsWith("V18__")) {
				sql = sql.replaceAll("(?ms)^DO \\$\\$.*?^END \\$\\$;", "")
					.replaceAll("(?im)^(CREATE (?:UNIQUE )?INDEX [^;]+?) WHERE [^;]+;", "$1;")
					.replace(" USING btree ", " ")
					.replaceAll("(?i)\\bbpchar\\b", "char")
					.replace("ON CONFLICT (id) DO NOTHING", "ON CONFLICT DO NOTHING");
			}
			Files.writeString(temp.resolve(name), sql);
		}
		return Flyway.configure().dataSource(source).locations("filesystem:" + temp)
			.javaMigrations(new V17__gis_feature_wrap_index()).target(target).placeholderReplacement(false).load();
	}
}
