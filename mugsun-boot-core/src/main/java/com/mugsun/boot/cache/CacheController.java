package com.mugsun.boot.cache;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.common.web.PageBounds;
import com.mugsun.boot.log.OperationLog;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.cache.RedisScanSupport;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.data.redis.connection.DataType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 缓存管理：按白名单分组查看 Redis 业务缓存键、查看值/TTL、清除键（管理员）。
 * <p>安全边界采用显式白名单（{@link #ALLOWED_GROUPS}），而非黑名单：凡认证/刷新令牌
 * （{@code Authorization:*}、{@code mugsun:auth:*}、{@code mugsun:oauth:*}）、二次验证/找回密码/短信验证码、
 * WebSocket 票据、预签名凭证、滑块验证码、社交登录态、登录锁定、防重提交与限流计数键一律默认拒绝，
 * 防止未来新增敏感键因漏配黑名单而暴露。分组、列键、看值、删除与定时清理共用同一白名单。
 */
@RestController
@RequestMapping("/system/cache")
@SaCheckPermission("sys:cache:manage")
public class CacheController {

	/** 允许管理的业务缓存分组白名单，权威定义见 {@link CacheKeyWhitelist#ALLOWED_GROUPS} */
	public static final List<String> ALLOWED_GROUPS = CacheKeyWhitelist.ALLOWED_GROUPS;

	private static final int MAX_SCAN_KEYS = 5_000;
	private static final int MAX_VALUE_CHARS = 65_536;

	private final StringRedisTemplate redisTemplate;

	public CacheController(StringRedisTemplate redisTemplate) {
		this.redisTemplate = redisTemplate;
	}

	/** 判断单个键是否在白名单允许范围内；委托 {@link CacheKeyWhitelist#allowedKey(String)} */
	public static boolean allowedKey(String key) {
		return CacheKeyWhitelist.allowedKey(key);
	}

	/** 判断分组前缀是否合法且落在白名单允许范围内；委托 {@link CacheKeyWhitelist#allowedGroup(String)} */
	public static boolean allowedGroup(String group) {
		return CacheKeyWhitelist.allowedGroup(group);
	}

	private static ServiceException notAllowed(String key) {
		return new ServiceException("该键不在缓存管理允许的范围内");
	}

	/** 缓存分组：仅扫描白名单前缀并按前两段聚合 + 键数 */
	@GetMapping("/groups")
	public R<List<Map<String, Object>>> groups() {
		TenantContext.requirePlatformSuperAdmin();
		Map<String, Integer> counts = new TreeMap<>();
		for (String allowedGroup : ALLOWED_GROUPS) {
			for (String k : scan(allowedGroup + ":*")) {
				if (!allowedKey(k)) {
					continue;
				}
				String[] parts = k.split(":");
				String group = parts.length >= 2 ? parts[0] + ":" + parts[1] : k;
				counts.merge(group, 1, Integer::sum);
			}
		}
		List<Map<String, Object>> list = new ArrayList<>();
		counts.forEach((name, count) -> {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("name", name);
			item.put("count", count);
			list.add(item);
		});
		return R.data(list);
	}

	/** 某分组下的键列表。分组名不许带通配符，且必须命中白名单 */
	@GetMapping("/keys")
	public R<List<String>> keys(@RequestParam String group) {
		TenantContext.requirePlatformSuperAdmin();
		if (!allowedGroup(group)) {
			throw notAllowed(group);
		}
		List<String> keys = new ArrayList<>();
		for (String key : scan(group + ":*")) {
			if (allowedKey(key)) {
				keys.add(key);
			}
		}
		return R.data(keys);
	}

	/** 键的值 + 类型 + 剩余 TTL（秒） */
	@GetMapping("/value")
	public R<Map<String, Object>> value(@RequestParam String key) {
		TenantContext.requirePlatformSuperAdmin();
		if (!allowedKey(key)) {
			throw notAllowed(key);
		}
		Map<String, Object> info = new LinkedHashMap<>();
		DataType type = redisTemplate.type(key);
		String typeCode = type == null ? "none" : type.code();
		info.put("key", key);
		info.put("type", typeCode);
		info.put("ttl", redisTemplate.getExpire(key));
		if (type == DataType.STRING) {
			String raw = redisTemplate.opsForValue().get(key);
			if (raw != null && raw.length() > MAX_VALUE_CHARS) {
				info.put("value", raw.substring(0, MAX_VALUE_CHARS) + "...(truncated)");
			} else {
				info.put("value", raw);
			}
		} else {
			info.put("value", I18n.get("({0} 类型，暂不支持文本展示)", typeCode));
		}
		return R.data(info);
	}

	/** 清除键（批量）。批里只要有一个不在允许范围，整批拒绝、不删任何键 */
	@PostMapping("/remove")
	@RepeatSubmit
	@OperationLog("清除缓存")
	public R<Void> remove(@RequestBody List<String> keys) {
		TenantContext.requirePlatformSuperAdmin();
		if (keys != null && !keys.isEmpty()) {
			PageBounds.requireBatchLimit(keys);
			for (String key : keys) {
				if (!allowedKey(key)) {
					throw notAllowed(key);
				}
			}
			redisTemplate.delete(keys);
		}
		return R.success("已清除");
	}

	private List<String> scan(String pattern) {
		List<String> all = RedisScanSupport.scan(redisTemplate, pattern);
		return all.size() > MAX_SCAN_KEYS ? all.subList(0, MAX_SCAN_KEYS) : all;
	}
}
