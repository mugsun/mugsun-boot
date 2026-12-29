package com.mugsun.boot.common.repeat;

import cn.dev33.satoken.stp.StpUtil;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.node.NullNode;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * 防重复提交切面：按 租户+用户+方法+参数 SHA-256 摘要生成 Redis 锁，setIfAbsent 判重；
 * interval=0 释放时通过 Lua CAS 校验 owner token，严禁慢请求超时后误删其他并发请求的活跃锁。
 */
@Aspect
@Component
public class RepeatSubmitAspect {

	private static final String KEY_PREFIX = "mugsun:repeat:";

	private static final DefaultRedisScript<Long> UNLOCK_CAS_SCRIPT = new DefaultRedisScript<>(
		"if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
		Long.class
	);

	private final StringRedisTemplate redisTemplate;
	private final ObjectMapper objectMapper;

	@Autowired
	public RepeatSubmitAspect(StringRedisTemplate redisTemplate, ObjectProvider<ObjectMapper> objectMapperProvider) {
		this.redisTemplate = redisTemplate;
		ObjectMapper provided = objectMapperProvider == null ? null : objectMapperProvider.getIfAvailable();
		ObjectMapper base = provided != null ? provided : JsonMapper.builder().findAndAddModules().build();
		// 区分 DTO 中「字段缺省 (Java null)」与「显式传入 JSON null (NullNode)」，避免 PATCH 清空操作与忽略操作撞指纹
		SimpleModule nullNodeMarker = new SimpleModule();
		nullNodeMarker.addSerializer(NullNode.class, new ValueSerializer<>() {
			@Override
			public void serialize(NullNode value, JsonGenerator gen, SerializationContext serializers) {
				gen.writeString("$mugsun_json_null$");
			}
		});
		this.objectMapper = base.rebuild().addModule(nullNodeMarker).build();
	}

	RepeatSubmitAspect(StringRedisTemplate redisTemplate) {
		this(redisTemplate, null);
	}

	@Around("within(com.mugsun..*) && @annotation(repeatSubmit)")
	public Object around(ProceedingJoinPoint point, RepeatSubmit repeatSubmit) throws Throwable {
		String key = KEY_PREFIX + buildTicket(point);
		long interval = repeatSubmit.interval();
		// interval=0 用安全兜底 TTL，防执行异常未删锁导致永久锁死
		Duration ttl = interval > 0 ? Duration.ofMillis(interval) : Duration.ofSeconds(30);
		String lockToken = UUID.randomUUID().toString();

		Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, lockToken, ttl);
		if (!Boolean.TRUE.equals(acquired)) {
			throw new ServiceException(repeatSubmit.message());
		}
		try {
			return point.proceed();
		} finally {
			// interval=0：仅当锁归属仍为本次 lockToken 时原子释放，防超 30s 慢请求误删后续并发锁
			if (interval == 0) {
				redisTemplate.execute(UNLOCK_CAS_SCRIPT, List.of(key), lockToken);
			}
		}
	}

	/** ticket = 租户 + 用户 + 方法全名 + 参数确定性 SHA-256 摘要（过滤 servlet/文件参数） */
	private String buildTicket(ProceedingJoinPoint point) {
		String tenant = resolveTenant();
		String user = resolveUser();
		String method = point.getSignature().getDeclaringTypeName() + "." + point.getSignature().getName();
		List<Object> filteredArgs = Arrays.stream(point.getArgs())
			.filter(a -> !(a instanceof ServletRequest) && !(a instanceof ServletResponse) && !(a instanceof MultipartFile))
			.toList();
		String serialized = serializeArgs(filteredArgs);
		return tenant + ":" + user + ":" + method + ":" + sha256Hex(serialized).substring(0, 32);
	}

	private String resolveTenant() {
		String tenant = TenantContext.current();
		return (tenant == null || tenant.isBlank()) ? "default" : tenant;
	}

	private String resolveUser() {
		try {
			Object loginId = StpUtil.getLoginIdDefaultNull();
			return loginId == null ? "anon" : loginId.toString();
		} catch (Exception ignored) {
			return "anon";
		}
	}

	private String serializeArgs(List<Object> args) {
		java.util.StringJoiner joiner = new java.util.StringJoiner(",", "[", "]");
		for (Object arg : args) {
			try {
				joiner.add(objectMapper.writeValueAsString(arg));
			} catch (Exception ignored) {
				joiner.add(String.valueOf(arg));
			}
		}
		return joiner.toString();
	}

	private static String sha256Hex(String input) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}
}
