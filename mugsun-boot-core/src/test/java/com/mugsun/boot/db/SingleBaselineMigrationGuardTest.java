package com.mugsun.boot.db;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 单基线迁移守卫：锁死主库六方言目录均仅含唯一的 {@code V1__baseline.sql}，
 * 埋点库两方言目录均仅含唯一的 {@code T1__baseline.sql}，杜绝零散增量脚本与子目录撞号。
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

	@Test
	@DisplayName("主库 6 方言各仅含 V1__baseline.sql，埋点库 2 方言各仅含 T1__baseline.sql")
	void allMainAndTrackMigrationDirsHaveExactSingleBaseline() throws IOException {
		List<String> violations = verifyAll(findRepoRoot());
		assertThat(violations)
			.as("所有迁移目录必须严格保持单一基线文件（主库 V1__baseline.sql / 埋点库 T1__baseline.sql）")
			.isEmpty();
	}

	@Test
	@DisplayName("反证夹具：多出增量脚本、旧版基线名或子目录残留 .sql 均被守卫拦截")
	void guardRejectsExtraIncrementalWrongNameOrNestedSql(@TempDir Path tmp) throws IOException {
		for (String rel : MAIN_DIRS) {
			Path dir = tmp.resolve(rel);
			Files.createDirectories(dir);
			Files.writeString(dir.resolve(MigrationBaseline.MAIN), "SELECT 1;\n", StandardCharsets.UTF_8);
		}
		for (String rel : TRACK_DIRS) {
			Path dir = tmp.resolve(rel);
			Files.createDirectories(dir);
			Files.writeString(dir.resolve(MigrationBaseline.TRACK), "SELECT 1;\n", StandardCharsets.UTF_8);
		}

		// 1) 主库 PG 目录混入增量脚本
		Files.writeString(tmp.resolve(MAIN_DIRS.get(0)).resolve("V2__extra.sql"), "SELECT 1;\n", StandardCharsets.UTF_8);
		// 2) 主库 MySQL 目录用旧文件名替代单基线
		Files.delete(tmp.resolve(MAIN_DIRS.get(1)).resolve(MigrationBaseline.MAIN));
		Files.writeString(tmp.resolve(MAIN_DIRS.get(1)).resolve("V1__baseline_0_2.sql"), "SELECT 1;\n", StandardCharsets.UTF_8);
		// 3) 埋点库目录混入增量脚本
		Files.writeString(tmp.resolve(TRACK_DIRS.get(0)).resolve("T2__extra.sql"), "SELECT 1;\n", StandardCharsets.UTF_8);

		List<String> violations = verifyAll(tmp);
		assertThat(violations).hasSize(3);
		assertThat(violations.get(0)).contains("db/migration").contains("V2__extra.sql");
		assertThat(violations.get(1)).contains("db/migration-mysql").contains("V1__baseline_0_2.sql");
		assertThat(violations.get(2)).contains("db/track/migration").contains("T2__extra.sql");
	}

	static List<String> verifyAll(Path root) throws IOException {
		List<String> violations = new ArrayList<>();
		for (String rel : MAIN_DIRS) {
			checkDir(root.resolve(rel), rel, MigrationBaseline.MAIN, violations);
		}
		for (String rel : TRACK_DIRS) {
			checkDir(root.resolve(rel), rel, MigrationBaseline.TRACK, violations);
		}
		return violations;
	}

	private static void checkDir(Path dir, String relDir, String expectedFile, List<String> violations) throws IOException {
		if (!Files.isDirectory(dir)) {
			violations.add(relDir + " 目录不存在");
			return;
		}
		List<String> sqlFiles;
		try (Stream<Path> walk = Files.walk(dir)) {
			sqlFiles = walk.filter(Files::isRegularFile)
				.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".sql"))
				.map(p -> dir.relativize(p).toString().replace('\\', '/'))
				.sorted()
				.toList();
		}
		if (sqlFiles.size() != 1 || !expectedFile.equals(sqlFiles.get(0))) {
			violations.add(relDir + " 期望仅含 [" + expectedFile + "]，实际为 " + sqlFiles);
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
