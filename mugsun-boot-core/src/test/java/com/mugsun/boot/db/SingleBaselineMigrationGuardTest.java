package com.mugsun.boot.db;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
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
	private static final Pattern MODULES_BLOCK = Pattern.compile("(?s)<modules>(.*?)</modules>");
	private static final Pattern MODULE_ENTRY = Pattern.compile("<module>\\s*([^<\\s]+)\\s*</module>");

	/** 独立锚点来自 v1.1.0 的 18 个主库迁移与 4 个埋点库迁移（按路径排序）；按当前模块配置自适应校验 */
	private static final String MAIN_V110_ANCHOR =
		"cd369d431143460ac43a67f6af835f58ee5660a873bffa0e49501e979debfe4a";
	private static final String TRACK_V110_ANCHOR =
		"66177f9c4ac24f6d7d151681f69e212d3c1beeb9cc12d1d669b0b9aa8c2f1bf5";

	@Test
	@DisplayName("v1.1.0 及以前的已发布迁移必须逐一登记，且摘要匹配（支持裁剪 track 模块后自适应校验）")
	void releasedMigrationsAreCompleteAndUnchanged() throws Exception {
		Path root = findRepoRoot();
		Map<String, String> hashes = new HashMap<>();
		for (String line : Files.readAllLines(root.resolve("db/RELEASED-0.2.sha256"))) {
			if (line.isBlank() || line.stripLeading().startsWith("#")) {
				continue;
			}
			String[] entry = line.trim().split("\\s+", 2);
			assertThat(entry).hasSize(2);
			assertThat(hashes.put(entry[1], entry[0])).as("重复登记 %s", entry[1]).isNull();
		}
		List<String> mainReleased = new ArrayList<>();
		for (String dir : MAIN_DIRS) {
			mainReleased.add(dir + "/" + MigrationBaseline.MAIN);
			mainReleased.add(dir + "/V18__dba_perf_indexes.sql");
			mainReleased.add(dir + "/V19__tenant_audit_chain.sql");
		}
		assertThat(hashes.keySet()).containsAll(mainReleased);
		assertAnchor(root, hashes, mainReleased, MAIN_V110_ANCHOR, "v1.1.0 主库发布历史摘要");

		if (hasTrackModule(root)) {
			List<String> trackReleased = new ArrayList<>();
			for (String dir : TRACK_DIRS) {
				trackReleased.add(dir + "/" + MigrationBaseline.TRACK);
				trackReleased.add(dir + "/T5__track_perf_indexes.sql");
			}
			assertThat(hashes.keySet()).containsAll(trackReleased);
			assertAnchor(root, hashes, trackReleased, TRACK_V110_ANCHOR, "v1.1.0 埋点库发布历史摘要");
		}
	}

	private static void assertAnchor(Path root, Map<String, String> hashes, List<String> files,
									 String expectedAnchor, String label) throws Exception {
		MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
		StringBuilder snapshot = new StringBuilder();
		for (String path : files.stream().sorted().toList()) {
			String digest = HexFormat.of().formatHex(sha256.digest(Files.readAllBytes(root.resolve(path))));
			assertThat(hashes.get(path)).as(path).isEqualTo(digest);
			snapshot.append(path).append(' ').append(digest).append('\n');
		}
		assertThat(HexFormat.of().formatHex(sha256.digest(snapshot.toString().getBytes(StandardCharsets.UTF_8))))
			.as(label)
			.isEqualTo(expectedAnchor);
	}

	@Test
	@DisplayName("T6 两方言同步扩展汇总键，保留预留和清理进度列")
	void replayMigrationCoversSummaryAndBlock() throws IOException {
		Path root = findRepoRoot();
		if (!hasTrackModule(root)) {
			return;
		}
		for (String dir : TRACK_DIRS) {
			String sql = Files.readString(root.resolve(dir).resolve("T6__track_replay_block.sql"))
				.replaceAll("\\s+", " ");
			String alter = dir.endsWith("-mysql") ? "MODIFY COLUMN storage_key " : "ALTER COLUMN storage_key TYPE ";
			assertThat(sql).as(dir).contains("ALTER TABLE track_replay " + alter + "VARCHAR(512)",
				"storage_key VARCHAR(512) NOT NULL", "cleaning SMALLINT NOT NULL DEFAULT 0",
				"content_sha256 CHAR(64) NOT NULL", "block_state SMALLINT NOT NULL DEFAULT 0",
				"reserved_at TIMESTAMP NOT NULL", "PRIMARY KEY (app_key, session_id, segment_id, block_seq)");
		}
	}

	@Test
	@DisplayName("裁剪掉 mugsun-boot-track 模块后，守卫原生识别 pom.xml <modules> 仅校验主库六方言")
	void guardAdaptsNativelyWhenTrackModuleIsTrimmed(@TempDir Path tmp) throws IOException {
		Files.writeString(tmp.resolve("pom.xml"),
			"<project><modules><module>mugsun-boot-core</module><module>mugsun-boot-server</module></modules></project>",
			StandardCharsets.UTF_8);
		for (String rel : MAIN_DIRS) {
			Path dir = tmp.resolve(rel);
			Files.createDirectories(dir);
			Files.writeString(dir.resolve(MigrationBaseline.MAIN), "SELECT 1;\n", StandardCharsets.UTF_8);
		}
		assertThat(hasTrackModule(tmp)).isFalse();
		assertThat(verifyAll(tmp)).isEmpty();
	}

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
		if (hasTrackModule(root)) {
			checkDialectGroup(root, TRACK_DIRS, MigrationBaseline.TRACK, TRACK_NAME, violations);
		}
		return violations;
	}

	/** 优先以根 pom.xml <modules> 声明为准（同时校验目录存在），未带 pom.xml 的临时夹具退回目录判定 */
	static boolean hasTrackModule(Path root) throws IOException {
		Path pom = root.resolve("pom.xml");
		if (Files.isRegularFile(pom)) {
			String xml = Files.readString(pom, StandardCharsets.UTF_8).replaceAll("(?s)<!--.*?-->", "");
			Matcher block = MODULES_BLOCK.matcher(xml);
			if (block.find()) {
				Matcher entry = MODULE_ENTRY.matcher(block.group(1));
				boolean declared = false;
				while (entry.find()) {
					if ("mugsun-boot-track".equals(entry.group(1))) {
						declared = true;
						break;
					}
				}
				return declared && Files.isDirectory(root.resolve("mugsun-boot-track"));
			}
		}
		return Files.isDirectory(root.resolve("mugsun-boot-track"));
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
			if (Files.isRegularFile(dir.resolve("pom.xml"))
				&& Files.isDirectory(dir.resolve("mugsun-boot-core"))) {
				return dir;
			}
			dir = dir.getParent();
		}
		throw new IllegalStateException("找不到 mugsun-boot 仓库根目录");
	}
}
