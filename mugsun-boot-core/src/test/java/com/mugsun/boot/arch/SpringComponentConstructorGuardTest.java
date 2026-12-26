package com.mugsun.boot.arch;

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
import org.aspectj.lang.annotation.Aspect;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Controller;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import javax.lang.model.element.Modifier;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构守卫：防止 Spring Bean 多构造函数缺少 {@code @Autowired} / {@code @Inject} 引发启动期
 * {@code BeanInstantiationException: No default constructor found}。
 * <p>双层覆盖：
 * <ol>
 *   <li>反射扫描 classpath 上 {@code com.mugsun.boot} 全部 Spring 构造型类（{@code @Component}、{@code @Service}、
 *       {@code @Repository}、{@code @Controller}、{@code @RestController}、{@code @Configuration}、{@code @Aspect}、
 *       {@code @RestControllerAdvice}、{@code @ControllerAdvice} 及派生元注解）；</li>
 *   <li>使用 JDK 内置 {@link JavacTask} 语法树扫描全部四个业务模块（{@code core} / {@code gis} / {@code track} /
 *       {@code ai}）的生产源码，即使只单独运行 {@code mugsun-boot-core} 测试也能拦截可选模块的构造器歧义。</li>
 * </ol>
 */
public class SpringComponentConstructorGuardTest {

	private static final List<String> MODULES = List.of(
		"mugsun-boot-core", "mugsun-boot-gis", "mugsun-boot-track", "mugsun-boot-ai");

	private static final Set<String> STEREOTYPE_SIMPLE_NAMES = Set.of(
		"Component", "Service", "Repository", "Controller", "RestController",
		"Configuration", "AutoConfiguration", "Aspect", "RestControllerAdvice", "ControllerAdvice");

	private static final Set<String> INJECT_ANNOTATION_NAMES = Set.of(
		"jakarta.inject.Inject", "javax.inject.Inject");

	/** 反射扫描结果：已检查的 Bean 列表与违规列表。 */
	public record ScanResult(List<String> scannedBeans, List<String> violations) {
	}

	@Test
	@DisplayName("反射扫描 classpath：所有 Spring Bean 多构造器均须具备无参构造或 @Autowired/@Inject")
	void allClasspathSpringBeansHaveUnambiguousConstructor() {
		ScanResult result = scanClasspathBeans("com.mugsun.boot", Thread.currentThread().getContextClassLoader());
		assertThat(result.scannedBeans())
			.as("应扫描到足够数量的 mugsun-boot-core 生产 Spring Bean")
			.hasSizeGreaterThanOrEqualTo(100);
		assertThat(result.violations())
			.as("发现 Spring Bean 多构造函数歧义（缺少无参构造且无 @Autowired/@Inject，会导致启动期 BeanInstantiationException）")
			.isEmpty();
	}

	@Test
	@DisplayName("AST 源码扫描全仓四模块（core/gis/track/ai）：所有 Spring Bean 多构造器均须可唯一定位")
	void allModulesSourceSpringBeansHaveUnambiguousConstructor() throws IOException {
		Map<String, Integer> perModuleCounts = new LinkedHashMap<>();
		List<String> violations = scanSourceModules(repoRoot(), perModuleCounts);

		for (String module : MODULES) {
			assertThat(perModuleCounts.getOrDefault(module, 0))
				.as("模块 " + module + " 应扫描到至少 1 个 Spring Bean 类")
				.isGreaterThan(0);
		}
		assertThat(violations)
			.as("发现多模块生产代码中 Spring Bean 多构造函数歧义，请给 Spring 装配主构造器添加 @Autowired")
			.isEmpty();
	}

	@Test
	@DisplayName("反射检查器自检：拦截无 @Autowired 且无默认构造的多构造器与重复 required @Autowired，放行合法写法")
	void reflectiveInspectorCatchesAmbiguousAndAllowsValidConstructors() {
		assertThat(inspectBeanConstructors(AmbiguousTwoCtors.class))
			.isPresent()
			.get().asString().contains("AmbiguousTwoCtors").contains("2 个构造函数");
		assertThat(inspectBeanConstructors(DuplicateRequiredAutowiredCtors.class))
			.isPresent()
			.get().asString().contains("DuplicateRequiredAutowiredCtors").contains("required=true");

		assertThat(inspectBeanConstructors(SingleParamCtor.class)).isEmpty();
		assertThat(inspectBeanConstructors(TwoCtorsWithAutowired.class)).isEmpty();
		assertThat(inspectBeanConstructors(TwoCtorsWithNoArg.class)).isEmpty();
		assertThat(inspectBeanConstructors(TwoCtorsWithOptionalAutowired.class)).isEmpty();
	}

	@Test
	@DisplayName("AST 扫描器自检：跨模块反证夹具能拦下缺失 @Autowired 的 @Service/@Aspect，放行 FQN @Autowired/@Inject/无参构造")
	void astScannerCatchesAmbiguousAcrossModules(@TempDir Path tmp) throws IOException {
		writeFile(tmp.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot/demo/BadAspect.java"), """
			package com.mugsun.boot.demo;
			import org.aspectj.lang.annotation.Aspect;
			import org.springframework.stereotype.Component;
			@Aspect
			@Component
			public class BadAspect {
				public BadAspect(String a) {}
				BadAspect(String a, int b) {}
			}
			""");
		writeFile(tmp.resolve("mugsun-boot-ai/src/main/java/com/mugsun/boot/ai/BadAiService.java"), """
			package com.mugsun.boot.ai;
			import org.springframework.stereotype.Service;
			@Service
			public class BadAiService {
				public BadAiService(String a) {}
				BadAiService(String a, String b) {}
			}
			""");
		writeFile(tmp.resolve("mugsun-boot-gis/src/main/java/com/mugsun/boot/gis/GoodFqnAutowired.java"), """
			package com.mugsun.boot.gis;
			import org.springframework.stereotype.Service;
			@Service
			public class GoodFqnAutowired {
				@org.springframework.beans.factory.annotation.Autowired
				public GoodFqnAutowired(String a) {}
				GoodFqnAutowired(String a, int b) {}
			}
			""");
		writeFile(tmp.resolve("mugsun-boot-track/src/main/java/com/mugsun/boot/track/GoodInjectAndNoArg.java"), """
			package com.mugsun.boot.track;
			import org.springframework.stereotype.Component;
			import org.springframework.stereotype.Service;
			@Component
			public class GoodInjectAndNoArg {
				@jakarta.inject.Inject
				public GoodInjectAndNoArg(String a) {}
				GoodInjectAndNoArg(String a, int b) {}
				@Service
				public static class NestedWithNoArg {
					public NestedWithNoArg() {}
					public NestedWithNoArg(String a) {}
				}
			}
			""");

		Map<String, Integer> counts = new LinkedHashMap<>();
		List<String> violations = scanSourceModules(tmp, counts);
		assertThat(counts)
			.containsEntry("mugsun-boot-core", 1)
			.containsEntry("mugsun-boot-ai", 1)
			.containsEntry("mugsun-boot-gis", 1)
			.containsEntry("mugsun-boot-track", 2);
		assertThat(violations).hasSize(2);
		assertThat(violations.get(0)).contains("BadAspect");
		assertThat(violations.get(1)).contains("BadAiService");
	}

	/** 供本模块及 mugsun-boot-server 复用的反射扫描入口。 */
	public static ScanResult scanClasspathBeans(String basePackage, ClassLoader classLoader) {
		ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false) {
			@Override
			protected boolean isCandidateComponent(AnnotatedBeanDefinition beanDefinition) {
				return beanDefinition.getMetadata().isIndependent() && beanDefinition.getMetadata().isConcrete();
			}
		};
		scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));
		scanner.addIncludeFilter(new AnnotationTypeFilter(Service.class));
		scanner.addIncludeFilter(new AnnotationTypeFilter(Repository.class));
		scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
		scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
		scanner.addIncludeFilter(new AnnotationTypeFilter(Configuration.class));
		scanner.addIncludeFilter(new AnnotationTypeFilter(Aspect.class));
		scanner.addIncludeFilter(new AnnotationTypeFilter(RestControllerAdvice.class));
		scanner.addIncludeFilter(new AnnotationTypeFilter(ControllerAdvice.class));

		Set<String> candidateNames = scanner.findCandidateComponents(basePackage).stream()
			.map(BeanDefinition::getBeanClassName)
			.filter(name -> name != null && isProductionClass(name, classLoader))
			.collect(Collectors.toCollection(TreeSet::new));

		List<String> scanned = new ArrayList<>();
		List<String> violations = new ArrayList<>();
		for (String className : candidateNames) {
			Class<?> cls;
			try {
				cls = Class.forName(className, false, classLoader);
			} catch (ClassNotFoundException | LinkageError ex) {
				violations.add(className + " : 反射加载失败 -> " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
				continue;
			}
			if (cls.isInterface() || java.lang.reflect.Modifier.isAbstract(cls.getModifiers())
				|| cls.isEnum() || cls.isRecord() || cls.isAnnotation()
				|| cls.isAnonymousClass() || cls.isLocalClass()) {
				continue;
			}
			scanned.add(className);
			inspectBeanConstructors(cls).ifPresent(violations::add);
		}
		return new ScanResult(scanned, violations);
	}

	static java.util.Optional<String> inspectBeanConstructors(Class<?> cls) {
		List<Constructor<?>> ctors = Arrays.stream(cls.getDeclaredConstructors())
			.filter(c -> !c.isSynthetic())
			.toList();
		if (ctors.size() <= 1) {
			return java.util.Optional.empty();
		}

		boolean hasNoArg = false;
		int autowiredCount = 0;
		int requiredAutowiredCount = 0;

		for (Constructor<?> ctor : ctors) {
			if (ctor.getParameterCount() == 0) {
				hasNoArg = true;
			}
			Autowired autowired = AnnotatedElementUtils.findMergedAnnotation(ctor, Autowired.class);
			boolean hasInject = hasInjectAnnotation(ctor);
			if (autowired != null || hasInject) {
				autowiredCount++;
				if (hasInject || autowired.required()) {
					requiredAutowiredCount++;
				}
			}
		}

		if (requiredAutowiredCount > 1) {
			return java.util.Optional.of(cls.getName() + " : 存在 " + requiredAutowiredCount
				+ " 个 @Autowired(required=true)/@Inject 构造函数，Spring 启动期会报错（请保留唯一主构造器）");
		}
		if (!hasNoArg && autowiredCount == 0) {
			String signatures = ctors.stream()
				.map(c -> "(" + Arrays.stream(c.getParameterTypes())
					.map(Class::getSimpleName).collect(Collectors.joining(", ")) + ")")
				.collect(Collectors.joining(" ; "));
			return java.util.Optional.of(cls.getName() + " : 存在 " + ctors.size()
				+ " 个构造函数且既无无参构造也无 @Autowired/@Inject，请为 Spring 主构造器补加 @Autowired -> "
				+ signatures);
		}
		return java.util.Optional.empty();
	}

	private static boolean hasInjectAnnotation(Constructor<?> ctor) {
		for (Annotation ann : ctor.getDeclaredAnnotations()) {
			if (INJECT_ANNOTATION_NAMES.contains(ann.annotationType().getName())) {
				return true;
			}
		}
		return false;
	}

	private static boolean isProductionClass(String className, ClassLoader classLoader) {
		URL url = classLoader.getResource(className.replace('.', '/') + ".class");
		if (url == null) {
			return false;
		}
		String path = url.toString().replace('\\', '/');
		return !path.contains("/target/test-classes/");
	}

	// ---- AST 跨模块源码扫描 ----

	static List<String> scanSourceModules(Path root, Map<String, Integer> perModuleCounts) throws IOException {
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
			int[] count = {0};
			try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
				Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(javaFiles);
				JavacTask task = (JavacTask) compiler.getTask(null, fm, null, List.of("--release", "21"), null, units);
				for (CompilationUnitTree cu : task.parse()) {
					Path file = Path.of(cu.getSourceFile().toUri());
					String rel = root.relativize(file).toString().replace('\\', '/');
					for (Tree decl : cu.getTypeDecls()) {
						if (decl instanceof ClassTree classTree) {
							inspectClassTree(rel, classTree.getSimpleName().toString(), classTree, count, violations);
						}
					}
				}
			}
			perModuleCounts.put(module, count[0]);
		}
		return violations;
	}

	private static void inspectClassTree(String relFile, String qualifiedType, ClassTree tree,
										 int[] beanCount, List<String> violations) {
		if (tree.getKind() == Tree.Kind.CLASS
			&& !tree.getModifiers().getFlags().contains(Modifier.ABSTRACT)
			&& hasStereotypeAnnotation(tree.getModifiers())) {
			beanCount[0]++;
			List<MethodTree> ctors = new ArrayList<>();
			for (Tree member : tree.getMembers()) {
				if (member instanceof MethodTree mt && mt.getReturnType() == null
					&& mt.getName().contentEquals("<init>")) {
					ctors.add(mt);
				}
			}
			if (ctors.size() > 1) {
				boolean hasNoArg = false;
				int autowiredCount = 0;
				int requiredAutowiredCount = 0;
				for (MethodTree ctor : ctors) {
					if (ctor.getParameters().isEmpty()) {
						hasNoArg = true;
					}
					Boolean required = autowiredRequiredFlag(ctor.getModifiers());
					if (required != null) {
						autowiredCount++;
						if (required) {
							requiredAutowiredCount++;
						}
					}
				}
				if (requiredAutowiredCount > 1) {
					violations.add(relFile + " (" + qualifiedType + ") : 存在 " + requiredAutowiredCount
						+ " 个 required @Autowired/@Inject 构造函数");
				} else if (!hasNoArg && autowiredCount == 0) {
					violations.add(relFile + " (" + qualifiedType + ") : 存在 " + ctors.size()
						+ " 个构造函数且既无无参构造也无 @Autowired/@Inject");
				}
			}
		}

		for (Tree member : tree.getMembers()) {
			if (member instanceof ClassTree nested) {
				inspectClassTree(relFile, qualifiedType + "$" + nested.getSimpleName(), nested, beanCount, violations);
			}
		}
	}

	private static boolean hasStereotypeAnnotation(ModifiersTree modifiers) {
		for (AnnotationTree ann : modifiers.getAnnotations()) {
			String simple = simpleNameOf(ann.getAnnotationType());
			if (STEREOTYPE_SIMPLE_NAMES.contains(simple)) {
				return true;
			}
		}
		return false;
	}

	/** 返回 null 表示未标注 @Autowired/@Inject；Boolean.TRUE 表示 required=true，Boolean.FALSE 表示 required=false。 */
	private static Boolean autowiredRequiredFlag(ModifiersTree modifiers) {
		for (AnnotationTree ann : modifiers.getAnnotations()) {
			String simple = simpleNameOf(ann.getAnnotationType());
			if ("Inject".equals(simple)) {
				return Boolean.TRUE;
			}
			if ("Autowired".equals(simple)) {
				for (ExpressionTree arg : ann.getArguments()) {
					if (arg instanceof AssignmentTree assign
						&& "required".equals(assign.getVariable().toString())
						&& assign.getExpression() instanceof LiteralTree lit
						&& Boolean.FALSE.equals(lit.getValue())) {
						return Boolean.FALSE;
					}
				}
				return Boolean.TRUE;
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

	// ---- 反射检查器反证夹具（不加 Spring 构造型注解，避免触发 TestComponentScanGuardTest） ----

	@SuppressWarnings("unused")
	private static final class AmbiguousTwoCtors {
		public AmbiguousTwoCtors(String a) {}
		AmbiguousTwoCtors(String a, int b) {}
	}

	@SuppressWarnings("unused")
	private static final class SingleParamCtor {
		public SingleParamCtor(String a) {}
	}

	@SuppressWarnings("unused")
	private static final class TwoCtorsWithAutowired {
		@Autowired
		public TwoCtorsWithAutowired(String a) {}
		TwoCtorsWithAutowired(String a, int b) {}
	}

	@SuppressWarnings("unused")
	private static final class TwoCtorsWithNoArg {
		public TwoCtorsWithNoArg() {}
		public TwoCtorsWithNoArg(String a) {}
	}

	@SuppressWarnings("unused")
	private static final class DuplicateRequiredAutowiredCtors {
		@Autowired
		public DuplicateRequiredAutowiredCtors(String a) {}
		@Autowired
		public DuplicateRequiredAutowiredCtors(String a, int b) {}
	}

	@SuppressWarnings("unused")
	private static final class TwoCtorsWithOptionalAutowired {
		@Autowired(required = false)
		public TwoCtorsWithOptionalAutowired(String a) {}
		@Autowired(required = false)
		public TwoCtorsWithOptionalAutowired(String a, int b) {}
	}
}
