package com.mugsun.boot.security;

import com.mugsun.boot.app.AppSliderCaptchaService;
import com.mugsun.boot.captcha.CaptchaGate;
import com.mugsun.boot.common.sms.SmsGateway;
import com.mugsun.boot.tenant.TenantPackageModules;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 登录、租户及验证码裁决共用同一份端点清单。未知路径或不匹配的 HTTP 方法默认要求登录和租户。 */
public final class EndpointSecurityPolicies {

	public static final List<String> GUARDED_PATHS = List.of("/auth/**", "/app/**", "/system/**");

	public enum Access {
		PUBLIC, SESSION, PUBLIC_WITH_TENANT_IF_LOGGED_IN
	}

	public record Policy(String method, Access access, String captchaScene) {
		boolean accepts(String verb) {
			return verb == null || method.equalsIgnoreCase(verb) || ("GET".equals(method) && HttpMethodClassifier.isReadMethod(verb));
		}
	}

	/** 经安全评审确认的 /system 豁免前缀（个人域/富文本上传/顶栏检索或控制器内自行校验平台超管） */
	private static final Set<String> REVIEWED_UNREGULATED_SYSTEM_PREFIXES = Set.of(
		"/system/workbench",       // 个人工作台（已在 SHARED_PREFIXES 豁免）
		"/system/richtext/image",  // 富文本图片上传（按公告/帮助/更新日志权限码控制）
		"/system/search",          // 顶栏全局搜索（按当前会话租户与权限过滤）
		"/system/table-column",    // 当前用户个人表格列偏好
		"/system/api-scope",       // 接口权限规则（控制器内校验平台超管）
		"/system/data-scope",      // 数据权限规则（控制器内校验平台超管）
		"/system/rule"             // 规则编排（控制器内校验平台超管）
	);

	private static final Map<String, Policy> POLICIES = policies();
	private record PublicTemplate(String prefix, PathPattern pattern, Policy policy) {
		private PublicTemplate(String template, Policy policy) {
			this(template.substring(0, template.indexOf('{')), PathPatternParser.defaultInstance.parse(template), policy);
		}
	}

	private static final List<PublicTemplate> PUBLIC_TEMPLATES = POLICIES.entrySet().stream()
		.filter(e -> e.getValue().access() != Access.SESSION && e.getKey().contains("{"))
		.map(e -> new PublicTemplate(e.getKey(), e.getValue())).toList();

	private EndpointSecurityPolicies() {
	}

	private static Map<String, Policy> policies() {
		Map<String, Policy> routes = new HashMap<>();
		Policy openGet = new Policy("GET", Access.PUBLIC, null);
		Policy openPost = new Policy("POST", Access.PUBLIC, null);
		Policy get = new Policy("GET", Access.SESSION, null);
		Policy post = new Policy("POST", Access.SESSION, null);
		for (String base : List.of("/auth", "/app/auth")) {
			boolean app = base.equals("/app/auth");
			add(routes, openGet, base + "/sm2-public-key");
			add(routes, openPost, base + "/two-factor", base + "/sms-login", base + "/refresh", base + "/logout");
			add(routes, challenge(app ? AppSliderCaptchaService.SCENE_LOGIN : CaptchaGate.SCENE_LOGIN), base + "/login");
			add(routes, challenge(app ? AppSliderCaptchaService.SCENE_SMS : CaptchaGate.SCENE_SMS), base + "/sms-code");
			add(routes, post, base + "/account/delete");
		}
		add(routes, openGet, "/auth/captcha/config", "/app/captcha/generate", "/auth/avatar/raw/{id}",
			"/auth/social/sources", "/auth/social/render/{source}", "/auth/social/mock-authorize");
		add(routes, openPost, "/auth/captcha/challenge", "/auth/captcha/verify", "/app/captcha/check",
			"/auth/forget-reset", "/auth/social/login", "/app/auth/wechat-miniapp");
		add(routes, challenge(CaptchaGate.SCENE_REGISTER), "/auth/register");
		add(routes, challenge(CaptchaGate.SCENE_FORGET), "/auth/forget-code");
		add(routes, get, "/auth/info", "/auth/social/bind-render/{source}", "/auth/2fa/totp/status",
			"/app/auth/me", "/app/home", "/app/todos", "/app/todos/{taskId}", "/app/inbox/notices",
			"/app/inbox/notices/{id}", "/app/inbox/messages", "/app/inbox/messages/{id}");
		add(routes, post, "/auth/update-info", "/auth/update-avatar", "/auth/update-password", "/auth/avatar/upload",
			"/auth/ws-ticket", "/auth/social/bind", "/auth/switch-tenant/{tenantId}", "/auth/switch-tenant/reset",
			"/auth/2fa/totp/setup", "/auth/2fa/totp/confirm", "/auth/2fa/totp/disable",
			"/app/todos/{taskId}/handle", "/app/inbox/notices/{id}/read", "/app/inbox/messages/{messageId}/read");
		add(routes, new Policy("DELETE", Access.SESSION, null), "/auth/social/unbind/{source}");
		add(routes, new Policy("GET", Access.PUBLIC_WITH_TENANT_IF_LOGGED_IN, null),
			"/system/richtext/image/raw/{id}/{filename}");
		return Map.copyOf(routes);
	}

	private static Policy challenge(String scene) {
		return new Policy("POST", Access.PUBLIC, scene);
	}

	private static void add(Map<String, Policy> routes, Policy policy, String... paths) {
		for (String path : paths) {
			if (routes.putIfAbsent(path, policy) != null) {
				throw new IllegalStateException("重复端点策略：" + path);
			}
		}
	}

	public static boolean covers(String path) {
		return path.startsWith("/auth/") || path.startsWith("/app/") || path.startsWith("/system/")
			|| path.equals("/auth") || path.equals("/app") || path.equals("/system");
	}

	public static boolean isSystemClassified(String path) {
		return TenantPackageModules.isClassified(path) || REVIEWED_UNREGULATED_SYSTEM_PREFIXES.stream()
			.anyMatch(prefix -> path.equals(prefix) || path.startsWith(prefix + "/"));
	}

	/** CI 使用精确的路由模板，禁止未知子路径继承公开权限。 */
	public static Policy declared(String verb, String template) {
		Policy policy = POLICIES.get(template);
		if (policy != null) {
			return policy.accepts(verb) ? policy : null;
		}
		if (template.startsWith("/system/") && isSystemClassified(template)) {
			return new Policy(verb, Access.SESSION, null);
		}
		return null;
	}

	private static Access access(String verb, String path) {
		path = RequestPathPolicy.normalize(path);
		if (path == null) {
			return Access.SESSION;
		}
		Policy policy = POLICIES.get(path);
		if (policy == null) {
			for (PublicTemplate template : PUBLIC_TEMPLATES) {
				if (path.startsWith(template.prefix()) && template.pattern().matches(PathContainer.parsePath(path))) {
					policy = template.policy();
					break;
				}
			}
		}
		return policy != null && policy.accepts(verb) ? policy.access() : Access.SESSION;
	}

	public static boolean isPublic(String verb, String path) {
		return access(verb, path) != Access.SESSION;
	}

	public static boolean requiresTenant(String verb, String path) {
		return access(verb, path) != Access.PUBLIC;
	}

	public static String captchaScene(String path) {
		Policy policy = POLICIES.get(path);
		if (policy == null || policy.captchaScene() == null) {
			throw new IllegalArgumentException("未定义验证码场景：" + path);
		}
		return policy.captchaScene();
	}

	/** 注销短信在公开发码入口内另行校验当前登录账号，不能走匿名登录发码。 */
	public static boolean isCancelSms(Map<String, String> body) {
		String purpose = body == null ? null : body.get("purpose");
		if (purpose == null || purpose.isBlank()) {
			return false;
		}
		return switch (purpose.trim().toLowerCase(Locale.ROOT)) {
			case SmsGateway.PURPOSE_LOGIN -> false;
			case SmsGateway.PURPOSE_CANCEL -> true;
			default -> throw new ServiceException("不支持的短信验证码用途");
		};
	}
}
