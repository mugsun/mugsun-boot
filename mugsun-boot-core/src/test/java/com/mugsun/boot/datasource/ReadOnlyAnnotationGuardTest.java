package com.mugsun.boot.datasource;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ModifiersTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RW-V2 读写分离注解架构守卫（跨 core / gis / track / ai 四模块 AST 扫描）：
 * <ol>
 *   <li>严禁类级 {@code @ReadOnly}（只允许精准标注在明确只读的 Method 上，防止误伤同类的写方法）；</li>
 *   <li>严禁 {@code @ReadOnly} 与非只读 {@code @Transactional} 共标（含类级可写 {@code @Transactional} 未被方法级 {@code readOnly = true} 覆盖）；</li>
 *   <li>严禁 {@code @ReadOnly} 标注在强一致认证、分布式锁、序号生成、配额扣减、审计哈希链与 Outbox/幂等路径上；</li>
 *   <li>确认全仓已有至少 20 个合规高频读口接入 {@code @ReadOnly}，防守卫空转。</li>
 * </ol>
 */
class ReadOnlyAnnotationGuardTest {

	private static final List<String> MODULES = List.of(
		"mugsun-boot-core", "mugsun-boot-gis", "mugsun-boot-track", "mugsun-boot-ai");

	/** 强一致认证、锁、序号、配额、哈希链、Outbox 与幂等红线类（严禁挂 @ReadOnly） */
	private static final Set<String> FORBIDDEN_CLASS_SIMPLE_NAMES = Set.of(
		"AuthController", "AuthAccountEndpoints", "LoginLockService", "TotpService",
		"OAuthController", "OAuthService", "OpenApiInterceptor", "CaptchaController",
		"TenantValidator", "ApiKeyVerifyPort", "LocalApiKeyVerifyPort",
		"OperationLogService", "SerialNumberService", "AiQuotaBizService",
		"OutboxRelay", "IdempotentConsumerGuard"
	);

	private static final Set<String> FORBIDDEN_METHOD_ANNOTATIONS = Set.of(
		"DistributedLock", "RepeatSubmit"
	);

	private static final Set<String> FORBIDDEN_BODY_MARKERS = Set.of(
		"lockTemplate.", "lastRecordHash(", "claimBatch("
	);

	record ScanResult(int readOnlyMethodCount, List<String> violations) {
	}

	@Test
	@DisplayName("全仓四模块 @ReadOnly 注解满足方法级、零写事务冲突与零强一致路径违规，且覆盖首批 >= 20 个读口")
	void allProductionReadOnlyAnnotationsComplyWithGuardRules() throws IOException {
		ScanResult result = scanModules(repoRoot());
		assertThat(result.violations())
			.as("发现违规使用 @ReadOnly 的生产代码（禁类级、禁与可写 @Transactional 共标、禁标在强一致认证/锁/序号/配额/哈希链路径）")
			.isEmpty();
		assertThat(result.readOnlyMethodCount())
			.as("全仓首批高频纯读口应至少有 20 处方法级 @ReadOnly 标注")
			.isGreaterThanOrEqualTo(20);
	}

	@Test
	@DisplayName("反证夹具：类级 @ReadOnly、非只读 @Transactional、强一致类与 @DistributedLock 均被精准拦截，合法只读方法放行")
	void guardRejectsViolationsAndAllowsSafeReadOnlyMethods(@TempDir Path tmp) throws IOException {
		writeFile(tmp.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot/demo/BadClassLevel.java"), """
			package com.mugsun.boot.demo;
			import com.mugsun.core.datasource.ReadOnly;
			@ReadOnly
			public class BadClassLevel {
				public void list() {}
			}
			""");
		writeFile(tmp.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot/demo/BadTxConflict.java"), """
			package com.mugsun.boot.demo;
			import com.mugsun.core.datasource.ReadOnly;
			import org.springframework.transaction.annotation.Transactional;
			public class BadTxConflict {
				@ReadOnly
				@Transactional
				public void writeWithReadOnly() {}

				@ReadOnly
				@Transactional(readOnly = true)
				public void validReadTx() {}
			}
			""");
		writeFile(tmp.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot/demo/BadClassTx.java"), """
			package com.mugsun.boot.demo;
			import com.mugsun.core.datasource.ReadOnly;
			import org.springframework.transaction.annotation.Transactional;
			@Transactional
			public class BadClassTx {
				@ReadOnly
				public void inheritsWriteTx() {}
			}
			""");
		writeFile(tmp.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot/auth/AuthController.java"), """
			package com.mugsun.boot.auth;
			import com.mugsun.core.datasource.ReadOnly;
			public class AuthController {
				@ReadOnly
				public void loginCheck() {}
			}
			""");
		writeFile(tmp.resolve("mugsun-boot-ai/src/main/java/com/mugsun/boot/ai/service/AiQuotaBizService.java"), """
			package com.mugsun.boot.ai.service;
			import com.mugsun.core.datasource.ReadOnly;
			public class AiQuotaBizService {
				@ReadOnly
				public void checkQuota() {}
			}
			""");
		writeFile(tmp.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot/demo/BadLockedRead.java"), """
			package com.mugsun.boot.demo;
			import com.mugsun.core.datasource.ReadOnly;
			import com.mugsun.core.lock.annotation.DistributedLock;
			public class BadLockedRead {
				@ReadOnly
				@DistributedLock(key = "k")
				public void lockedRead() {}
			}
			""");

		ScanResult result = scanModules(tmp);
		assertThat(result.readOnlyMethodCount()).isEqualTo(6);
		assertThat(result.violations()).hasSize(6);
		assertThat(result.violations()).anySatisfy(v -> assertThat(v).contains("BadClassLevel").contains("禁止类级 @ReadOnly"));
		assertThat(result.violations()).anySatisfy(v -> assertThat(v).contains("BadTxConflict#writeWithReadOnly"));
		assertThat(result.violations()).anySatisfy(v -> assertThat(v).contains("BadClassTx#inheritsWriteTx"));
		assertThat(result.violations()).anySatisfy(v -> assertThat(v).contains("AuthController#loginCheck"));
		assertThat(result.violations()).anySatisfy(v -> assertThat(v).contains("AiQuotaBizService#checkQuota"));
		assertThat(result.violations()).anySatisfy(v -> assertThat(v).contains("BadLockedRead#lockedRead"));
	}

	static ScanResult scanModules(Path root) throws IOException {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		assertThat(compiler).as("运行守卫须具备 JDK JavaCompiler").isNotNull();

		int[] count = {0};
		List<String> violations = new ArrayList<>();
		for (String module : MODULES) {
			Path srcMain = root.resolve(module).resolve("src/main/java");
			if (!Files.isDirectory(srcMain)) {
				continue;
			}
			List<Path> javaFiles;
			try (Stream<Path> walk = Files.walk(srcMain)) {
				javaFiles = walk.filter(Files::isRegularFile)
					.filter(p -> p.toString().endsWith(".java"))
					.sorted()
					.toList();
			}
			if (javaFiles.isEmpty()) {
				continue;
			}
			try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
				Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(javaFiles);
				JavacTask task = (JavacTask) compiler.getTask(null, fm, null, List.of("--release", "25"), null, units);
				for (CompilationUnitTree cu : task.parse()) {
					Path file = Path.of(cu.getSourceFile().toUri());
					String rel = root.relativize(file).toString().replace('\\', '/');
					for (Tree decl : cu.getTypeDecls()) {
						if (decl instanceof ClassTree classTree) {
							inspectClass(rel, classTree.getSimpleName().toString(), classTree, count, violations);
						}
					}
				}
			}
		}
		return new ScanResult(count[0], violations);
	}

	private static void inspectClass(String relFile, String classSimpleName, ClassTree classTree,
									 int[] readOnlyMethodCount, List<String> violations) {
		if (hasAnnotation(classTree.getModifiers(), "ReadOnly")) {
			violations.add(relFile + " (" + classSimpleName + ") : 禁止类级 @ReadOnly，只允许标注在明确只读的方法上");
		}
		Boolean classTxReadOnly = transactionalReadOnlyFlag(classTree.getModifiers());

		for (Tree member : classTree.getMembers()) {
			if (member instanceof MethodTree mt && mt.getReturnType() != null) {
				if (hasAnnotation(mt.getModifiers(), "ReadOnly")) {
					readOnlyMethodCount[0]++;
					String location = relFile + " (" + classSimpleName + "#" + mt.getName() + ")";
					if (FORBIDDEN_CLASS_SIMPLE_NAMES.contains(classSimpleName)) {
						violations.add(location + " : 严禁在强一致认证/锁/序号/配额/哈希链类上标注 @ReadOnly");
					}
					Boolean methodTxReadOnly = transactionalReadOnlyFlag(mt.getModifiers());
					if (Boolean.FALSE.equals(methodTxReadOnly)) {
						violations.add(location + " : 严禁 @ReadOnly 与非只读 @Transactional 共标");
					} else if (methodTxReadOnly == null && Boolean.FALSE.equals(classTxReadOnly)) {
						violations.add(location + " : 类级声明了非只读 @Transactional，方法未显式覆盖 @Transactional(readOnly = true)");
					}
					for (String forbiddenAnn : FORBIDDEN_METHOD_ANNOTATIONS) {
						if (hasAnnotation(mt.getModifiers(), forbiddenAnn)) {
							violations.add(location + " : 严禁 @ReadOnly 与 @" + forbiddenAnn + " 共标");
						}
					}
					if (mt.getBody() != null) {
						String bodyText = mt.getBody().toString();
						for (String marker : FORBIDDEN_BODY_MARKERS) {
							if (bodyText.contains(marker)) {
								violations.add(location + " : 方法体包含强一致调用 `" + marker + "`，严禁标注 @ReadOnly");
							}
						}
					}
				}
			} else if (member instanceof ClassTree nested) {
				inspectClass(relFile, nested.getSimpleName().toString(), nested, readOnlyMethodCount, violations);
			}
		}
	}

	private static boolean hasAnnotation(ModifiersTree modifiers, String simpleName) {
		for (AnnotationTree ann : modifiers.getAnnotations()) {
			if (simpleName.equals(simpleNameOf(ann.getAnnotationType()))) {
				return true;
			}
		}
		return false;
	}

	/** 返回 null=无 @Transactional，Boolean.TRUE=显式 readOnly=true，Boolean.FALSE=非只读事务。 */
	private static Boolean transactionalReadOnlyFlag(ModifiersTree modifiers) {
		for (AnnotationTree ann : modifiers.getAnnotations()) {
			String simple = simpleNameOf(ann.getAnnotationType());
			if ("Transactional".equals(simple)) {
				for (ExpressionTree arg : ann.getArguments()) {
					if (arg instanceof AssignmentTree assign
						&& "readOnly".equals(assign.getVariable().toString())
						&& assign.getExpression() instanceof LiteralTree lit
						&& Boolean.TRUE.equals(lit.getValue())) {
						return Boolean.TRUE;
					}
				}
				return Boolean.FALSE;
			}
		}
		return null;
	}

	private static String simpleNameOf(Tree annotationType) {
		String raw = annotationType.toString();
		int dot = raw.lastIndexOf('.');
		return dot >= 0 ? raw.substring(dot + 1) : raw;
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

	private static void writeFile(Path path, String content) throws IOException {
		Files.createDirectories(path.getParent());
		Files.writeString(path, content, StandardCharsets.UTF_8);
	}
}
