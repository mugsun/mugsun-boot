package com.mugsun.boot.arch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 仓库整洁度守卫：确保仓库根目录下不存在未在根 {@code pom.xml} 的 {@code <modules>} 中声明的
 * 残留 {@code mugsun-boot-*} 目录（防止模块合并/重命名后遗留空目录或旧 {@code target/} 干扰构建与同步）。
 */
class RepoCleanlinessGuardTest {

	private static final Pattern MODULES_BLOCK = Pattern.compile("(?s)<modules>(.*?)</modules>");
	private static final Pattern MODULE_ENTRY = Pattern.compile("<module>\\s*([^<\\s]+)\\s*</module>");

	@Test
	@DisplayName("仓库根目录下仅存在根 pom.xml 声明的 mugsun-boot-* 模块目录")
	void noUndeclaredModuleDirectoriesInRepoRoot() throws IOException {
		Path root = Path.of("..").toAbsolutePath().normalize();
		assertThat(root.resolve("pom.xml")).as("从 mugsun-boot-core 往上一级应是仓库根").exists();

		Set<String> declared = declaredModules(root.resolve("pom.xml"));
		assertThat(declared).as("根 pom.xml 应声明反应堆模块")
			.contains("mugsun-boot-core", "mugsun-boot-gis", "mugsun-boot-track", "mugsun-boot-ai", "mugsun-boot-server");

		List<String> stray = findStrayModuleDirs(root, declared);
		assertThat(stray)
			.as("仓库根目录存在未在根 pom.xml <modules> 中声明的残留 mugsun-boot-* 目录，请清理后再提交")
			.isEmpty();
	}

	@Test
	@DisplayName("守卫自检：临时目录中出现未声明的 mugsun-boot-* 目录会被检出")
	void guardDetectsStrayModuleDirectory(@TempDir Path tempRoot) throws IOException {
		Files.writeString(tempRoot.resolve("pom.xml"),
			"<project><modules><module>mugsun-boot-core</module><module>mugsun-boot-server</module></modules></project>",
			StandardCharsets.UTF_8);
		Files.createDirectories(tempRoot.resolve("mugsun-boot-core"));
		Files.createDirectories(tempRoot.resolve("mugsun-boot-server"));
		Files.createDirectories(tempRoot.resolve("mugsun-boot-legacy/target"));
		Files.createDirectories(tempRoot.resolve("scripts"));

		Set<String> declared = declaredModules(tempRoot.resolve("pom.xml"));
		assertThat(findStrayModuleDirs(tempRoot, declared)).containsExactly("mugsun-boot-legacy");
	}

	static Set<String> declaredModules(Path rootPom) throws IOException {
		String xml = Files.readString(rootPom, StandardCharsets.UTF_8).replaceAll("(?s)<!--.*?-->", "");
		Matcher block = MODULES_BLOCK.matcher(xml);
		Set<String> modules = new LinkedHashSet<>();
		if (block.find()) {
			Matcher entry = MODULE_ENTRY.matcher(block.group(1));
			while (entry.find()) {
				modules.add(entry.group(1));
			}
		}
		return modules;
	}

	static List<String> findStrayModuleDirs(Path root, Set<String> declaredModules) throws IOException {
		try (Stream<Path> children = Files.list(root)) {
			return children
				.filter(Files::isDirectory)
				.map(p -> p.getFileName().toString())
				.filter(name -> name.startsWith("mugsun-boot-"))
				.filter(name -> !declaredModules.contains(name))
				.sorted()
				.toList();
		}
	}
}
