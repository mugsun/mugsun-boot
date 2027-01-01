package com.mugsun.boot.arch;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaCheckRole;
import cn.dev33.satoken.annotation.SaCheckSafe;
import cn.dev33.satoken.annotation.SaIgnore;
import com.mugsun.boot.security.EndpointSecurityPolicies;
import com.mugsun.boot.security.LoginPublicPaths;
import com.mugsun.core.mybatis.base.BaseEntity;
import com.mugsun.core.tool.api.R;
import com.mybatisflex.annotation.Table;
import com.mybatisflex.core.BaseMapper;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaConstructor;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.dromara.x.file.storage.core.FileStorageService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 只从生产字节码提取依赖、注解和调用。历史例外按精确边或端点双向比对，删除时也要收紧清单。 */
class ArchUnitArchitectureGuardTest {
	private static final String ROOT = "com.mugsun.boot";
	private static final Set<Class<? extends Annotation>> CHECKS = Set.of(
		SaCheckPermission.class, SaCheckRole.class, SaCheckLogin.class, SaCheckSafe.class);

	// 现存 CRUD、聚合查询直接注入 Mapper。每行只允许列出的依赖，迁入服务层后删除对应边。
	private static final String LEGACY_EDGES = """
		client.SysClientController client.mapper.SysClientMapper
		datasource.BizCustomerController datasource.mapper.BizCustomerMapper
		datasource.TenantDatasourceController datasource.mapper.SysTenantDatasourceMapper
		feedback.ChangelogController feedback.mapper.SysChangelogMapper
		feedback.FeedbackController feedback.mapper.SysFeedbackMapper
		form.FormController form.mapper.SysFormDataMapper form.mapper.SysFormMapper
		help.HelpController help.mapper.HelpCatalogMapper help.mapper.HelpDocMapper help.mapper.HelpPageBindingMapper
		log.controller.DataAuditController log.mapper.SysDataAuditMapper
		log.controller.SysLoginLogController log.mapper.SysLoginLogMapper
		log.controller.SysOperLogController log.mapper.SysOperLogMapper
		log.controller.SysUsualLogController log.mapper.SysUsualLogMapper
		mail.MailTemplateController mail.mapper.SysMailTemplateMapper
		message.MessageController message.mapper.SysMessageMapper message.mapper.SysMessageUserMapper
		message.MessageTemplateController message.mapper.SysMessageTemplateMapper
		monitor.controller.ApiLogController monitor.mapper.SysApiLogMapper
		monitor.controller.ErrorLogController monitor.mapper.SysErrorLogMapper
		notify.controller.SysNotifyChannelController notify.mapper.SysNotifyChannelMapper
		notify.controller.SysNotifyRecordController notify.mapper.SysNotifyRecordMapper
		notify.controller.SysNotifyTemplateController notify.mapper.SysNotifyTemplateMapper
		oauth.OAuthClientController oauth.mapper.SysOauthClientMapper
		oauth.OAuthLogController oauth.mapper.SysOauthClientMapper oauth.mapper.SysOauthLogMapper
		search.GlobalSearchController system.mapper.SysDeptMapper system.mapper.SysRoleMapper system.mapper.SysUserMapper
		serial.SerialNumberController serial.mapper.SysSerialNumberMapper serial.mapper.SysSerialNumberRecordMapper
		system.controller.FileController system.mapper.SysAttachMapper
		system.controller.MenuRouteController system.mapper.SysMenuMapper system.mapper.SysRoleMenuMapper system.mapper.SysUserRoleMapper
		system.controller.SysApiKeyController system.mapper.SysApiKeyMapper
		system.controller.SysApiKeyLogController system.mapper.SysApiKeyLogMapper system.mapper.SysApiKeyMapper
		system.controller.SysApiScopeController system.mapper.SysApiScopeMapper system.mapper.SysMenuMapper system.mapper.SysRoleApiScopeMapper system.mapper.SysRoleMapper
		system.controller.SysDataScopeController system.mapper.SysDataScopeMapper system.mapper.SysMenuMapper
		system.controller.SysDeptController system.mapper.SysDeptMapper system.mapper.SysUserMapper
		system.controller.SysDictBizController system.mapper.SysDictBizMapper
		system.controller.SysDictController system.mapper.SysDictMapper
		system.controller.SysMenuController system.mapper.SysMenuMapper system.mapper.SysRoleMenuMapper
		system.controller.SysNoticeController system.mapper.SysNoticeMapper system.mapper.SysNoticeReadMapper system.mapper.SysNoticeScopeMapper
		system.controller.SysOssController system.mapper.SysOssMapper
		system.controller.SysParamController system.mapper.SysParamMapper
		system.controller.SysPostController system.mapper.SysPostMapper system.mapper.SysUserMapper
		system.controller.SysRegionController system.mapper.SysRegionMapper
		system.controller.SysRegionController$1 system.mapper.SysRegionMapper
		system.controller.SysReportController system.mapper.SysReportMapper
		system.controller.SysRoleController system.mapper.SysMenuMapper system.mapper.SysRoleDeptMapper system.mapper.SysRoleMapper system.mapper.SysRoleMenuMapper system.mapper.SysUserRoleMapper
		system.controller.SysSmsController system.mapper.SysSmsMapper
		system.controller.SysTenantController system.mapper.SysTenantMapper
		system.controller.SysTopMenuController system.mapper.SysMenuMapper system.mapper.SysRoleMenuMapper system.mapper.SysTopMenuMapper system.mapper.SysTopMenuMenuMapper system.mapper.SysUserRoleMapper
		system.controller.SysUserController system.mapper.SysUserMapper system.mapper.SysUserRoleMapper system.mapper.SysDeptMapper system.mapper.SysPostMapper system.mapper.SysRoleMapper
		system.controller.SysUserController$1 system.mapper.SysUserMapper
		tablecolumn.TableColumnController tablecolumn.mapper.SysTableColumnMapper
		tenant.TenantPackageController tenant.mapper.SysTenantPackageMapper
		workbench.WorkbenchController workbench.mapper.SysWorkbenchShortcutMapper
		""";

	// 历史密码及发送流水只追加或归档，不使用 BaseEntity 的逻辑删除字段。
	private static final Set<String> APPEND_ONLY = Set.of(
		"security.entity.SysPasswordLog", "notify.entity.SysNotifyRecord");

	// 直接写响应流、重定向或需要协议状态码/响应头。未列出的 void 和 ResponseEntity 同样拒绝。
	private static final Set<String> SPECIAL_RESPONSES = Set.of(
		"GET /auth/avatar/raw/{id} void",
		"GET /auth/social/mock-authorize void",
		"GET /system/feedback/attachment/{id} void",
		"GET /system/file/download-stream/{id} void",
		"GET /system/gen/download void",
		"GET /system/oper-log/export void",
		"GET /system/region/export void",
		"GET /system/region/template void",
		"GET /system/richtext/image/raw/{id}/{filename} void",
		"GET /system/user/export void",
		"GET /system/user/import-template void",
		"GET /oauth2/authorize void",
		"POST /oauth2/token org.springframework.http.ResponseEntity",
		"POST /oauth2/introspect org.springframework.http.ResponseEntity",
		"POST /oauth2/revoke org.springframework.http.ResponseEntity",
		"POST /csp-report org.springframework.http.ResponseEntity",
		"GET /crypto/bootstrap org.springframework.http.ResponseEntity",
		"GET /system/report/export org.springframework.http.ResponseEntity");

	private static final JavaClasses PRODUCTION = new ClassFileImporter()
		.withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
		.withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_JARS)
		.importPackages(ROOT);

	private static final DescribedPredicate<JavaClass> CONTROLLERS = describe("控制器",
		type -> type.isMetaAnnotatedWith(RestController.class) || inPackage(type, "controller"));
	private static final DescribedPredicate<JavaClass> MAPPERS = describe("Mapper",
		type -> inPackage(type, "mapper") || type.isAssignableTo(BaseMapper.class));
	private static final DescribedPredicate<JavaClass> SERVICES = describe("服务",
		type -> inPackage(type, "service") || type.isMetaAnnotatedWith(Service.class));
	private static final DescribedPredicate<JavaClass> MULTI_CONSTRUCTOR_BEANS = describe("多构造器 Spring Bean",
		type -> type.isMetaAnnotatedWith(Component.class) && type.getConstructors().size() > 1);

	private static String name(JavaClass type) {
		String name = type.getName();
		return name.startsWith(ROOT + ".") ? name.substring(ROOT.length() + 1) : name;
	}

	private static boolean inPackage(JavaClass type, String segment) {
		return ("." + type.getPackageName() + ".").contains("." + segment + ".");
	}

	/** check 拒绝新增例外，finish 拒绝已失效的例外。每次检查独立记录匹配结果。 */
	private abstract static class ExactExceptions<T> extends ArchCondition<T> {
		private final Set<String> allowed;
		private final Set<String> remaining = new HashSet<>();

		ExactExceptions(String description, Set<String> allowed) {
			super(description);
			this.allowed = allowed;
		}

		@Override
		public void init(Collection<T> items) {
			remaining.clear();
			remaining.addAll(allowed);
		}

		void exception(T item, String key, ConditionEvents events) {
			if (!allowed.contains(key)) {
				events.add(SimpleConditionEvent.violated(item, key));
			}
			remaining.remove(key);
		}

		@Override
		public void finish(ConditionEvents events) {
			remaining.forEach(key -> events.add(SimpleConditionEvent.violated(key, "删除失效的例外 " + key)));
		}
	}

	private static ArchRule controllerRule(Set<String> allowed) {
		return classes().that(CONTROLLERS).should(new ExactExceptions<JavaClass>("不直接依赖 Mapper", allowed) {
			@Override
			public void check(JavaClass type, ConditionEvents events) {
				type.getDirectDependenciesFromSelf().stream().map(Dependency::getTargetClass)
					.filter(MAPPERS).distinct()
					.forEach(target -> exception(type, name(type) + " -> " + name(target), events));
			}
		});
	}

	private static final ArchRule MAPPER_RULE = noClasses().that(MAPPERS)
		.should().dependOnClassesThat(CONTROLLERS.or(SERVICES));

	private static boolean injected(JavaConstructor constructor) {
		return constructor.isAnnotatedWith(Autowired.class) || constructor.isAnnotatedWith("jakarta.inject.Inject")
			|| constructor.isAnnotatedWith("javax.inject.Inject");
	}

	// 核心模块多构造器 Bean 中，仅 BlindIndexService 没有 @Autowired，Spring 使用其无参构造器。
	private static final ArchRule CONSTRUCTOR_RULE = classes().that(MULTI_CONSTRUCTOR_BEANS)
		.should(new ArchCondition<JavaClass>("提供无参构造器或标注注入构造器") {
			@Override
			public void check(JavaClass type, ConditionEvents events) {
				long required = type.getConstructors().stream()
					.flatMap(c -> c.tryGetAnnotationOfType(Autowired.class).stream())
					.filter(Autowired::required).count();
				if (required > 1) {
					events.add(SimpleConditionEvent.violated(type, type.getName() + " 多个必选 @Autowired 构造器"));
				}
				if (type.getConstructors().stream().noneMatch(c -> c.getRawParameterTypes().isEmpty() || injected(c))) {
					events.add(SimpleConditionEvent.violated(type, type.getName() + " 缺少无参或注入构造器"));
				}
			}
		});

	private static ArchRule entityRule(Set<String> allowed) {
		return classes().that().areAnnotatedWith(Table.class)
			.should(new ExactExceptions<JavaClass>("继承 BaseEntity", allowed) {
				@Override
				public void check(JavaClass type, ConditionEvents events) {
					if (!type.isAssignableTo(BaseEntity.class)) {
						exception(type, name(type), events);
					}
				}
			});
	}

	private static Optional<Transactional> transaction(JavaMethod method) {
		return method.tryGetAnnotationOfType(Transactional.class)
			.or(() -> method.getOwner().tryGetAnnotationOfType(Transactional.class));
	}

	private static boolean outsideTransaction(Transactional tx) {
		return tx.propagation() == Propagation.NOT_SUPPORTED || tx.propagation() == Propagation.NEVER;
	}

	private static boolean transactional(JavaMethod method) {
		return transaction(method).filter(tx -> !outsideTransaction(tx)).isPresent();
	}

	private static final Set<String> HTTP_CLIENTS = Set.of("java.net.http.HttpClient", "java.net.http.HttpRequest",
		"org.springframework.web.client.RestTemplate", "okhttp3.OkHttpClient",
		"cn.hutool.http.HttpRequest", "cn.hutool.http.HttpUtil");
	private static final Set<String> STORAGE_IO = Set.of("upload", "download", "delete", "exists",
		"bytes", "file", "inputStream", "outputStream", "save", "load", "deleteBlock");

	private static boolean remote(JavaAccess<?> access) {
		JavaClass target = access.getTargetOwner();
		String owner = target.getName();
		if (HTTP_CLIENTS.contains(owner) || owner.startsWith("org.springframework.web.client.RestClient")) {
			return true;
		}
		boolean storage = owner.startsWith("org.dromara.x.file.storage.core.")
			|| (owner.startsWith(ROOT + ".") && target.getSimpleName().contains("Storage"));
		return storage && STORAGE_IO.contains(access.getTarget().getName());
	}

	private static final int MAX_DEPTH = 8;
	private static final int MAX_METHODS = 64;
	private record Step(JavaMethod method, int depth) {}

	// ArchUnit 将 lambda 内的调用归到外层方法。按签名解析同类与跨类调用，方法引用也走相同路径。
	// 广度优先保留最短路径，按目标签名排序使达到上限时的检查范围稳定，不猜测接口的运行时实现。
	private static final ArchRule TRANSACTION_RULE = methods()
		.that(describe("事务方法", ArchUnitArchitectureGuardTest::transactional))
		.should(new ArchCondition<JavaMethod>("不在事务中执行远程 I/O") {
			@Override
			public void check(JavaMethod entry, ConditionEvents events) {
				Queue<Step> pending = new ArrayDeque<>();
				Set<JavaMethod> visited = new HashSet<>();
				pending.add(new Step(entry, 0));
				visited.add(entry);
				while (!pending.isEmpty()) {
					Step step = pending.remove();
					JavaMethod current = step.method();
					var accesses = Stream.concat(current.getMethodCallsFromSelf().stream(),
						current.getMethodReferencesFromSelf().stream())
						.sorted(Comparator.comparing(a -> a.getTarget().getFullName())).toList();
					for (var access : accesses) {
						JavaMethod callee = null;
						if (access.getTargetOwner().getName().startsWith(ROOT + ".")) {
							callee = access.getTarget().resolveMember().filter(JavaMethod.class::isInstance)
								.map(JavaMethod.class::cast).filter(m -> m.getOwner().getName().startsWith(ROOT + "."))
								.orElse(null);
						}
						// 同类自调用不经过 Spring 代理，仍处于当前事务。逐跳比较调用双方。
						if (callee != null && !callee.getOwner().equals(current.getOwner()) && transaction(callee)
							.filter(ArchUnitArchitectureGuardTest::outsideTransaction).isPresent()) {
							continue;
						}
						if (remote(access)) {
							events.add(SimpleConditionEvent.violated(entry, entry.getFullName() + " -> " + access.getDescription()));
						}
						else if (callee != null && step.depth() < MAX_DEPTH
							&& visited.size() < MAX_METHODS && visited.add(callee)) {
							pending.add(new Step(callee, step.depth() + 1));
						}
					}
				}
			}
		});

	private static boolean annotated(AnnotatedElement element, Class<? extends Annotation> annotation) {
		return AnnotatedElementUtils.findMergedAnnotation(element, annotation) != null;
	}

	private static ArchRule endpointRule(Set<String> allowed) {
		return classes().that().areMetaAnnotatedWith(RestController.class)
			.should(new ExactExceptions<JavaClass>("校验访问权限并返回 R", allowed) {
				@Override
				public void check(JavaClass type, ConditionEvents events) {
					Class<?> controller = type.reflect();
					RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
					// 与 Spring MVC 一样以具体控制器为入口，合并接口、父类和覆写方法上的映射。
					var mappings = MethodIntrospector.selectMethods(controller,
						(MethodIntrospector.MetadataLookup<RequestMapping>) method ->
							AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class));
					mappings.forEach((method, mapping) -> {
						boolean ignored = annotated(controller, SaIgnore.class) || annotated(method, SaIgnore.class);
						boolean checked = CHECKS.stream().anyMatch(a -> annotated(controller, a) || annotated(method, a));
						for (Route route : routes(base, mapping)) {
							if (!route.isPublic() && (ignored || !checked)) {
								events.add(SimpleConditionEvent.violated(method, "端点缺少有效认证 " + route.key()));
							}
							if (method.getReturnType() != R.class) {
								exception(type, route.key() + " " + method.getReturnType().getName(), events);
							}
						}
					});
				}
			});
	}

	private record Route(String verb, String path) {
		String key() {
			return verb + " " + path;
		}

		boolean isPublic() {
			return LoginPublicPaths.isPublic(path, true)
				&& (!EndpointSecurityPolicies.covers(path) || EndpointSecurityPolicies.isPublic(verb, path));
		}
	}

	// Spring 合并别名和派生映射，逐一校验类路径、方法路径、HTTP 动词的笛卡尔积。
	private static List<Route> routes(RequestMapping base, RequestMapping mapping) {
		var verbs = mapping.method().length == 0 && base != null ? base.method() : mapping.method();
		List<Route> routes = new ArrayList<>();
		for (String prefix : paths(base)) {
			for (String suffix : paths(mapping)) {
				String path = ("/" + prefix + "/" + suffix).replaceAll("/+", "/").replaceFirst("(?<=.)/$", "");
				for (String verb : verbs.length == 0 ? List.of("*") : Arrays.stream(verbs).map(Enum::name).toList()) {
					routes.add(new Route(verb, path));
				}
			}
		}
		return routes;
	}

	private static List<String> paths(RequestMapping mapping) {
		return mapping == null || mapping.path().length == 0 ? List.of("") : Arrays.asList(mapping.path());
	}

	@Test
	void productionControllersOnlyUseExistingMapperEdges() {
		assertThat(PRODUCTION.contain(ArchUnitArchitectureGuardTest.class)).isFalse();
		Set<String> expected = LEGACY_EDGES.lines().flatMap(line -> {
			String[] names = line.split(" ");
			return Arrays.stream(names, 1, names.length).map(target -> names[0] + " -> " + target);
		}).collect(Collectors.toSet());
		controllerRule(expected).check(PRODUCTION);
	}


	@Test
	void productionMappersAvoidControllersAndServices() {
		MAPPER_RULE.check(PRODUCTION);
	}

	@Test
	void productionBeanConstructorsAreUnambiguous() {
		CONSTRUCTOR_RULE.check(PRODUCTION);
	}

	@Test
	void productionTransactionsAvoidRemoteIo() {
		TRANSACTION_RULE.check(PRODUCTION);
	}

	@Test
	void productionEntitiesExtendBaseEntityExceptAppendOnlyRecords() {
		entityRule(APPEND_ONLY).check(PRODUCTION);
	}

	@Test
	void productionEndpointsCheckAccessAndReturnR() {
		endpointRule(SPECIAL_RESPONSES).check(PRODUCTION);
	}

	private static JavaClasses fixtures(Class<?>... types) {
		return new ClassFileImporter().importClasses(types);
	}

	@Test
	void rejectsMultipleRequiredAutowiredConstructors() {
		JavaClasses bad = fixtures(DuplicateInjection.class);
		assertThatThrownBy(() -> CONSTRUCTOR_RULE.check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("DuplicateInjection").hasMessageContaining("多个必选 @Autowired");
	}

	@Test
	void acceptsOptionalAutowiredCandidates() {
		CONSTRUCTOR_RULE.check(fixtures(OptionalInjection.class));
	}

	@Test
	void rejectsRemoteDelegateAcrossClasses() {
		JavaClasses bad = fixtures(BadTxCaller.class, BadRemoteDelegate.class);
		assertThatThrownBy(() -> TRANSACTION_RULE.check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("BadTxCaller.run").hasMessageContaining("BadRemoteDelegate.store")
			.hasMessageContaining("FileStorageService.exists");
	}

	@Test
	void selfInvocationCannotSuspendAnActiveTransaction() {
		JavaClasses bad = fixtures(SelfInvokingTx.class);
		assertThatThrownBy(() -> TRANSACTION_RULE.check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("SelfInvokingTx.outer(").hasMessageContaining("FileStorageService.exists")
			.hasMessageContaining("SelfInvokingTx.outerNever(").hasMessageContaining("FileStorageService.delete");
	}

	@Test
	void stopsBeforeNonTransactionalDelegates() {
		TRANSACTION_RULE.check(fixtures(GoodTxCaller.class, NotSupportedRemoteDelegate.class));
	}

	@Test
	void rejectsInheritedMappingWithoutAuthAndEnvelope() {
		JavaClasses bad = fixtures(InheritedController.class, InheritedApi.class);
		assertThatThrownBy(() -> endpointRule(Set.of()).check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("端点缺少有效认证 GET /v1-inherited")
			.hasMessageContaining("GET /v1-inherited java.lang.String");
	}

	@Test
	void acceptsInheritedMappingWithInheritedAuthentication() {
		endpointRule(Set.of()).check(fixtures(CheckedController.class, CheckedBase.class, CheckedApi.class));
	}

	@Test
	void inspectsSuperclassMappingsAndInterfaceIgnoreWithClassPrefixes() {
		JavaClasses bad = fixtures(BaseController.class, BaseApi.class, IgnoredController.class, IgnoredApi.class);
		assertThatThrownBy(() -> endpointRule(Set.of()).check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("端点缺少有效认证 GET /s2/k1")
			.hasMessageContaining("GET /s2/k1 java.lang.String")
			.hasMessageContaining("端点缺少有效认证 GET /s3/k2");
	}

	@Test
	void rejectsNewControllerMapperDependency() {
		JavaClasses bad = fixtures(BadController.class, BadMapper.class);
		assertThatThrownBy(() -> controllerRule(Set.of()).check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("$BadController -> ").hasMessageContaining("$BadMapper");
	}

	@Test
	void acceptsControllerDependingOnService() {
		controllerRule(Set.of()).check(fixtures(GoodController.class, GoodBean.class));
	}

	@Test
	void rejectsMapperDependingOnControllerOrService() {
		JavaClasses bad = fixtures(BadMapper.class, BadController.class, BadBean.class);
		assertThatThrownBy(() -> MAPPER_RULE.check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("BadController").hasMessageContaining("BadBean");
	}

	@Test
	void acceptsIndependentMapper() {
		MAPPER_RULE.check(fixtures(GoodMapper.class));
	}

	@Test
	void rejectsAmbiguousConstructors() {
		JavaClasses bad = fixtures(BadBean.class);
		assertThatThrownBy(() -> CONSTRUCTOR_RULE.check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("BadBean");
	}

	@Test
	void acceptsInjectedConstructor() {
		CONSTRUCTOR_RULE.check(fixtures(GoodBean.class));
	}

	@Test
	void rejectsDirectStorageAndHttpCalls() {
		JavaClasses bad = fixtures(BadIo.class);
		assertThatThrownBy(() -> TRANSACTION_RULE.check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("FileStorageService.exists").hasMessageContaining("HttpClient.sendAsync");
	}

	@Test
	void rejectsStorageThroughPrivateHelpersLambdasAndMethodReferences() {
		JavaClasses bad = fixtures(IndirectIo.class);
		assertThatThrownBy(() -> TRANSACTION_RULE.check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("IndirectIo.viaHelper(").hasMessageContaining("IndirectIo.viaLambda(")
			.hasMessageContaining("IndirectIo.viaReference(").hasMessageContaining("FileStorageService.exists");
	}

	@Test
	void acceptsTransactionOverridesAndUnrelatedNames() {
		TRANSACTION_RULE.check(fixtures(GoodIo.class, Local.HttpClient.class));
	}

	@Test
	void rejectsUnbasedTable() {
		// 局部类不触发 MyBatis-Flex 对成员类生成同名包下的 TableDef。
		@Table("t1") class BadEntity {}
		JavaClasses bad = fixtures(BadEntity.class);
		assertThatThrownBy(() -> entityRule(Set.of()).check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("BadEntity");
	}

	@Test
	void acceptsBaseEntity() {
		@Table("t2") class GoodEntity extends BaseEntity {}
		entityRule(Set.of()).check(fixtures(GoodEntity.class));
	}

	@Test
	void rejectsMissingAuthUnsafeIgnoreWrongVerbAndWrongReturn() {
		JavaClasses bad = fixtures(BadController.class);
		assertThatThrownBy(() -> endpointRule(Set.of()).check(bad)).isInstanceOf(AssertionError.class)
			.hasMessageContaining("端点缺少有效认证 GET /v1a").hasMessageContaining("POST /v1b")
			.hasMessageContaining("GET /auth/login").hasMessageContaining("GET /v1a java.lang.String");
	}

	@Test
	void acceptsCheckedAndExplicitlyPublicEndpoints() {
		endpointRule(Set.of()).check(fixtures(GoodController.class));
	}

	@Test
	void rejectsStaleExceptionsEvenWhenEverythingElsePasses() {
		@Table("t2") class Based extends BaseEntity {}
		JavaClasses good = fixtures(GoodController.class, Based.class);
		Set<String> stale = Set.of("v1");
		for (ArchRule rule : List.of(controllerRule(stale), entityRule(stale), endpointRule(stale))) {
			assertThatThrownBy(() -> rule.check(good)).isInstanceOf(AssertionError.class)
				.hasMessageContaining("删除失效的例外 v1");
		}
	}

	// 非静态内部类不参与应用组件扫描。只导入字节码，永不实例化或发起请求。
	@Service
	abstract class DuplicateInjection {
		@Autowired DuplicateInjection(int i) {}
		@Autowired(required = true) DuplicateInjection(String s) {}
	}

	@Service
	abstract class OptionalInjection {
		@Autowired(required = false) OptionalInjection(int i) {}
		@Autowired(required = false) OptionalInjection(String s) {}
	}

	interface InheritedApi {
		@GetMapping("/v1-inherited") String read();
	}

	@RestController
	class InheritedController implements InheritedApi {
		@Override public String read() { return "v1"; }
	}

	@RequestMapping("/s1")
	interface CheckedApi {
		@SaCheckLogin @GetMapping("/s1") R<Void> read();
	}

	abstract static class CheckedBase implements CheckedApi {
		@Override public R<Void> read() { return null; }
		@SaCheckLogin @GetMapping("/s2") public R<Void> second() { return null; }
	}

	@RestController
	class CheckedController extends CheckedBase {}

	static class SelfInvokingTx {
		FileStorageService storage;

		@Transactional
		public void outer() { inner(); }

		@Transactional(propagation = Propagation.NOT_SUPPORTED)
		public void inner() { storage.exists("v1"); }

		@Transactional
		public void outerNever() { innerNever(); }

		@Transactional(propagation = Propagation.NEVER)
		public void innerNever() { storage.delete("v1"); }
	}

	static class BadTxCaller {
		@Transactional
		void run(BadRemoteDelegate delegate, FileStorageService storage) { delegate.store(storage); }
	}

	static class BadRemoteDelegate {
		void store(FileStorageService storage) { storage.exists("v1"); }
	}

	static class GoodTxCaller {
		@Transactional
		void run(NotSupportedRemoteDelegate delegate, FileStorageService storage) {
			delegate.store(storage);
			delegate.load(storage);
		}
	}

	static class NotSupportedRemoteDelegate {
		@Transactional(propagation = Propagation.NOT_SUPPORTED)
		public void store(FileStorageService storage) { storage.exists("v1"); }

		@Transactional(propagation = Propagation.NEVER)
		public void load(FileStorageService storage) { storage.exists("v1"); }
	}

	@RequestMapping("/s2")
	abstract static class BaseApi {
		@GetMapping("/k1") public String read() { return "v1"; }
	}

	@RestController
	class BaseController extends BaseApi {}

	@RequestMapping("/s3")
	interface IgnoredApi {
		@SaIgnore @GetMapping("/k2") R<Void> read();
	}

	@RestController
	@SaCheckLogin
	class IgnoredController implements IgnoredApi {
		@Override public R<Void> read() { return null; }
	}

	@RestController
	abstract class BadController {
		BadMapper mapper;
		@GetMapping(path = "/v1a") abstract String missing();
		@SaIgnore @PostMapping("/v1b") abstract R<Void> bypass();
		@GetMapping("/auth/login") abstract R<Void> wrongVerb();
	}

	interface BadMapper extends BaseMapper<String> {
		BadController controller();
		BadBean bean();
	}

	@Service
	abstract class BadBean {
		BadBean(int i) {}
		BadBean(String s) {}
	}

	@Transactional
	static class BadIo {
		void store(FileStorageService storage) {
			storage.exists("v1");
		}

		@Transactional
		void run(HttpClient client, HttpRequest request) {
			client.sendAsync(request, java.net.http.HttpResponse.BodyHandlers.discarding());
		}
	}

	static class IndirectIo {
		@Transactional
		void viaHelper(FileStorageService storage) {
			check(storage);
		}

		private void check(FileStorageService storage) {
			storage.exists("v1");
		}

		@Transactional
		void viaLambda(FileStorageService storage) {
			Runnable task = () -> storage.delete("v1");
			task.run();
		}

		@Transactional
		void viaReference(FileStorageService storage) {
			java.util.function.Consumer<FileStorageService> task = this::check;
			task.accept(storage);
		}
	}

	static class Local {
		static class HttpClient {
			void send() {}
		}
	}

	@RestController
	@RequestMapping("/auth")
	abstract class GoodController {
		GoodBean bean;
		@SaCheckLogin @GetMapping("/v1a") abstract R<Void> guarded();
		@PostMapping("/login") abstract R<Void> login();
	}

	interface GoodMapper extends BaseMapper<String> {}

	@Service
	abstract class GoodBean {
		GoodBean(int i) {}
		@Autowired GoodBean(GoodMapper mapper) {}
	}

	@Transactional
	static class GoodIo {
		void local(Local.HttpClient client) {
			if (client != null) {
				client.send();
				local(null);
			}
		}

		@Transactional(propagation = Propagation.NOT_SUPPORTED)
		void outside(FileStorageService storage) { storage.exists("v1"); }
		@Transactional(propagation = Propagation.NEVER)
		void never(FileStorageService storage) { storage.delete("v1"); }
	}
}
