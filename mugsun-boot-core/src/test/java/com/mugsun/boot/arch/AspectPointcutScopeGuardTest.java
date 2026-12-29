package com.mugsun.boot.arch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 冷启架构守卫：禁止任何 {@code @Aspect} 声明无包边界的裸 {@code @annotation(...)} / {@code @within(...)} 切点。
 * <p>JFR 实测显示，裸写注解切点会触发 AspectJ 对全部 ~1,000 个 Spring/三方 Bean 逐方法泛型反射解析，
 * 独占冷启 30%+ CPU；所有切点必须通过 {@code within(com.mugsun..*)} 或 {@code execution(* com.mugsun..*)} 限定包边界。
 */
class AspectPointcutScopeGuardTest {

	private static final List<String> MODULES = List.of(
		"mugsun-boot-core", "mugsun-boot-gis", "mugsun-boot-track", "mugsun-boot-ai");

	private static final Pattern ADVICE = Pattern.compile(
		"@(?:Around|Before|After|AfterReturning|AfterThrowing|Pointcut)\\s*\\((.*?)\\)", Pattern.DOTALL);

	@Test
	@DisplayName("全仓所有 @Aspect 切点均限定 com.mugsun 包边界，防止冷启扫描三方 Bean 拖垮启动耗时")
	void allAspectPointcutsAreScopedToMugsunPackage() throws IOException {
		Path root = repoRoot();
		int aspectCount = 0;
		List<String> violations = new ArrayList<>();

		for (String module : MODULES) {
			Path src = root.resolve(module).resolve("src/main/java");
			if (!Files.isDirectory(src)) {
				continue;
			}
			List<Path> files;
			try (Stream<Path> s = Files.walk(src)) {
				files = s.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java")).sorted().toList();
			}
			for (Path file : files) {
				String code = Files.readString(file, StandardCharsets.UTF_8);
				if (!code.contains("@Aspect")) {
					continue;
				}
				aspectCount++;
				String rel = root.relativize(file).toString().replace('\\', '/');
				Matcher m = ADVICE.matcher(code);
				while (m.find()) {
					String expr = m.group(1);
					if (!expr.contains("com.mugsun")) {
						violations.add(rel + " -> 切点未限定 com.mugsun 包边界：" + expr.trim());
					} else if ((expr.contains("@annotation") || expr.contains("@within"))
						&& !expr.contains("within(com.mugsun") && !expr.contains("execution(* com.mugsun")) {
						violations.add(rel + " -> 注解切点必须前置 within(com.mugsun..*) 或 execution(* com.mugsun..)：" + expr.trim());
					}
				}
			}
		}

		assertThat(aspectCount).as("应扫描到全仓全部 @Aspect 切面类").isGreaterThanOrEqualTo(6);
		assertThat(violations).isEmpty();
	}

	private static Path repoRoot() {
		Path cur = Path.of("").toAbsolutePath().normalize();
		if (Files.exists(cur.resolve("pom.xml")) && Files.isDirectory(cur.resolve("mugsun-boot-core"))) {
			return cur;
		}
		Path parent = cur.getParent();
		assertThat(parent).isNotNull();
		assertThat(parent.resolve("pom.xml")).exists();
		return parent;
	}
}
