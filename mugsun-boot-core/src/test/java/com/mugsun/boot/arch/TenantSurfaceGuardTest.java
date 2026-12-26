package com.mugsun.boot.arch;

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
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构守卫：全仓库所有控制器（不限类名后缀，涵盖类级/方法级、数组多路径与任意属性顺序映射）中的 {@code /system/**} 路径，
 * 必须在 {@link TenantPackageModules} 显式归类，或在经过安全评审后登记到白名单。
 */
class TenantSurfaceGuardTest {

	/** 经安全评审确认的 /system 豁免前缀（个人域/富文本上传/顶栏检索或控制器内自行校验平台超管） */
	static final Set<String> REVIEWED_UNREGULATED_SYSTEM_PREFIXES = Set.of(
		"/system/workbench",       // 个人工作台（已在 SHARED_PREFIXES 豁免）
		"/system/richtext/image",  // 富文本图片上传（按公告/帮助/更新日志权限码控制）
		"/system/search",          // 顶栏全局搜索（按当前会话租户与权限过滤）
		"/system/table-column",    // 当前用户个人表格列偏好
		"/system/api-scope",       // 接口权限规则（控制器内校验平台超管）
		"/system/data-scope",      // 数据权限规则（控制器内校验平台超管）
		"/system/rule"             // 规则编排（控制器内校验平台超管）
	);

	private static final Pattern CONTROLLER_ANN = Pattern.compile("@(?:RestController|Controller)\\b");
	private static final Pattern MAPPING_ANN = Pattern.compile(
		"@(?:Request|Get|Post|Put|Delete|Patch)Mapping\\s*\\(([^)]*)\\)", Pattern.DOTALL);
	private static final Pattern SYSTEM_PATH_LITERAL = Pattern.compile("\"(/system[^\"]*)\"");
	private static final Pattern COMMENT_OR_STRING = Pattern.compile(
		"\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|/\\*.*?\\*/|//[^\\r\\n]*", Pattern.DOTALL);

	@Test
	@DisplayName("全仓库 /system/** 控制器前缀均已显式归类权限与租户策略")
	void everySystemControllerPrefixIsClassified() throws IOException {
		List<String> violations = scan(repoRoot());
		assertThat(violations)
			.as("发现未归类的 /system 控制器。请将其归类到 TenantPackageModules 的 PLATFORM_ONLY_PREFIXES / "
				+ "PLATFORM_WRITE_PREFIXES / PLATFORM_TENANT_WRITE_PREFIXES / GATED，或经安全评审后加入 "
				+ "TenantSurfaceGuardTest.REVIEWED_UNREGULATED_SYSTEM_PREFIXES")
			.isEmpty();
	}

	@Test
	@DisplayName("反证夹具：非 Controller 后缀、数组多路径、前置属性映射及含通配字符串注释均会被准确拦下")
	void guardRejectsUnclassifiedSystemEndpointsInAllForms(@TempDir Path tmp) throws IOException {
		Path fake1 = tmp.resolve("mugsun-boot-demo/src/main/java/com/mugsun/boot/demo/SecretEndpoint.java");
		Path fake2 = tmp.resolve("mugsun-boot-demo/src/main/java/com/mugsun/boot/demo/MultiPathApi.java");
		Files.createDirectories(fake1.getParent());
		Files.writeString(fake1, """
			package com.mugsun.boot.demo;
			/** This class handles /foo/** wildcards safely. */
			@RestController
			@RequestMapping(method = RequestMethod.POST, value = "/system/unclassified-demo")
			public class SecretEndpoint {
				private static final String GLOB = "/foo/**";
				/** another doc */
				@GetMapping("/system/unclassified-after-glob")
				public String afterGlob() { return GLOB; }
			}
			""", StandardCharsets.UTF_8);
		Files.writeString(fake2, """
			package com.mugsun.boot.demo;
			@RestController
			@RequestMapping({"/system/unclassified-first", "/system/user"})
			public class MultiPathApi {}
			""", StandardCharsets.UTF_8);

		List<String> violations = scan(tmp);
		assertThat(violations).hasSize(3);
		assertThat(violations.get(0)).contains("MultiPathApi.java").contains("/system/unclassified-first");
		assertThat(violations.get(1)).contains("SecretEndpoint.java").contains("/system/unclassified-demo");
		assertThat(violations.get(2)).contains("SecretEndpoint.java").contains("/system/unclassified-after-glob");
	}

	static List<String> scan(Path root) throws IOException {
		List<String> violations = new ArrayList<>();
		List<Path> modules;
		try (Stream<Path> s = Files.list(root)) {
			modules = s.filter(Files::isDirectory)
				.filter(p -> p.getFileName().toString().startsWith("mugsun-boot-"))
				.sorted().toList();
		}
		for (Path module : modules) {
			Path main = module.resolve("src/main/java");
			if (!Files.isDirectory(main)) {
				continue;
			}
			List<Path> files;
			try (Stream<Path> s = Files.walk(main)) {
				files = s.filter(p -> p.toString().endsWith(".java")).sorted().toList();
			}
			for (Path file : files) {
				String code = stripComments(Files.readString(file, StandardCharsets.UTF_8));
				if (!CONTROLLER_ANN.matcher(code).find()) {
					continue;
				}
				Matcher ann = MAPPING_ANN.matcher(code);
				while (ann.find()) {
					Matcher pathMatcher = SYSTEM_PATH_LITERAL.matcher(ann.group(1));
					while (pathMatcher.find()) {
						String path = pathMatcher.group(1);
						if (!isClassified(path)) {
							String rel = root.relativize(file).toString().replace('\\', '/');
							violations.add(rel + " -> " + path + " 未在 TenantPackageModules 归类");
						}
					}
				}
			}
		}
		return violations;
	}

	private static String stripComments(String src) {
		return COMMENT_OR_STRING.matcher(src).replaceAll(m -> {
			String g = m.group();
			return (g.startsWith("\"") || g.startsWith("'")) ? Matcher.quoteReplacement(g) : " ";
		});
	}

	private static boolean isClassified(String path) {
		return TenantPackageModules.isPlatformOnly(path)
			|| TenantPackageModules.isPlatformWrite(path)
			|| TenantPackageModules.isPlatformTenantWrite(path)
			|| TenantPackageModules.gatedRouteNames(path) != null
			|| matchesReviewedPrefix(path);
	}

	private static boolean matchesReviewedPrefix(String path) {
		for (String prefix : REVIEWED_UNREGULATED_SYSTEM_PREFIXES) {
			if (path.equals(prefix) || path.startsWith(prefix + "/")) {
				return true;
			}
		}
		return false;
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
