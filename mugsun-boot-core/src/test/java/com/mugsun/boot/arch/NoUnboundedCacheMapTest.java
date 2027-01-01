package com.mugsun.boot.arch;

import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** 解析所有模块的 Java 源码，不依赖可选模块是否被打包。例外精确到字段，不能豁免整个类。 */
class NoUnboundedCacheMapTest {

	// 注册表、活跃连接与在途请求，仅由各自的生命周期管理。
	private static final Set<String> LIFECYCLE = Set.of(
		"datascope.DataScopeTables.TABLES",
		"datasource.TenantDataSourceRegistry.activeTenants",
		"websocket.WsSessionManager.idSessions", "websocket.WsSessionManager.userSessions"
	);

	// 单机验证码、登录锁及频控状态，按缓存命中率淘汰会改变安全语义。
	private static final Set<String> SECURITY_STATE = Set.of(
		"captcha.store.MemoryCaptchaStore.slots", "auth.lock.MemoryLoginLockStore.locks",
		"auth.lock.MemoryLoginLockStore.metas", "auth.lock.MemoryLoginLockStore.fails",
		"auth.lock.MemoryLoginLockStore.index",
		"social.WechatMiniAppAuthService.localRateWindows"
	);

	private static final Pattern RAW = Pattern.compile("\\bConcurrentHashMap\\b");

	@Test
	void noUnboundedMapFieldsAcrossModules() throws IOException {
		Path cwd = Path.of("").toAbsolutePath();
		Path root = Files.isDirectory(cwd.resolve("mugsun-boot-core")) ? cwd : cwd.getParent();
		List<Path> sources = new ArrayList<>();
		try (var modules = Files.list(root)) {
			for (Path module : modules.toList()) {
				Path main = module.resolve("src/main/java");
				if (!Files.isDirectory(main)) {
					continue;
				}
				try (var files = Files.walk(main)) {
					for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
						if (Files.readString(file).contains("ConcurrentHashMap")) {
							sources.add(file);
						}
					}
				}
			}
		}
		assertThat(sources).isNotEmpty();
		assertThat(rawFields(sources)).as("业务缓存须使用有界 Caffeine，已移除的状态字段须同步移出例外清单")
			.containsExactlyInAnyOrderElementsOf(expectedFields());
	}

	private static Set<String> expectedFields() {
		Set<String> expected = new HashSet<>(LIFECYCLE);
		expected.addAll(SECURITY_STATE);
		return expected;
	}

	@Test
	void aiCancellationNeedsNoUnboundedMapException() {
		assertThat(expectedFields()).noneMatch(field -> field.startsWith("ai."));
	}

	@Test
	void catchesInterfaceTypedAndConstructorAssignedFieldsButAllowsLocals(@TempDir Path tmp) throws IOException {
		Path file = tmp.resolve("Example.java");
		Files.writeString(file, """
			package com.mugsun.boot.example;
			class Example {
				private final Map<String, String> first =
					new java.util.concurrent.ConcurrentHashMap<>();
				private final Map<String, String> second;
				Example() { this.second = new ConcurrentHashMap<>(); }
				void local() { var scratch = new ConcurrentHashMap<>(); }
			}
			""");
		assertThat(rawFields(List.of(file))).containsExactlyInAnyOrder("example.Example.first", "example.Example.second");
	}

	private static Set<String> rawFields(List<Path> sources) throws IOException {
		Set<String> found = new HashSet<>();
		var compiler = ToolProvider.getSystemJavaCompiler();
		try (var files = compiler.getStandardFileManager(null, null, null)) {
			var task = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null,
				files.getJavaFileObjectsFromPaths(sources));
			for (var unit : task.parse()) {
				String pkg = unit.getPackageName().toString().replaceFirst("^com\\.mugsun\\.boot\\.", "");
				new TreeScanner<Void, String>() {
					@Override
					public Void visitClass(ClassTree type, String parent) {
						String owner = parent + "." + type.getSimpleName();
						Set<String> fields = new HashSet<>();
						for (Tree member : type.getMembers()) {
							if (member instanceof VariableTree field) {
								fields.add(field.getName().toString());
								if (RAW.matcher(field.toString()).find()) {
									found.add(owner + "." + field.getName());
								}
							}
						}
						new TreeScanner<Void, Void>() {
							@Override
							public Void visitAssignment(AssignmentTree node, Void unused) {
								String name = node.getVariable().toString().replaceFirst("^this\\.", "");
								if (fields.contains(name) && RAW.matcher(node.getExpression().toString()).find()) {
									found.add(owner + "." + name);
								}
								return super.visitAssignment(node, unused);
							}
						}.scan(type.getMembers(), null);
						return super.visitClass(type, owner);
					}
				}.scan(unit, pkg);
			}
		}
		return found;
	}
}
