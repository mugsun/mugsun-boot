package com.mugsun.boot.arch;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaCheckRole;
import cn.dev33.satoken.annotation.SaIgnore;
import com.mugsun.boot.security.EndpointSecurityPolicies;
import com.mugsun.boot.security.EndpointSecurityPolicies.Access;
import com.mugsun.boot.security.LoginPublicPaths;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.IOException;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 复用 MVC 自身的组合映射解析，包含无后缀控制器、方法级绝对路径、路径数组和继承方法。 */
public class EndpointSecurityPolicyAuditTest {

	private static final class Mappings extends RequestMappingHandlerMapping {
		RequestMappingInfo mapping(Method method, Class<?> type) {
			return getMappingForMethod(method, type);
		}
	}

	@Test
	void everyHandlerHasAnExplicitPolicy() throws Exception {
		assertThat(auditControllers()).contains("/auth/info", "/app/auth/me", "/system/user/page");
	}

	/** server 在包含可选模块的应用类路径上再次运行。直接扫描元数据，不依赖运行时开关或 Bean 条件。 */
	public static Set<String> auditControllers() throws IOException, ClassNotFoundException {
		var resolver = new PathMatchingResourcePatternResolver();
		var metadata = new CachingMetadataReaderFactory(resolver);
		var mappings = new Mappings();
		Set<String> seen = new HashSet<>();
		var errors = new ArrayList<String>();
		for (var resource : resolver.getResources("classpath*:com/mugsun/boot/**/*.class")) {
			var info = metadata.getMetadataReader(resource).getAnnotationMetadata();
			if (!info.isAnnotated(RestController.class.getName())) {
				continue;
			}
			Class<?> type = Class.forName(info.getClassName(), false, EndpointSecurityPolicyAuditTest.class.getClassLoader());
			// 排除同一测试包中的 MVC 探针（独立版本策略），生产模块均在各自的主输出目录或 jar。
			if (type.getProtectionDomain().getCodeSource()
					.equals(EndpointSecurityPolicyAuditTest.class.getProtectionDomain().getCodeSource())) {
				continue;
			}
			var methods = MethodIntrospector.selectMethods(type,
				(MethodIntrospector.MetadataLookup<RequestMappingInfo>) method -> mappings.mapping(method, type));
			methods.forEach((handler, mapping) -> {
				for (String path : mapping.getPatternValues()) {
					if (!EndpointSecurityPolicies.covers(path)) {
						continue;
					}
					seen.add(path);
					var verbs = mapping.getMethodsCondition().getMethods();
					if (verbs.isEmpty()) {
						errors.add(handler + " 未限定 HTTP 方法 " + path);
					}
					for (RequestMethod verb : verbs) {
						if (!classified(type, handler, verb.name(), path)) {
							errors.add(type.getName() + "#" + handler.getName() + " " + verb + " " + path);
						}
					}
				}
			});
		}
		assertThat(errors).as("端点缺少明确认证或租户策略，或与实际登录白名单冲突").isEmpty();
		return seen;
	}

	private static boolean classified(Class<?> type, Method handler, String verb, String path) {
		var policy = EndpointSecurityPolicies.declared(verb, path);
		if (policy == null || LoginPublicPaths.isPublic(path) != (policy.access() != Access.SESSION)
				|| EndpointSecurityPolicies.requiresTenant(verb, path) != (policy.access() != Access.PUBLIC)) {
			return false;
		}
		boolean ignored = AnnotatedElementUtils.hasAnnotation(type, SaIgnore.class)
			|| AnnotatedElementUtils.hasAnnotation(handler, SaIgnore.class);
		if (policy.access() == Access.SESSION) {
			return !ignored && (authenticated(type) || authenticated(handler));
		}
		return ignored || (!authenticated(type) && !authenticated(handler));
	}

	private static boolean authenticated(AnnotatedElement element) {
		return AnnotatedElementUtils.hasAnnotation(element, SaCheckLogin.class)
			|| AnnotatedElementUtils.hasAnnotation(element, SaCheckPermission.class)
			|| AnnotatedElementUtils.hasAnnotation(element, SaCheckRole.class);
	}

	@Test
	void denyUnregisteredHandlersAndUnreviewedPublicMethods() throws Exception {
		var method = getClass().getDeclaredMethod("everyHandlerHasAnExplicitPolicy");
		for (String path : Set.of("/auth/captcha/new", "/app/auth/new", "/system/new/select", "/system/user/new")) {
			assertThat(classified(getClass(), method, "GET", path)).as(path).isFalse();
		}
		assertThat(EndpointSecurityPolicies.isPublic("GET", "/auth/login")).isFalse();
		assertThat(EndpointSecurityPolicies.requiresTenant("GET", "/auth/login")).isTrue();
		assertThat(EndpointSecurityPolicies.isPublic("POST", "/app/auth/login")).isTrue();
	}
}
