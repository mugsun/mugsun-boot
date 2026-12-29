package com.mugsun.boot.db;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 多方言迁移同号与基线守卫：
 * <ol>
 *   <li>主库 6 方言目录均必须包含根级 {@code V1__baseline.sql}，埋点库 2 方言目录均必须包含根级 {@code T1__baseline.sql}；</li>
 *   <li>允许在已发布基线后按规范追加递增版本（主库 {@code V<n>__<desc>.sql}，埋点库 {@code T<n>__<desc>.sql}），
 *       禁止子目录散落 {@code .sql}、禁止同目录版本号撞号、禁止改名或删除基线；</li>
 *   <li>主库 6 套方言目录的迁移文件名集合必须 100% 严格一致，埋点库 2 套方言目录的迁移文件名集合必须 100% 严格一致。</li>
 * </ol>
 */
class SingleBaselineMigrationGuardTest {

	private static final List<String> MAIN_DIRS = List.of(
		"mugsun-boot-core/src/main/resources/db/migration",
		"mugsun-boot-core/src/main/resources/db/migration-mysql",
		"mugsun-boot-core/src/main/resources/db/migration-dm",
		"mugsun-boot-core/src/main/resources/db/migration-og",
		"mugsun-boot-core/src/main/resources/db/migration-oracle",
		"mugsun-boot-core/src/main/resources/db/migration-sqlserver"
	);

	private static final List<String> TRACK_DIRS = List.of(
		"mugsun-boot-track/src/main/resources/db/track/migration",
		"mugsun-boot-track/src/main/resources/db/track/migration-mysql"
	);

	private static final Pattern MAIN_NAME = Pattern.compile("^V(\\d+)__[a-z0-9_]+\\.sql$");
	private static final Pattern TRACK_NAME = Pattern.compile("^T(\\d+)__[a-z0-9_]+\\.sql$");

	@Test
	@DisplayName("主库 6 方言与埋点库 2 方言保留原基线命名且增量版本文件集合严格同号一致")
	void allMainAndTrackMigrationDirsKeepBaselineAndStayParityAligned() throws IOException {
		List<String> violations = verifyAll(findRepoRoot());
		assertThat(violations)
			.as("所有迁移目录必须保留原基线命名（V1__baseline.sql / T1__baseline.sql）且各方言增量版本集合严格一致")
			.isEmpty();
	}

	@Test
	@DisplayName("反证夹具：基线改名、某方言漏同步增量脚本、同目录撞号或子目录残留 .sql 均被拦截；各方言同号增量放行")
	void guardRejectsMismatchWrongBaselineDuplicateVersionOrNestedSql(@TempDir Path tmp) throws IOException {
		for (String rel : MAIN_DIRS) {
			Path dir = tmp.resolve(rel);
			Files.createDirectories(dir);
			Files.writeString(dir.resolve(MigrationBaseline.MAIN), "SELECT 1;\n", StandardCharsets.UTF_8);
			Files.writeString(dir.resolve("V18__dba_perf_indexes.sql"), "SELECT 1;\n", StandardCharsets.UTF_8);
		}
		for (String rel : TRACK_DIRS) {
			Path dir = tmp.resolve(rel);
			Files.createDirectories(dir);
			Files.writeString(dir.resolve(MigrationBaseline.TRACK), "SELECT 1;\n", StandardCharsets.UTF_8);
			Files.writeString(dir.resolve("T5__track_perf_indexes.sql"), "SELECT 1;\n", StandardCharsets.UTF_8);
		}
		// 全部 6 方言主库 + 2 方言埋点库同号对齐 -> 0 违规
		assertThat(verifyAll(tmp)).isEmpty();

		// 1) 主库 PG 目录多出一个未同步到其他方言的增量脚本
		Files.writeString(tmp.resolve(MAIN_DIRS.get(0)).resolve("V19__only_pg.sql"), "SELECT 1;\n", StandardCharsets.UTF_8);
		// 2) 主库 MySQL 目录把基线改成旧文件名
		Files.delete(tmp.resolve(MAIN_DIRS.get(1)).resolve(MigrationBaseline.MAIN));
		Files.writeString(tmp.resolve(MAIN_DIRS.get(1)).resolve("V1__baseline_0_2.sql"), "SELECT 1;\n", StandardCharsets.UTF_8);
		// 3) 主库 DM 目录同号撞车（V18 出现两个文件）
		Files.writeString(tmp.resolve(MAIN_DIRS.get(2)).resolve("V18__dup.sql"), "SELECT 1;\n", StandardCharsets.UTF_8);
		// 4) 主库 OG 子目录残留 .sql
		Path nested = tmp.resolve(MAIN_DIRS.get(3)).resolve("sub/V20__nested.sql");
		Files.createDirectories(nested.getParent());
		Files.writeString(nested, "SELECT 1;\n", StandardCharsets.UTF_8);
		// 5) 埋点库 PG 多出一个未同步到 MySQL 的增量脚本
		Files.writeString(tmp.resolve(TRACK_DIRS.get(0)).resolve("T6__only_pg.sql"), "SELECT 1;\n", StandardCharsets.UTF_8);

		List<String> violations = verifyAll(tmp);
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("db/migration-mysql").contains("V1__baseline_0_2.sql"));
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("db/migration-dm").contains("重复版本号"));
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("db/migration-og").contains("sub/V20__nested.sql"));
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("方言迁移文件集合不一致").contains("V19__only_pg.sql"));
		assertThat(violations).anySatisfy(v -> assertThat(v).contains("db/track/migration-mysql").contains("方言迁移文件集合不一致"));
	}

	static List<String> verifyAll(Path root) throws IOException {
		List<String> violations = new ArrayList<>();
		checkDialectGroup(root, MAIN_DIRS, MigrationBaseline.MAIN, MAIN_NAME, violations);
		checkDialectGroup(root, TRACK_DIRS, MigrationBaseline.TRACK, TRACK_NAME, violations);
		return violations;
	}

	private static void checkDialectGroup(Path root, List<String> dirs, String baselineFile,
										  Pattern namePattern, List<String> violations) throws IOException {
		Map<String, List<String>> filesByDir = new LinkedHashMap<>();
		for (String rel : dirs) {
			Path dir = root.resolve(rel);
			if (!Files.isDirectory(dir)) {
				violations.add(rel + " 目录不存在");
				continue;
			}
			List<String> sqlFiles;
			try (Stream<Path> walk = Files.walk(dir)) {
				sqlFiles = walk.filter(Files::isRegularFile)
					.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".sql"))
					.map(p -> dir.relativize(p).toString().replace('\\', '/'))
					.sorted()
					.toList();
			}
			filesByDir.put(rel, sqlFiles);
			if (!sqlFiles.contains(baselineFile)) {
				violations.add(rel + " 缺少必需基线文件 " + baselineFile + "，实际为 " + sqlFiles);
			}
			Map<Integer, String> seenVersions = new HashMap<>();
			for (String f : sqlFiles) {
				if (f.contains("/")) {
					violations.add(rel + " 禁止在子目录放置迁移脚本：" + f);
					continue;
				}
				Matcher m = namePattern.matcher(f);
				if (!m.matches()) {
					violations.add(rel + " 迁移文件名不合规范：" + f);
					continue;
				}
				int ver = Integer.parseInt(m.group(1));
				if (ver == 1 && !baselineFile.equals(f)) {
					violations.add(rel + " V1/T1 基线文件名必须为 " + baselineFile + "，实际为 " + f);
				}
				String prev = seenVersions.put(ver, f);
				if (prev != null) {
					violations.add(rel + " 存在重复版本号 " + ver + "：" + prev + " 与 " + f);
				}
			}
		}

		if (filesByDir.size() >= 2) {
			String refDir = dirs.get(0);
			List<String> refFiles = filesByDir.get(refDir);
			if (refFiles != null) {
				for (Map.Entry<String, List<String>> entry : filesByDir.entrySet()) {
					if (!refFiles.equals(entry.getValue())) {
						violations.add(entry.getKey() + " 与基准目录 " + refDir + " 方言迁移文件集合不一致：基准="
							+ refFiles + "，实际=" + entry.getValue());
					}
				}
			}
		}
	}

	private static Path findRepoRoot() {
		Path dir = Path.of("").toAbsolutePath().normalize();
		while (dir != null) {
			if (Files.isDirectory(dir.resolve("mugsun-boot-core"))
				&& Files.isDirectory(dir.resolve("mugsun-boot-track"))) {
				return dir;
			}
			dir = dir.getParent();
		}
		throw new IllegalStateException("找不到 mugsun-boot 仓库根目录");
	}
}
