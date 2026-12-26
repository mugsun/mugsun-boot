package com.mugsun.boot.arch;

import com.mugsun.boot.gen.DdlService;
import com.mugsun.boot.online.OnlineService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构守卫：主库六方言迁移目录（PG / 达梦 / openGauss / MySQL / Oracle / SQL Server）下全部
 * {@code V*.sql}（单基线 {@code V1__baseline.sql} 及后续增量）里的平台表，
 * 除明确放行的代码生成示例表外，必须同时受 {@link DdlService#isProtectedTable(String)} 与
 * {@link OnlineService#isRuntimeProtectedTable(String)} 保护。
 */
class ProtectedTableGuardTest {

	/** 允许作为代码生成/在线表单示例的演示业务表（仅此 4 张，其余所有主库平台表必须受保护） */
	static final Set<String> ALLOWED_DEMO_TABLES = Set.of(
		"gen_category", "gen_order", "gen_order_item", "gen_product");

	private static final List<String> MIGRATION_DIRS = List.of(
		"mugsun-boot-core/src/main/resources/db/migration",
		"mugsun-boot-core/src/main/resources/db/migration-dm",
		"mugsun-boot-core/src/main/resources/db/migration-og",
		"mugsun-boot-core/src/main/resources/db/migration-mysql",
		"mugsun-boot-core/src/main/resources/db/migration-oracle",
		"mugsun-boot-core/src/main/resources/db/migration-sqlserver"
	);

	private static final Pattern CREATE_TABLE = Pattern.compile(
		"(?i)CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?:(?:\"?[a-zA-Z][a-zA-Z0-9_]*\"?)\\.)?(?:\"?)([a-zA-Z][a-zA-Z0-9_]*)(?:\"?)\\s*\\(");

	@Test
	@DisplayName("六方言迁移目录中全部 V*.sql 平台表均受 DdlService 与 OnlineService 双重保护且口径一致")
	void allMigrationTablesAreProtectedByDdlAndOnlineServices() throws IOException {
		Path root = repoRoot();
		Map<String, Integer> perDirCounts = new LinkedHashMap<>();
		List<String> violations = scanMigrationDirs(root, perDirCounts);
		for (String relDir : MIGRATION_DIRS) {
			assertThat(perDirCounts.getOrDefault(relDir, 0))
				.as("方言迁移目录至少应扫到 1 份 V*.sql：" + relDir)
				.isGreaterThanOrEqualTo(1);
		}
		assertThat(violations)
			.as("发现未受保护的平台表。请将其前缀或精确表名同步加入 DdlService.PROTECTED/PROTECTED_EXACT 与 "
				+ "OnlineService.RUNTIME_PROTECTED_PREFIXES/RUNTIME_PROTECTED_EXACT")
			.isEmpty();
	}

	@Test
	@DisplayName("反证夹具：后续增量脚本 V18__*.sql 新增未加保护前缀或带 schema 前缀的平台表均会被守卫拦下")
	void guardRejectsUnprotectedNewIncrementalMigrationTable(@TempDir Path tmp) throws IOException {
		Path dir = tmp.resolve("mugsun-boot-core/src/main/resources/db/migration");
		Files.createDirectories(dir);
		Files.writeString(dir.resolve("V18__new_iot.sql"),
			"CREATE TABLE iot_device (id BIGINT PRIMARY KEY);\nCREATE TABLE public.iot_metric (id BIGINT PRIMARY KEY);\n",
			StandardCharsets.UTF_8);

		Map<String, Integer> perDirCounts = new LinkedHashMap<>();
		List<String> violations = scanMigrationDirs(tmp, perDirCounts);
		assertThat(perDirCounts.get("mugsun-boot-core/src/main/resources/db/migration")).isEqualTo(1);
		assertThat(violations).hasSize(2);
		assertThat(violations.get(0)).contains("V18__new_iot.sql").contains("iot_device");
		assertThat(violations.get(1)).contains("V18__new_iot.sql").contains("iot_metric");
	}

	static List<String> scanMigrationDirs(Path root, Map<String, Integer> perDirCounts) throws IOException {
		List<String> violations = new ArrayList<>();
		for (String relDir : MIGRATION_DIRS) {
			Path dir = root.resolve(relDir);
			if (!Files.isDirectory(dir)) {
				perDirCounts.put(relDir, 0);
				continue;
			}
			List<Path> sqlFiles;
			try (Stream<Path> s = Files.list(dir)) {
				sqlFiles = s.filter(Files::isRegularFile)
					.filter(p -> {
						String name = p.getFileName().toString();
						return name.startsWith("V") && name.endsWith(".sql");
					})
					.sorted().toList();
			}
			perDirCounts.put(relDir, sqlFiles.size());
			for (Path file : sqlFiles) {
				String rel = root.relativize(file).toString().replace('\\', '/');
				violations.addAll(scanSql(rel, Files.readString(file, StandardCharsets.UTF_8)));
			}
		}
		return violations;
	}

	static List<String> scanSql(String sourceName, String sql) {
		Set<String> tables = new TreeSet<>();
		Matcher m = CREATE_TABLE.matcher(sql);
		while (m.find()) {
			tables.add(m.group(1).toLowerCase(Locale.ROOT));
		}
		List<String> violations = new ArrayList<>();
		for (String table : tables) {
			boolean ddl = DdlService.isProtectedTable(table);
			boolean online = OnlineService.isRuntimeProtectedTable(table);
			if (ddl != online) {
				violations.add(sourceName + " -> " + table + " 在 DdlService(" + ddl + ") 与 OnlineService(" + online + ") 保护口径不一致");
			}
			if (!ALLOWED_DEMO_TABLES.contains(table) && (!ddl || !online)) {
				violations.add(sourceName + " -> " + table + " 未纳入 DdlService / OnlineService 保护名单");
			}
		}
		return violations;
	}

	private static Path repoRoot() {
		Path cur = Path.of("").toAbsolutePath().normalize();
		if (Files.exists(cur.resolve("pom.xml")) && Files.isDirectory(cur.resolve("mugsun-boot-core"))) {
			return cur;
		}
		Path parent = cur.getParent();
		assertThat(parent).isNotNull();
		assertThat(parent.resolve("pom.xml")).as("从 mugsun-boot-core 往上一级应是仓库根").exists();
		return parent;
	}
}
