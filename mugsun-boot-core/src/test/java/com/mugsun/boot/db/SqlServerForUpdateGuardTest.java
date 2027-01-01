package com.mugsun.boot.db;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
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
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 六方言 SQL Server 兼容性守卫：禁止在面向六方言的生产模块（core / ai / gis）调用 MyBatis-Flex
 * {@code QueryWrapper.forUpdate()}——该方法在 SQL Server 下仍会拼出非法语法 {@code FOR UPDATE}，
 * 必须统一改用方言感知的 {@code RuntimeSql.lockRow(DbDialects.current(), ...)}。
 */
class SqlServerForUpdateGuardTest {

	private static final List<String> SIX_DIALECT_MODULES = List.of(
		"mugsun-boot-core", "mugsun-boot-ai", "mugsun-boot-gis");

	@Test
	@DisplayName("六方言模块生产代码严禁裸调 QueryWrapper.forUpdate()")
	void sixDialectModulesNeverCallBareForUpdate() throws IOException {
		List<String> violations = scan(repoRoot());
		assertThat(violations)
			.as("MyBatis-Flex .forUpdate() 在 SQL Server 下会生成非法 SQL，请改用 RuntimeSql.lockRow(DbDialects.current(), ...)")
			.isEmpty();
	}

	@Test
	@DisplayName("守卫自检：拦截 .forUpdate()，放行 RuntimeSql.lockRow(...)")
	void guardDetectsForUpdateAndAllowsRuntimeSqlLockRow(@TempDir Path tmp) throws IOException {
		Path bad = tmp.resolve("mugsun-boot-core/src/main/java/com/example/BadLock.java");
		Files.createDirectories(bad.getParent());
		Files.writeString(bad, """
			package com.example;
			class BadLock {
				void lock(com.mybatisflex.core.query.QueryWrapper q) {
					q.eq("id", 1L).forUpdate();
				}
			}
			""", StandardCharsets.UTF_8);

		Path good = tmp.resolve("mugsun-boot-ai/src/main/java/com/example/GoodLock.java");
		Files.createDirectories(good.getParent());
		Files.writeString(good, """
			package com.example;
			class GoodLock {
				String sql() {
					return "SELECT id FROM t WITH (UPDLOCK, ROWLOCK) WHERE id = ?";
				}
			}
			""", StandardCharsets.UTF_8);

		List<String> violations = scan(tmp);
		assertThat(violations).singleElement().asString().contains("BadLock.java").contains(".forUpdate()");
	}

	static List<String> scan(Path root) throws IOException {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		assertThat(compiler).as("运行测试须具备 JDK JavaCompiler").isNotNull();

		List<String> violations = new ArrayList<>();
		for (String module : SIX_DIALECT_MODULES) {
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
					cu.accept(new TreeScanner<Void, Void>() {
						@Override
						public Void visitMethodInvocation(MethodInvocationTree node, Void p) {
							if (node.getMethodSelect() instanceof MemberSelectTree ms
								&& "forUpdate".contentEquals(ms.getIdentifier())
								&& node.getArguments().isEmpty()) {
								violations.add(rel + " : 禁止调用 .forUpdate()，请改用 RuntimeSql.lockRow(...)");
							}
							return super.visitMethodInvocation(node, p);
						}
					}, null);
				}
			}
		}
		return violations;
	}

	private static Path repoRoot() {
		Path cur = Path.of("").toAbsolutePath().normalize();
		while (cur != null) {
			if (Files.isRegularFile(cur.resolve("pom.xml")) && Files.isDirectory(cur.resolve("mugsun-boot-core"))) {
				return cur;
			}
			cur = cur.getParent();
		}
		throw new IllegalStateException("找不到 mugsun-boot 仓库根目录");
	}
}
