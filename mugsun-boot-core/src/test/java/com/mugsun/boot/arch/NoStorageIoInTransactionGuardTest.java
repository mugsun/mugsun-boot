package com.mugsun.boot.arch;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ModifiersTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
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
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构守卫：严禁在数据库事务（{@code @Transactional} 或 {@code TransactionTemplate.execute/executeWithoutResult}）
 * 内直接执行对象存储远程 I/O（{@code FileStorageService} 上传/下载/删除/存在性检查，或 {@code TrackReplayStorage.save/load/deleteBlock}），
 * 防止慢 S3/OSS 响应在持锁/持连接期间耗尽数据库连接池。
 * <p>必须改用三段式 Claim-Check（短事务预留 → 事务外上传/删除 → 短事务核验提交）或 {@code Propagation.NOT_SUPPORTED}。
 */
class NoStorageIoInTransactionGuardTest {

	private static final List<String> MODULES = List.of(
		"mugsun-boot-core", "mugsun-boot-ai", "mugsun-boot-gis", "mugsun-boot-track");

	private static final Set<String> FILE_STORAGE_METHODS = Set.of("upload", "download", "delete", "exists");
	private static final Set<String> REPLAY_STORAGE_METHODS = Set.of("save", "load", "deleteBlock");
	private static final Set<String> TX_TEMPLATE_METHODS = Set.of("execute", "executeWithoutResult");

	@Test
	@DisplayName("全仓生产代码严禁在 @Transactional 或 TransactionTemplate 事务内直接调用对象存储 I/O")
	void noObjectStorageIoInsideDatabaseTransactions() throws IOException {
		List<String> violations = scan(repoRoot());
		assertThat(violations)
			.as("禁止在数据库事务内执行对象存储网络 I/O，请改用 Claim-Check 事务外上传/删除模式")
			.isEmpty();
	}

	@Test
	@DisplayName("守卫自检：拦截 @Transactional 与 TransactionTemplate 内的对象存储 I/O，放行 Claim-Check 与 NOT_SUPPORTED")
	void guardCatchesTransactionalStorageIoAndAllowsClaimCheck(@TempDir Path tmp) throws IOException {
		Path bad = tmp.resolve("mugsun-boot-track/src/main/java/com/example/BadStore.java");
		Files.createDirectories(bad.getParent());
		Files.writeString(bad, """
			package com.example;
			import org.dromara.x.file.storage.core.FileStorageService;
			import org.springframework.transaction.annotation.Transactional;
			import org.springframework.transaction.support.TransactionTemplate;
			class BadStore {
				private FileStorageService fileStorageService;
				private TrackReplayStorage storage;
				private TransactionTemplate tx;

				@Transactional
				void uploadInsideAnnotation(byte[] bytes) {
					fileStorageService.of(bytes).upload();
				}

				void saveInsideTemplate(Object block, Object info) {
					tx.executeWithoutResult(status -> {
						storage.save(block, info);
					});
				}
			}
			""", StandardCharsets.UTF_8);

		Path good = tmp.resolve("mugsun-boot-track/src/main/java/com/example/GoodStore.java");
		Files.createDirectories(good.getParent());
		Files.writeString(good, """
			package com.example;
			import org.dromara.x.file.storage.core.FileStorageService;
			import org.springframework.transaction.annotation.Propagation;
			import org.springframework.transaction.annotation.Transactional;
			import org.springframework.transaction.support.TransactionTemplate;
			class GoodStore {
				private FileStorageService fileStorageService;
				private TrackReplayStorage storage;
				private TransactionTemplate tx;

				void claimCheck(Object block, Object info) {
					tx.execute(status -> true);
					storage.save(block, info);
					tx.executeWithoutResult(status -> {});
				}

				@Transactional(propagation = Propagation.NOT_SUPPORTED)
				void deleteOutsideTx(Object info) {
					fileStorageService.delete(info);
				}
			}
			""", StandardCharsets.UTF_8);

		List<String> violations = scan(tmp);
		assertThat(violations).hasSize(2);
		assertThat(violations.get(0)).contains("BadStore.java").contains("upload");
		assertThat(violations.get(1)).contains("BadStore.java").contains("save");
	}

	static List<String> scan(Path root) throws IOException {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		assertThat(compiler).as("运行测试须具备 JDK JavaCompiler").isNotNull();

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
					new GuardVisitor(rel, violations).scan(cu, null);
				}
			}
		}
		return violations;
	}

	private static final class GuardVisitor extends TreeScanner<Void, Void> {
		private final String relFile;
		private final List<String> violations;
		private final Deque<Map<String, String>> scopes = new ArrayDeque<>();
		private final Deque<Boolean> classTx = new ArrayDeque<>();
		private boolean inTransactionalMethod;
		private int txTemplateDepth;

		GuardVisitor(String relFile, List<String> violations) {
			this.relFile = relFile;
			this.violations = violations;
		}

		@Override
		public Void visitClass(ClassTree node, Void p) {
			Map<String, String> classVars = new HashMap<>();
			for (Tree member : node.getMembers()) {
				if (member instanceof VariableTree vt && vt.getType() != null) {
					classVars.put(vt.getName().toString(), simpleType(vt.getType().toString()));
				}
			}
			scopes.push(classVars);
			Boolean ann = transactionalActive(node.getModifiers());
			classTx.push(Boolean.TRUE.equals(ann));
			try {
				return super.visitClass(node, p);
			} finally {
				classTx.pop();
				scopes.pop();
			}
		}

		@Override
		public Void visitMethod(MethodTree node, Void p) {
			Map<String, String> methodVars = new HashMap<>();
			for (VariableTree param : node.getParameters()) {
				if (param.getType() != null) {
					methodVars.put(param.getName().toString(), simpleType(param.getType().toString()));
				}
			}
			scopes.push(methodVars);
			boolean prevMethodTx = inTransactionalMethod;
			Boolean ann = transactionalActive(node.getModifiers());
			if (ann != null) {
				inTransactionalMethod = ann;
			} else {
				inTransactionalMethod = !classTx.isEmpty() && classTx.peek();
			}
			try {
				return super.visitMethod(node, p);
			} finally {
				inTransactionalMethod = prevMethodTx;
				scopes.pop();
			}
		}

		@Override
		public Void visitVariable(VariableTree node, Void p) {
			if (!scopes.isEmpty() && node.getType() != null) {
				scopes.peek().put(node.getName().toString(), simpleType(node.getType().toString()));
			}
			return super.visitVariable(node, p);
		}

		@Override
		public Void visitMethodInvocation(MethodInvocationTree node, Void p) {
			if (node.getMethodSelect() instanceof MemberSelectTree ms) {
				String methodName = ms.getIdentifier().toString();
				boolean entersTxTemplate = TX_TEMPLATE_METHODS.contains(methodName)
					&& isTransactionTemplateReceiver(ms.getExpression());

				if (inTransactionalMethod || txTemplateDepth > 0) {
					String rootType = rootReceiverType(ms.getExpression());
					if ("FileStorageService".equals(rootType) && FILE_STORAGE_METHODS.contains(methodName)) {
						violations.add(relFile + " : 事务内禁止调用 FileStorageService." + methodName + "()");
					} else if ("TrackReplayStorage".equals(rootType) && REPLAY_STORAGE_METHODS.contains(methodName)) {
						violations.add(relFile + " : 事务内禁止调用 TrackReplayStorage." + methodName + "()");
					}
				}

				if (entersTxTemplate) {
					scan(ms, p);
					txTemplateDepth++;
					try {
						for (ExpressionTree arg : node.getArguments()) {
							if (arg instanceof LambdaExpressionTree || arg instanceof NewClassTree) {
								scan(arg, p);
							} else {
								scan(arg, p);
							}
						}
					} finally {
						txTemplateDepth--;
					}
					return null;
				}
			}
			return super.visitMethodInvocation(node, p);
		}

		private boolean isTransactionTemplateReceiver(ExpressionTree expr) {
			if (expr instanceof NewClassTree nct) {
				return "TransactionTemplate".equals(simpleType(nct.getIdentifier().toString()));
			}
			String type = rootReceiverType(expr);
			if ("TransactionTemplate".equals(type)) {
				return true;
			}
			if (expr instanceof MethodInvocationTree mit && mit.getMethodSelect() instanceof IdentifierTree id) {
				return "transaction".equals(id.getName().toString());
			}
			return false;
		}

		private String rootReceiverType(ExpressionTree expr) {
			ExpressionTree cur = expr;
			while (cur instanceof MethodInvocationTree mit && mit.getMethodSelect() instanceof MemberSelectTree ms) {
				cur = ms.getExpression();
			}
			if (cur instanceof MemberSelectTree ms) {
				String field = ms.getIdentifier().toString();
				String resolved = lookupType(field);
				if (resolved != null) {
					return resolved;
				}
				cur = ms.getExpression();
			}
			if (cur instanceof IdentifierTree id) {
				return lookupType(id.getName().toString());
			}
			return null;
		}

		private String lookupType(String varName) {
			for (Map<String, String> scope : scopes) {
				String type = scope.get(varName);
				if (type != null) {
					return type;
				}
			}
			return null;
		}

		/** 返回 null 表示未标 @Transactional；Boolean.FALSE 表示 NOT_SUPPORTED / NEVER；Boolean.TRUE 表示开启事务 */
		private static Boolean transactionalActive(ModifiersTree modifiers) {
			for (AnnotationTree ann : modifiers.getAnnotations()) {
				String simple = simpleType(ann.getAnnotationType().toString());
				if ("Transactional".equals(simple)) {
					for (ExpressionTree arg : ann.getArguments()) {
						if (arg instanceof AssignmentTree assign
							&& "propagation".equals(assign.getVariable().toString())) {
							String val = assign.getExpression().toString();
							if (val.endsWith("NOT_SUPPORTED") || val.endsWith("NEVER")) {
								return Boolean.FALSE;
							}
						}
					}
					return Boolean.TRUE;
				}
			}
			return null;
		}

		private static String simpleType(String raw) {
			String noGeneric = raw.contains("<") ? raw.substring(0, raw.indexOf('<')) : raw;
			int dot = noGeneric.lastIndexOf('.');
			return (dot >= 0 ? noGeneric.substring(dot + 1) : noGeneric).trim();
		}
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
