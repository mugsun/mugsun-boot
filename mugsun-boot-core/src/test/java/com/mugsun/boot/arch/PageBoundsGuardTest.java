package com.mugsun.boot.arch;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构守卫：全仓所有模块（core / gis / track / ai）生产代码中调用 {@code .paginate(...)} 时，
 * 必须通过 {@code PageBounds} 钳制页码与每页上限（纯编译期常量正整数/上限常量调用除外），
 * 杜绝恶意或误传 {@code pageSize=999999} / {@code pageNum=-1} 拖垮连接池与引发 OOM。
 */
class PageBoundsGuardTest {

	private static final Pattern CONST_BOUNDED_PAGINATE = Pattern.compile(
		"\\.paginate\\(\\s*1\\s*,\\s*(?:[1-9]\\d{0,2}|[A-Za-z0-9_.]+MAX[A-Z0-9_]*)\\s*,");

	@Test
	void allVariablePaginateCallsMustUsePageBounds() throws IOException {
		Path repoRoot = locateRepoRoot();
		List<String> modules = List.of("mugsun-boot-core", "mugsun-boot-gis", "mugsun-boot-track", "mugsun-boot-ai");
		List<String> violations = new ArrayList<>();

		for (String module : modules) {
			Path srcMain = repoRoot.resolve(module).resolve("src/main/java");
			if (!Files.isDirectory(srcMain)) {
				continue;
			}
			try (Stream<Path> walk = Files.walk(srcMain)) {
				List<Path> files = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
				for (Path file : files) {
					List<String> lines = Files.readAllLines(file);
					for (int i = 0; i < lines.size(); i++) {
						String line = lines.get(i);
						if (!line.contains(".paginate(")) {
							continue;
						}
						String window = String.join("\n",
							lines.subList(Math.max(0, i - 4), Math.min(lines.size(), i + 3)));
						if (window.contains("PageBounds")) {
							continue;
						}
						if (CONST_BOUNDED_PAGINATE.matcher(line).find()) {
							continue;
						}
						violations.add(repoRoot.relativize(file) + ":" + (i + 1) + " -> " + line.trim());
					}
				}
			}
		}

		assertThat(violations)
			.as("所有生产代码 .paginate() 调用必须使用 PageBounds.num()/PageBounds.size() 钳制")
			.isEmpty();
	}

	private static Path locateRepoRoot() {
		Path cur = Path.of("").toAbsolutePath();
		while (cur != null) {
			if (Files.isDirectory(cur.resolve("mugsun-boot-core"))
				&& Files.isRegularFile(cur.resolve("pom.xml"))) {
				return cur;
			}
			cur = cur.getParent();
		}
		throw new IllegalStateException("未定位到 mugsun-boot 仓库根目录");
	}
}
