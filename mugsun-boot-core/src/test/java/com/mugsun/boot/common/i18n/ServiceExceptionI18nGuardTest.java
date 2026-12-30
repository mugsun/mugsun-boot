package com.mugsun.boot.common.i18n;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 反向中文 i18n 守卫：补齐 {@link AbstractI18nBundleTest} 只查「译文→代码」的盲区。
 * 扫描全仓存在模块的 {@code src/main/java}，要求每一条直接写入的中文 {@code new ServiceException("...")}
 * 字面量都在各模块的 {@code mugsun-boot*_en.properties} 中具备对应英文译文，防止英文界面漏出中文报错。
 */
class ServiceExceptionI18nGuardTest {

	private static final List<String> MODULES = List.of(
		"mugsun-boot-core", "mugsun-boot-ai", "mugsun-boot-gis", "mugsun-boot-track");

	private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");

	@Test
	@DisplayName("全仓生产代码中所有中文 ServiceException 字面量均具备英文翻译")
	void everyChineseServiceExceptionLiteralHasEnglishTranslation() throws IOException {
		Path root = repoRoot();
		Set<String> translatedKeys = loadAllEnglishKeys(root);
		assertThat(translatedKeys).as("应能加载各模块英文 i18n 词条").isNotEmpty();

		List<String> missing = scanMissing(root, translatedKeys);
		assertThat(missing)
			.as("发现缺少英文翻译的 ServiceException 中文提示语，请补充至对应模块的 *_en.properties")
			.isEmpty();
	}

	@Test
	@DisplayName("守卫自检：拦截未翻译中文 ServiceException，放行已翻译与纯英文提示")
	void guardDetectsUntranslatedAndAllowsTranslated(@TempDir Path tmp) throws IOException {
		Path props = tmp.resolve("mugsun-boot-core/src/main/resources/i18n/mugsun-boot_en.properties");
		Files.createDirectories(props.getParent());
		Files.writeString(props, "已翻译提示=Translated prompt\n", StandardCharsets.UTF_8);

		Path java = tmp.resolve("mugsun-boot-core/src/main/java/com/example/Demo.java");
		Files.createDirectories(java.getParent());
		Files.writeString(java, """
			package com.example;
			class Demo {
				void run() {
					if (false) throw new ServiceException("已翻译提示");
					if (false) throw new ServiceException("English only");
					throw new ServiceException("漏翻译的中文错误");
				}
			}
			""", StandardCharsets.UTF_8);

		Set<String> keys = loadAllEnglishKeys(tmp);
		List<String> missing = scanMissing(tmp, keys);
		assertThat(missing).singleElement().asString().contains("Demo.java").contains("漏翻译的中文错误");
	}

	static Set<String> loadAllEnglishKeys(Path root) throws IOException {
		Set<String> keys = new HashSet<>();
		for (String module : MODULES) {
			Path i18nDir = root.resolve(module).resolve("src/main/resources/i18n");
			if (!Files.isDirectory(i18nDir)) {
				continue;
			}
			try (Stream<Path> files = Files.list(i18nDir)) {
				for (Path file : files.filter(p -> p.getFileName().toString().startsWith("mugsun-boot")
					&& p.getFileName().toString().endsWith("_en.properties")).toList()) {
					for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
						String trimmed = line.strip();
						if (trimmed.isEmpty() || trimmed.startsWith("#")) {
							continue;
						}
						int eq = indexOfUnescapedEquals(trimmed);
						if (eq > 0) {
							String key = trimmed.substring(0, eq).replace("\\=", "=").strip();
							keys.add(key);
						}
					}
				}
			}
		}
		return keys;
	}

	private static int indexOfUnescapedEquals(String line) {
		for (int i = 0; i < line.length(); i++) {
			if (line.charAt(i) == '=' && (i == 0 || line.charAt(i - 1) != '\\')) {
				return i;
			}
		}
		return -1;
	}

	static List<String> scanMissing(Path root, Set<String> translatedKeys) throws IOException {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		assertThat(compiler).as("运行测试须具备 JDK JavaCompiler").isNotNull();

		List<String> missing = new ArrayList<>();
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
				JavacTask task = (JavacTask) compiler.getTask(null, fm, null, List.of("--release", "21"), null, units);
				for (CompilationUnitTree cu : task.parse()) {
					Path file = Path.of(cu.getSourceFile().toUri());
					String rel = root.relativize(file).toString().replace('\\', '/');
					cu.accept(new TreeScanner<Void, Void>() {
						@Override
						public Void visitNewClass(NewClassTree node, Void p) {
							String id = node.getIdentifier().toString();
							if ("ServiceException".equals(id) || id.endsWith(".ServiceException")) {
								for (ExpressionTree arg : node.getArguments()) {
									if (arg.getKind() == Tree.Kind.STRING_LITERAL
										&& arg instanceof LiteralTree lit
										&& lit.getValue() instanceof String text
										&& CJK.matcher(text).find()
										&& !translatedKeys.contains(text)) {
										missing.add(rel + " -> " + text);
									}
								}
							}
							return super.visitNewClass(node, p);
						}
					}, null);
				}
			}
		}
		return missing;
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
