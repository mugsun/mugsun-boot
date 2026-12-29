package com.mugsun.boot.security;

import java.util.List;
import java.util.Set;

/**
 * 全局登录白名单：未列于此的入口默认要求 Sa-Token 登录。
 * <p>与 {@link LoginAuthInterceptor}、{@link com.mugsun.boot.LoginEntryGuardApiTest} 共用同一数据源；
 * 变更公开入口时只改本类（或同步补测）。路径比较前由拦截器经
 * {@code UrlPathHelper.getLookupPathForRequest} 归一（与 Actuator 一致）。
 * <p>生产判定（{@code DeployProfiles.isProduction}）下文档路径动态剔除：{@link #isPublic(String, boolean)} 为 true 时
 * {@code /v3/api-docs}、{@code /swagger-ui} 前缀与 {@code /doc.html}、{@code /swagger-ui.html} 入口不再公开，
 * 即使误开 springdoc 也要登录后才能看（{@code ProdHardeningGuard} 负责拒绝在生产开启文档本身，双保险）。
 */
public final class LoginPublicPaths {

	private LoginPublicPaths() {
	}

	/**
	 * 精确公开路径（已去尾斜杠）。含登录前认证流、OAuth2 令牌口、探活与文档入口等。
	 */
	public static final Set<String> EXACT = Set.of(
		"/ping",
		"/csp-report",
		"/favicon.ico",
		"/error",
		"/doc.html",
		"/swagger-ui.html",
		// Web 登录前
		"/auth/sm2-public-key",
		"/auth/login",
		"/auth/two-factor",
		"/auth/register",
		"/auth/forget-code",
		"/auth/forget-reset",
		"/auth/sms-code",
		"/auth/sms-login",
		"/auth/social/sources",
		"/auth/social/mock-authorize",
		"/auth/social/login",
		"/auth/logout",
		// 刷新换发（靠 refreshToken 自身鉴权，无 access 会话时调用）
		"/auth/refresh",
		// App 登录前（logout/me/account/delete 仍需登录，不在此列）
		"/app/auth/sm2-public-key",
		"/app/auth/login",
		"/app/auth/sms-code",
		"/app/auth/sms-login",
		"/app/auth/wechat-miniapp",
		"/app/auth/two-factor",
		"/app/auth/refresh",
		// OAuth2 协议口（authorize/info·confirm 需登录）
		"/oauth2/token",
		"/oauth2/introspect",
		"/oauth2/revoke",
		"/oauth2/authorize",
		// 鉴权双向 MCP Server（由 McpAuthFilter 独立校验 SysApiKey / OAuth2 Bearer + ai:mcp:invoke scope + 租户隔离）
		"/api/mcp"
	);

	/**
	 * 前缀公开：path 等于前缀或 {@code 前缀 + "/"} 起头（段感知，不误伤 {@code /openx}）。
	 * <ul>
	 *   <li>{@code /open}：开放 API，由 {@code OpenApiInterceptor} 校验令牌/签名</li>
	 *   <li>{@code /v1}：AI OpenAPI，Bearer sk- 自鉴权</li>
	 *   <li>{@code /file}：本地直出，由 {@code LocalFileAccessFilter} 签名/公开前缀守卫</li>
	 *   <li>{@code /track}：埋点 SDK 采集（管理台在 {@code /system/track}）</li>
	 *   <li>验证码 / 头像 raw / 正文图片 raw / 社交 authorize URL / actuator 探活 / OpenAPI 文档</li>
	 * </ul>
	 */
	public static final List<String> PREFIXES = List.of(
		"/open",
		"/v1",
		"/file",
		"/track",
		"/auth/captcha",
		"/app/captcha",
		"/auth/avatar/raw",
		"/system/richtext/image/raw",
		"/auth/social/render",
		"/actuator/health",
		"/actuator/info",
		"/v3/api-docs",
		"/swagger-ui",
		"/webjars"
	);

	/** 生产下剔除的文档精确入口（与 {@link #EXACT} 中的文档项对应） */
	private static final Set<String> DOC_EXACT = Set.of("/doc.html", "/swagger-ui.html");

	/** 生产下剔除的文档前缀：API 文档、Swagger UI 与其 webjar 静态资源 */
	private static final List<String> DOC_PREFIXES = List.of("/v3/api-docs", "/swagger-ui", "/webjars/swagger-ui");

	/** 归一后的查找路径是否公开（接受尾斜杠），按非生产判定（文档入口公开） */
	public static boolean isPublic(String lookupPath) {
		return isPublic(lookupPath, false);
	}

	/**
	 * 归一后的查找路径是否公开（接受尾斜杠）。
	 *
	 * @param production 是否按生产环境对待（调用方以 {@code DeployProfiles.isProduction} 判定后传入）；
	 *                   为 true 时文档路径一律不公开，其余路径与 {@link #isPublic(String)} 一致
	 */
	public static boolean isPublic(String lookupPath, boolean production) {
		if (lookupPath == null || lookupPath.isEmpty()) {
			return false;
		}
		String path = stripTrailingSlash(lookupPath);
		if (production && isDocPath(path)) {
			return false;
		}
		if (EXACT.contains(path)) {
			return true;
		}
		for (String prefix : PREFIXES) {
			if (path.equals(prefix) || path.startsWith(prefix + "/")) {
				return true;
			}
		}
		return false;
	}

	private static boolean isDocPath(String path) {
		if (DOC_EXACT.contains(path)) {
			return true;
		}
		for (String prefix : DOC_PREFIXES) {
			if (path.equals(prefix) || path.startsWith(prefix + "/")) {
				return true;
			}
		}
		return false;
	}

	public static String stripTrailingSlash(String path) {
		if (path.length() > 1 && path.endsWith("/")) {
			return path.substring(0, path.length() - 1);
		}
		return path;
	}
}
