package com.mugsun.boot.arch;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code mugsun-boot-core} 内部领域模块边界架构守卫（基于 JDK {@link JavacTask} AST 精确解析 import 与全限定名）：
 * <ol>
 *   <li><b>核心领域零循环依赖</b>：对核心领域包（{@code common}/{@code datascope}/{@code datasource}/
 *       {@code websocket}/{@code log}/{@code auth}/{@code system}/{@code flow}/{@code message}/{@code notify}）
 *       的跨包具体实现依赖图（{@code *.spi.*} 纯端口契约除外，端口纯度由 {@link SpiContractGuardTest} 守卫）
 *       执行 Tarjan 强连通分量检测，强制 0 循环依赖；</li>
 *   <li><b>低层基础设施禁止反向依赖高层业务</b>：{@code common} / {@code datasource} / {@code datascope}
 *       严禁依赖任何他域的 {@code *.controller.*}、{@code *.service.*}、{@code *Controller}、{@code *Service}
 *       以及 {@code system.entity.*}；</li>
 *   <li><b>禁止绕过门面直连他域 Mapper（覆盖 import 与内联全限定名）</b>：补齐正则仅查 import 的盲区，
 *       拦截任何内联 {@code com.mugsun.boot.<other>.mapper.*} 偷渡依赖。</li>
 * </ol>
 */
class DomainModuleBoundaryGuardTest {

	private static final String BASE_PREFIX = "com.mugsun.boot.";

	/** 强制零循环依赖的核心领域包集合（含规划的 flow 域） */
	static final Set<String> CORE_DOMAINS = Set.of(
		"common", "datascope", "datasource", "websocket", "log", "auth", "system", "flow", "message", "notify"
	);

	/** 低层基础设施域：严禁反向耦合高层业务 Controller / Service / system.entity */
	static final Set<String> INFRA_DOMAINS = Set.of("common", "datasource", "datascope");

	/** 存量跨域 Mapper 冻结名单（仅限 SPI 本地适配器与已登记横切存量；严禁新增，还清必删） */
	static final Set<String> ALLOWED_CROSS_MAPPER_FILES = Set.of(
		"app/AppInboxService.java",
		"config/DataInitializer.java",
		"online/OnlineService.java",
		"search/GlobalSearchController.java",
		"system/service/LocalClientLookupPort.java",
		"system/service/LocalFeedbackLookupPort.java",
		"system/service/LocalPasswordPolicyPort.java",
		"system/service/LocalTenantDatasourceLookupPort.java",
		"system/service/LocalTenantLookupPort.java"
	);

	record Reference(String sourceFile, String sourceDomain, String targetDomain, String targetFqn) {
		boolean isSpiTarget() {
			return targetFqn.startsWith(BASE_PREFIX + targetDomain + ".spi.");
		}

		boolean isMapperTarget() {
			return targetFqn.startsWith(BASE_PREFIX + targetDomain + ".mapper.");
		}
	}

	record AuditReport(int scannedFiles,
					   List<List<String>> coreCycles,
					   List<String> infraReverseViolations,
					   List<String> crossMapperViolations,
					   List<String> staleCrossMapperEntries) {
	}

	@Test
	@DisplayName("核心领域包之间零循环依赖（Tarjan SCC 全 DAG 校验）")
	void coreDomainsHaveZeroCycles() throws IOException {
		AuditReport report = audit(coreBootRoot(repoRoot()), ALLOWED_CROSS_MAPPER_FILES);
		assertThat(report.scannedFiles())
			.as("应扫描到足够数量的 mugsun-boot-core 生产源码文件（防空转）")
			.isGreaterThanOrEqualTo(300);
		assertThat(report.coreCycles())
			.as("发现核心领域模块循环依赖（SCC），请通过 *.spi.* 端口或下沉共享类型打破环路")
			.isEmpty();
	}

	@Test
	@DisplayName("低层基础设施（common/datasource/datascope）零反向依赖高层业务 Controller/Service/system.entity")
	void infraDomainsNeverDependOnHigherBusinessLayers() throws IOException {
		AuditReport report = audit(coreBootRoot(repoRoot()), ALLOWED_CROSS_MAPPER_FILES);
		assertThat(report.infraReverseViolations())
			.as("低层基础设施包禁止反向依赖业务域 Controller / Service 或 system.entity")
			.isEmpty();
	}

	@Test
	@DisplayName("严禁通过 import 或内联全限定名绕过门面直连他域 Mapper，且冻结名单保持紧致")
	void noUnauthorizedCrossDomainMapperCouplingViaImportOrFqn() throws IOException {
		AuditReport report = audit(coreBootRoot(repoRoot()), ALLOWED_CROSS_MAPPER_FILES);
		assertThat(report.crossMapperViolations())
			.as("发现未经允许的跨域直连 Mapper（含内联全限定名写法），请改为经对方 Service 或 SPI 端口访问")
			.isEmpty();
		assertThat(report.staleCrossMapperEntries())
			.as("以下文件已不再跨域直连 Mapper，请从 ALLOWED_CROSS_MAPPER_FILES 移除")
			.isEmpty();
	}

	@Test
	@DisplayName("反证夹具：准确拦截核心领域循环依赖、基础设施反向耦合业务层、内联 FQN 偷渡 Mapper，且不误报注释/字符串")
	void guardCatchesCyclesInfraReverseDepsAndFqnMapperBypass(@TempDir Path tmp) throws IOException {
		Path bootRoot = tmp.resolve("com/mugsun/boot");
		// 1) 循环依赖：log -> auth -> log
		writeJava(bootRoot.resolve("log/BadLog.java"), """
			package com.mugsun.boot.log;
			import com.mugsun.boot.auth.BadAuth;
			public class BadLog { BadAuth a; }
			""");
		writeJava(bootRoot.resolve("auth/BadAuth.java"), """
			package com.mugsun.boot.auth;
			import com.mugsun.boot.log.BadLog;
			public class BadAuth { BadLog l; }
			""");
		// 2) 基础设施反向依赖高层 Service + 内联 FQN
		writeJava(bootRoot.resolve("datasource/BadDs.java"), """
			package com.mugsun.boot.datasource;
			public class BadDs {
				void f() { com.mugsun.boot.system.service.UserService.class.getName(); }
			}
			""");
		writeJava(bootRoot.resolve("common/BadCommon.java"), """
			package com.mugsun.boot.common;
			import com.mugsun.boot.system.entity.SysUser;
			public class BadCommon { SysUser u; }
			""");
		// 3) 内联全限定名偷渡跨域 Mapper（无 import 语句）
		writeJava(bootRoot.resolve("message/SneakyMessageService.java"), """
			package com.mugsun.boot.message;
			public class SneakyMessageService {
				private com.mugsun.boot.system.mapper.SysUserMapper mapper;
			}
			""");
		// 4) 注释与字符串字面量中出现跨域 Mapper 不得误报
		writeJava(bootRoot.resolve("websocket/CleanWs.java"), """
			package com.mugsun.boot.websocket;
			// com.mugsun.boot.system.mapper.SysUserMapper
			public class CleanWs {
				private static final String DOC = "com.mugsun.boot.system.mapper.SysUserMapper";
			}
			""");

		AuditReport report = audit(bootRoot, Set.of());
		assertThat(report.scannedFiles()).isEqualTo(6);
		assertThat(report.coreCycles()).anySatisfy(scc -> assertThat(scc).containsExactly("auth", "log"));
		assertThat(report.infraReverseViolations())
			.hasSize(2)
			.anySatisfy(v -> assertThat(v).contains("datasource/BadDs.java").contains("UserService"))
			.anySatisfy(v -> assertThat(v).contains("common/BadCommon.java").contains("SysUser"));
		assertThat(report.crossMapperViolations())
			.hasSize(1)
			.allSatisfy(v -> assertThat(v).contains("message/SneakyMessageService.java").contains("SysUserMapper"));
	}

	static AuditReport audit(Path bootRoot, Set<String> allowedCrossMapperFiles) throws IOException {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		assertThat(compiler).as("运行架构守卫测试需要 JDK JavaCompiler").isNotNull();

		List<Path> javaFiles;
		try (Stream<Path> walk = Files.walk(bootRoot)) {
			javaFiles = walk.filter(Files::isRegularFile)
				.filter(p -> p.toString().endsWith(".java"))
				.sorted()
				.toList();
		}

		List<Reference> references = new ArrayList<>();
		try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
			Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(javaFiles);
			JavacTask task = (JavacTask) compiler.getTask(null, fm, null, List.of("--release", "25"), null, units);
			for (CompilationUnitTree cu : task.parse()) {
				Path file = Path.of(cu.getSourceFile().toUri());
				Path rel = bootRoot.relativize(file);
				if (rel.getNameCount() < 2) {
					continue;
				}
				String relPath = rel.toString().replace('\\', '/');
				String sourceDomain = rel.getName(0).toString();
				Set<String> seenTargets = new LinkedHashSet<>();

				for (ImportTree imp : cu.getImports()) {
					String target = imp.getQualifiedIdentifier().toString();
					recordTarget(relPath, sourceDomain, target, seenTargets, references);
				}

				new TreeScanner<Void, Void>() {
					@Override
					public Void visitMemberSelect(MemberSelectTree node, Void unused) {
						String expr = node.toString();
						if (expr.startsWith(BASE_PREFIX)) {
							recordTarget(relPath, sourceDomain, expr, seenTargets, references);
							// 不必继续下钻同一条 FQN 链，避免重复记录前缀
							return null;
						}
						return super.visitMemberSelect(node, unused);
					}
				}.scan(cu.getTypeDecls(), null);
			}
		}

		// 1) 构建核心领域非 SPI 依赖图并跑 Tarjan SCC 查环
		Map<String, Set<String>> coreGraph = new TreeMap<>();
		for (String d : CORE_DOMAINS) {
			coreGraph.put(d, new TreeSet<>());
		}
		Map<String, List<String>> coreEdgeEvidence = new HashMap<>();
		List<String> infraViolations = new ArrayList<>();
		Set<String> crossMapperFiles = new TreeSet<>();
		List<String> crossMapperViolations = new ArrayList<>();

		for (Reference ref : references) {
			if (CORE_DOMAINS.contains(ref.sourceDomain()) && CORE_DOMAINS.contains(ref.targetDomain()) && !ref.isSpiTarget()) {
				coreGraph.get(ref.sourceDomain()).add(ref.targetDomain());
				coreEdgeEvidence.computeIfAbsent(ref.sourceDomain() + "->" + ref.targetDomain(), k -> new ArrayList<>())
					.add(ref.sourceFile() + " => " + ref.targetFqn());
			}
			if (INFRA_DOMAINS.contains(ref.sourceDomain()) && isForbiddenInfraTarget(ref)) {
				infraViolations.add(ref.sourceFile() + " (" + ref.sourceDomain() + ") => " + ref.targetFqn());
			}
			if (ref.isMapperTarget()) {
				crossMapperFiles.add(ref.sourceFile());
				if (!allowedCrossMapperFiles.contains(ref.sourceFile())) {
					crossMapperViolations.add(ref.sourceFile() + " => " + ref.targetFqn());
				}
			}
		}

		List<List<String>> cycles = findStronglyConnectedComponents(coreGraph);
		List<String> stale = new ArrayList<>();
		for (String allowed : new TreeSet<>(allowedCrossMapperFiles)) {
			if (!crossMapperFiles.contains(allowed)) {
				stale.add(allowed);
			}
		}

		Collections.sort(infraViolations);
		Collections.sort(crossMapperViolations);
		return new AuditReport(javaFiles.size(), cycles, infraViolations, crossMapperViolations, stale);
	}

	private static boolean isForbiddenInfraTarget(Reference ref) {
		if (ref.isSpiTarget()) {
			return false;
		}
		String fqn = ref.targetFqn();
		String afterDomain = fqn.substring((BASE_PREFIX + ref.targetDomain() + ".").length());
		if ("system".equals(ref.targetDomain()) && afterDomain.startsWith("entity.")) {
			return true;
		}
		if (afterDomain.startsWith("controller.") || afterDomain.startsWith("service.")) {
			return true;
		}
		String[] segments = afterDomain.split("\\.");
		for (String seg : segments) {
			if (!seg.isEmpty() && Character.isUpperCase(seg.charAt(0))
				&& (seg.endsWith("Controller") || seg.endsWith("Service"))) {
				return true;
			}
		}
		return false;
	}

	private static void recordTarget(String relPath, String sourceDomain, String rawTarget,
									 Set<String> seenTargets, List<Reference> out) {
		if (!rawTarget.startsWith(BASE_PREFIX)) {
			return;
		}
		String tail = rawTarget.substring(BASE_PREFIX.length());
		int dot = tail.indexOf('.');
		if (dot <= 0) {
			return;
		}
		String targetDomain = tail.substring(0, dot);
		if (targetDomain.equals(sourceDomain) || !Character.isLowerCase(targetDomain.charAt(0))) {
			return;
		}
		// 归一化到类型级（截断类后的静态方法/字段名）
		String normalized = normalizeTypeFqn(rawTarget);
		if (seenTargets.add(normalized)) {
			out.add(new Reference(relPath, sourceDomain, targetDomain, normalized));
		}
	}

	private static String normalizeTypeFqn(String fqn) {
		String[] parts = fqn.split("\\.");
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < parts.length; i++) {
			if (i > 0) {
				sb.append('.');
			}
			sb.append(parts[i]);
			if (!parts[i].isEmpty() && Character.isUpperCase(parts[i].charAt(0))) {
				// 停在首个顶层类名处（避免 Foo.barMethod / Foo.CONSTANT 拆成多条重复边）
				break;
			}
		}
		return sb.toString();
	}

	private static List<List<String>> findStronglyConnectedComponents(Map<String, Set<String>> graph) {
		Map<String, Integer> index = new HashMap<>();
		Map<String, Integer> lowlink = new HashMap<>();
		Deque<String> stack = new ArrayDeque<>();
		Set<String> onStack = new LinkedHashSet<>();
		List<List<String>> sccs = new ArrayList<>();
		int[] currentIndex = {0};

		for (String node : graph.keySet()) {
			if (!index.containsKey(node)) {
				strongConnect(node, graph, index, lowlink, stack, onStack, sccs, currentIndex);
			}
		}
		return sccs;
	}

	private static void strongConnect(String v, Map<String, Set<String>> graph,
									  Map<String, Integer> index, Map<String, Integer> lowlink,
									  Deque<String> stack, Set<String> onStack,
									  List<List<String>> sccs, int[] currentIndex) {
		index.put(v, currentIndex[0]);
		lowlink.put(v, currentIndex[0]);
		currentIndex[0]++;
		stack.push(v);
		onStack.add(v);

		for (String w : graph.getOrDefault(v, Set.of())) {
			if (!index.containsKey(w)) {
				strongConnect(w, graph, index, lowlink, stack, onStack, sccs, currentIndex);
				lowlink.put(v, Math.min(lowlink.get(v), lowlink.get(w)));
			} else if (onStack.contains(w)) {
				lowlink.put(v, Math.min(lowlink.get(v), index.get(w)));
			}
		}

		if (lowlink.get(v).equals(index.get(v))) {
			List<String> component = new ArrayList<>();
			while (true) {
				String w = stack.pop();
				onStack.remove(w);
				component.add(w);
				if (w.equals(v)) {
					break;
				}
			}
			if (component.size() > 1) {
				Collections.sort(component);
				sccs.add(component);
			}
		}
	}

	private static Path coreBootRoot(Path repoRoot) {
		return repoRoot.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot");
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

	private static void writeJava(Path path, String content) throws IOException {
		Files.createDirectories(path.getParent());
		Files.writeString(path, content, StandardCharsets.UTF_8);
	}
}
