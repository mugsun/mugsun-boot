package com.mugsun.boot.cache;

import cn.dev33.satoken.annotation.SaCheckPermission;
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
 * 缓存管理：按前缀分组查看 Redis 键、查看值/TTL、清除键（管理员）。
 * <p>只放行 {@code mugsun:} 开头的普通业务键；登录令牌键（{@code Authorization:login:token:*}，
 * 键名后缀本身就是有效令牌）与 OAuth 令牌/刷新令牌/授权码键（{@code mugsun:oauth:*}）一律不在
 * 列举、看值、删除的范围内——分组、列键、看值、删除四个接口共用同一条判定，不给调用方绕过分组的机会。
 */
@RestController
@RequestMapping("/system/cache")
@SaCheckPermission("sys:cache:manage")
public class CacheController {

	/** 允许管理的键前缀：只有本系统自己写的业务缓存 */
	static final String ALLOWED_PREFIX = "mugsun:";

	/** 明确排除的前缀：键名或键值里带可直接当凭证用的令牌 */
	static final List<String> DENIED_PREFIXES = List.of("mugsun:oauth:");

	private final StringRedisTemplate redisTemplate;

	public CacheController(StringRedisTemplate redisTemplate) {
		this.redisTemplate = redisTemplate;
	}

	/** 这个键能不能在这个页面上列、看、删。四个接口共用这一条 */
	static boolean allowedKey(String key) {
		if (key == null || !key.startsWith(ALLOWED_PREFIX)) {
			return false;
		}
		for (String denied : DENIED_PREFIXES) {
			if (key.startsWith(denied)) {
				return false;
			}
		}
		return true;
	}

	private static ServiceException notAllowed(String key) {
		return new ServiceException("该键不在缓存管理允许的范围内");
	}

	/** 缓存分组：按 key 前两段前缀聚合（如 mugsun:serial） + 键数；被排除的前缀不出现在这里 */
	@GetMapping("/groups")
	public R<List<Map<String, Object>>> groups() {
		Map<String, Integer> counts = new TreeMap<>();
		for (String k : scan("mugsun:*")) {
			if (!allowedKey(k)) {
				continue;
			}
			String[] parts = k.split(":");
			String group = parts.length >= 2 ? parts[0] + ":" + parts[1] : k;
			counts.merge(group, 1, Integer::sum);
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

	/** 某分组下的键列表。分组名不许带通配符，结果再过一遍 {@link #allowedKey}（防用宽分组扫进被排除的键） */
	@GetMapping("/keys")
	public R<List<String>> keys(@RequestParam String group) {
		if (group == null || group.isBlank() || group.contains("*") || group.contains("?")
				|| group.contains("[") || group.contains("]") || group.contains("{") || group.contains("}")
				|| !(group.equals("mugsun") || group.startsWith(ALLOWED_PREFIX))
				|| DENIED_PREFIXES.stream().anyMatch(group::startsWith)) {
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
			info.put("value", redisTemplate.opsForValue().get(key));
		} else {
			info.put("value", I18n.get("({0} 类型，暂不支持文本展示)", typeCode));
		}
		return R.data(info);
	}

	/** 清除键（批量）。批里只要有一个不在允许范围，整批拒绝、不删任何键 */
	@PostMapping("/remove")
	public R<Void> remove(@RequestBody List<String> keys) {
		if (keys != null) {
			for (String key : keys) {
				if (!allowedKey(key)) {
					throw notAllowed(key);
				}
			}
			if (!keys.isEmpty()) {
				redisTemplate.delete(keys);
			}
		}
		return R.success("已清除");
	}

	private List<String> scan(String pattern) {
		return RedisScanSupport.scan(redisTemplate, pattern);
	}
}
