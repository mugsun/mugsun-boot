package com.mugsun.boot.arch;

import com.mugsun.boot.security.LoginPublicPaths;
import com.mugsun.boot.tenant.TenantPackageModules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 不变量 #2 完备性守卫（Auth / ModuleGate / TenantPackage）：
 * <ol>
 *   <li>可选模块（ai / gis / track）的全部 Spring MVC 控制器路径必须落在 {@code ModuleGateConfig} 对应前缀内；</li>
 *   <li>全部自鉴权公共 AI 入口（{@code /api/mcp}、{@code /v1}）必须纳入 {@link TenantPackageModules#gatedRouteNames(String)}；</li>
 *   <li>任意非 {@link LoginPublicPaths} 公开路径的控制器类不得标注 {@code @SaIgnore} 绕过登录门禁；</li>
 *   <li>全部 {@code /system/**} 控制器路径必须在 {@link TenantPackageModules} 显式归类（或属于极小个人/超管自校验豁免集）。</li>
 * </ol>
 */
class AuthAndModuleGateCompletenessGuardTest {

	private static final Map<String, List<String>> MODULE_ALLOWED_PREFIXES = Map.of(
		"mugsun-boot-ai", List.of("/system/ai", "/v1", "/api/mcp"),
		"mugsun-boot-gis", List.of("/system/gis"),
		"mugsun-boot-track", List.of("/system/track", "/track")
	);

	private static final Pattern CONTROLLER_ANN = Pattern.compile("@(?:RestController|Controller)\\b");
	private static final Pattern CLASS_MAPPING_ANN = Pattern.compile(
		"@RequestMapping\\s*\\(([^)]*)\\)", Pattern.DOTALL);
	private static final Pattern PATH_LITERAL = Pattern.compile("\"(/[^\"\\s]*)\"");
	private static final Pattern SA_IGNORE = Pattern.compile("@SaIgnore\\b");
	private static final Pattern COMMENT_OR_STRING = Pattern.compile(
		"\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|/\\*.*?\\*/|//[^\\r\\n]*", Pattern.DOTALL);

	@Test
	@DisplayName("全仓所有 Spring MVC 控制器满足认证、模块闸门与 SaaS 套餐白名单闭环")
	void allControllersSatisfyAuthModuleAndPackageGateInvariants() throws IOException {
		List<String> violations = scan(repoRoot());
		assertThat(violations)
			.as("发现破坏认证、模块闸门或 SaaS 套餐完整性的控制器端点")
			.isEmpty();

		// 明确锁定自鉴权 AI 入口必须受套餐管控
		assertThat(TenantPackageModules.gatedRouteNames("/api/mcp")).isNotNull().isNotEmpty();
		assertThat(TenantPackageModules.gatedRouteNames("/v1")).isNotNull().isNotEmpty();
		assertThat(TenantPackageModules.gatedRouteNames("/v1/chat/completions")).isNotNull().isNotEmpty();
		assertThat(TenantPackageModules.gatedRouteNames("/v1/models")).isNotNull().isNotEmpty();
	}

	@Test
	@DisplayName("反证夹具：可选模块漏挂闸门前缀、非白名单控制器类级 @SaIgnore 均会被立即拦下")
	void guardRejectsUngatedOptionalModuleAndRogueSaIgnore(@TempDir Path tmp) throws IOException {
		Path rogueAi = tmp.resolve("mugsun-boot-ai/src/main/java/com/mugsun/boot/ai/RogueController.java");
		Files.createDirectories(rogueAi.getParent());
		Files.writeString(rogueAi, """
			package com.mugsun.boot.ai;
			@RestController
			@RequestMapping("/rogue-ai")
			public class RogueController {}
			""", StandardCharsets.UTF_8);

		Path rogueIgnore = tmp.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot/demo/BypassController.java");
		Files.createDirectories(rogueIgnore.getParent());
		Files.writeString(rogueIgnore, """
			package com.mugsun.boot.demo;
			@RestController
			@SaIgnore
			@RequestMapping("/system/user")
			public class BypassController {}
			""", StandardCharsets.UTF_8);

		List<String> violations = scan(tmp);
		assertThat(violations).anyMatch(v -> v.contains("RogueController.java") && v.contains("/rogue-ai"));
		assertThat(violations).anyMatch(v -> v.contains("BypassController.java") && v.contains("@SaIgnore"));
	}

	static List<String> scan(Path root) throws IOException {
		List<String> violations = new ArrayList<>();
		for (String module : List.of("mugsun-boot-core", "mugsun-boot-ai", "mugsun-boot-gis", "mugsun-boot-track")) {
			Path src = root.resolve(module).resolve("src/main/java");
			if (!Files.isDirectory(src)) {
				continue;
			}
			List<Path> files;
			try (Stream<Path> s = Files.walk(src)) {
				files = s.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java")).sorted().toList();
			}
			for (Path file : files) {
				String code = stripComments(Files.readString(file, StandardCharsets.UTF_8));
				if (!CONTROLLER_ANN.matcher(code).find()) {
					continue;
				}
				String rel = root.relativize(file).toString().replace('\\', '/');
				List<String> classPaths = extractClassRequestMappings(code);
				List<String> allowedPrefixes = MODULE_ALLOWED_PREFIXES.get(module);

				if (allowedPrefixes != null) {
					if (classPaths.isEmpty()) {
						violations.add(rel + " : 可选模块控制器缺少类级 @RequestMapping，无法验证 ModuleGate 覆盖");
					}
					for (String path : classPaths) {
						if (!matchesAnyPrefix(path, allowedPrefixes)) {
							violations.add(rel + " -> " + path + " 不在模块 " + module + " 的 ModuleGateConfig 闸门前缀 " + allowedPrefixes + " 内");
						}
					}
				}

				// 类级 @SaIgnore 仅允许挂在全部路径都在 LoginPublicPaths 的控制器上
				int classDeclIdx = code.indexOf("class ");
				String classHeader = classDeclIdx > 0 ? code.substring(0, classDeclIdx) : code;
				if (SA_IGNORE.matcher(classHeader).find()) {
					for (String path : classPaths) {
						if (!LoginPublicPaths.isPublic(path, false)) {
							violations.add(rel + " -> " + path + " 标注了类级 @SaIgnore 但不在 LoginPublicPaths 白名单内");
						}
					}
				}

				// /system/** 路径必须在 TenantPackageModules 或极小豁免集内
				for (String path : classPaths) {
					if ((path.equals("/system") || path.startsWith("/system/")) && !isSystemClassified(path)) {
						violations.add(rel + " -> " + path + " 未纳入 TenantPackageModules 门控");
					}
				}
			}
		}
		return violations;
	}

	private static List<String> extractClassRequestMappings(String code) {
		int classIdx = code.indexOf("class ");
		String header = classIdx > 0 ? code.substring(0, classIdx) : code;
		List<String> paths = new ArrayList<>();
		Matcher m = CLASS_MAPPING_ANN.matcher(header);
		while (m.find()) {
			Matcher p = PATH_LITERAL.matcher(m.group(1));
			while (p.find()) {
				paths.add(p.group(1));
			}
		}
		return paths;
	}

	private static boolean matchesAnyPrefix(String path, List<String> prefixes) {
		for (String prefix : prefixes) {
			if (path.equals(prefix) || path.startsWith(prefix + "/")) {
				return true;
			}
		}
		return false;
	}

	private static boolean isSystemClassified(String path) {
		if (TenantPackageModules.isPlatformOnly(path)
			|| TenantPackageModules.isPlatformWrite(path)
			|| TenantPackageModules.isPlatformTenantWrite(path)
			|| TenantPackageModules.gatedRouteNames(path) != null) {
			return true;
		}
		Set<String> allowed = TenantSurfaceGuardTest.REVIEWED_UNREGULATED_SYSTEM_PREFIXES;
		for (String prefix : allowed) {
			if (path.equals(prefix) || path.startsWith(prefix + "/")) {
				return true;
			}
		}
		return false;
	}

	private static String stripComments(String src) {
		return COMMENT_OR_STRING.matcher(src).replaceAll(m -> {
			String g = m.group();
			return (g.startsWith("\"") || g.startsWith("'")) ? Matcher.quoteReplacement(g) : " ";
		});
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
