package com.mugsun.boot.ratelimit.service;

import com.mugsun.boot.ratelimit.RateLimitConstants;
import com.mugsun.boot.ratelimit.entity.SysRateLimit;
import com.mugsun.boot.ratelimit.mapper.SysRateLimitMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 动态限流规则内存快照注册表：启动加载，变更时先刷新本机再经 Redis Pub/Sub 广播通知其他实例重载。
 */
@Component
@Order(22)
public class RateLimitRuleRegistry implements CommandLineRunner {

	private static final Logger log = LoggerFactory.getLogger(RateLimitRuleRegistry.class);
	private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();

	private final SysRateLimitMapper rateLimitMapper;
	private final ObjectProvider<StringRedisTemplate> redisProvider;

	private volatile List<SysRateLimit> enabledRules = List.of();

	public RateLimitRuleRegistry(SysRateLimitMapper rateLimitMapper,
								 ObjectProvider<StringRedisTemplate> redisProvider) {
		this.rateLimitMapper = rateLimitMapper;
		this.redisProvider = redisProvider;
	}

	@Override
	public void run(String... args) {
		reload();
	}

	/** 从数据库重读全部启用中的限流规则，按路径精确度排序后原子替换快照 */
	public void reload() {
		try {
			List<SysRateLimit> rows = TenantContext.ignore(() -> rateLimitMapper.selectListByQuery(
				QueryWrapper.create()
					.eq("status", RateLimitConstants.STATUS_ENABLE)
					.orderBy("id", true)));
			List<SysRateLimit> valid = rows.stream()
				.filter(r -> r.getPathPattern() != null && !r.getPathPattern().isBlank()
					&& r.getLimitCount() != null && r.getLimitCount() > 0
					&& r.getWindowSeconds() != null && r.getWindowSeconds() > 0)
				.sorted(Comparator
					.comparingInt((SysRateLimit r) -> isWildcard(r.getPathPattern()) ? 1 : 0)
					.thenComparing(Comparator.comparingInt((SysRateLimit r) -> r.getPathPattern().length()).reversed())
					.thenComparingInt(r -> RateLimitConstants.METHOD_ALL.equalsIgnoreCase(r.getHttpMethod()) ? 1 : 0)
					.thenComparingLong(r -> r.getId() == null ? 0L : r.getId()))
				.toList();
			this.enabledRules = List.copyOf(valid);
		} catch (RuntimeException e) {
			log.warn("加载动态限流规则失败，保留现有快照: {}", e.getMessage());
		}
	}

	/** 本机重载并向集群广播重载信号（单机/Redis 不可用时本机仍已即时生效） */
	public void publishReload() {
		reload();
		StringRedisTemplate redis = redisProvider.getIfAvailable();
		if (redis == null) {
			return;
		}
		try {
			redis.convertAndSend(RateLimitConstants.REDIS_RELOAD_CHANNEL, String.valueOf(System.currentTimeMillis()));
		} catch (RuntimeException e) {
			log.debug("广播动态限流规则重载跳过（Redis 未就绪）: {}", e.getMessage());
		}
	}

	/** 返回命中当前请求方法与路径的全部启用规则（全部生效，防止粗粒度规则遮挡严格规则） */
	public List<SysRateLimit> match(String httpMethod, String path) {
		List<SysRateLimit> snapshot = this.enabledRules;
		if (snapshot.isEmpty() || path == null || path.isEmpty()) {
			return List.of();
		}
		String method = httpMethod == null ? "" : httpMethod.toUpperCase(Locale.ROOT);
		List<SysRateLimit> matched = null;
		for (SysRateLimit rule : snapshot) {
			if (!methodMatches(rule.getHttpMethod(), method)) {
				continue;
			}
			if (PATH_MATCHER.match(rule.getPathPattern(), path)) {
				if (matched == null) {
					matched = new ArrayList<>(2);
				}
				matched.add(rule);
			}
		}
		return matched == null ? List.of() : matched;
	}

	public int activeCount() {
		return enabledRules.size();
	}

	private static boolean methodMatches(String ruleMethod, String reqMethod) {
		if (ruleMethod == null || ruleMethod.isBlank() || RateLimitConstants.METHOD_ALL.equalsIgnoreCase(ruleMethod)) {
			return true;
		}
		return ruleMethod.equalsIgnoreCase(reqMethod);
	}

	private static boolean isWildcard(String pattern) {
		return pattern.indexOf('*') >= 0 || pattern.indexOf('?') >= 0 || pattern.indexOf('{') >= 0;
	}
}
