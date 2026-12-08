package com.mugsun.boot.ratelimit.service;

import com.mugsun.boot.ratelimit.RateLimitConstants;
import com.mugsun.boot.ratelimit.entity.SysRateLimit;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.BucketConfiguration;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.distributed.ExpirationAfterWriteStrategy;
import io.github.bucket4j.distributed.proxy.ProxyManager;
import io.github.bucket4j.redis.lettuce.Bucket4jLettuce;
import io.lettuce.core.AbstractRedisClient;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulConnection;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 动态限流令牌桶引擎：
 * <ul>
 *   <li>有 Redis 时优先走 Bucket4j + Lettuce 分布式令牌桶，多实例共享计数；</li>
 *   <li>开发态缺 Redis（dev-fallback）时自动退化为进程内 Bucket4j 桶（带上限防内存泄漏）；</li>
 *   <li>运行期 Redis 临时不可用时放行并记 WARN，避免限流中间件故障阻断核心业务。</li>
 * </ul>
 */
@Component
public class RateLimitBucketEngine {

	private static final Logger log = LoggerFactory.getLogger(RateLimitBucketEngine.class);
	private static final int MAX_LOCAL_BUCKETS = 10_000;

	public record ConsumeResult(boolean allowed, long retryAfterSeconds) {
		static final ConsumeResult ALLOWED = new ConsumeResult(true, 0L);
	}

	private final StatefulConnection<String, byte[]> connection;
	private final ProxyManager<String> proxyManager;
	private final ConcurrentHashMap<String, Bucket> localBuckets = new ConcurrentHashMap<>();

	public RateLimitBucketEngine(Environment env, ObjectProvider<LettuceConnectionFactory> factoryProvider) {
		boolean devFallback = "true".equalsIgnoreCase(env.getProperty("mugsun.redis.dev-fallback-applied", "false"));
		String redisMode = env.getProperty("mugsun.redis.mode", "auto").trim().toLowerCase();
		boolean useLocalOnly = devFallback || "local".equals(redisMode) || "memory".equals(redisMode) || "fallback".equals(redisMode);

		StatefulConnection<String, byte[]> conn = null;
		ProxyManager<String> pm = null;
		if (!useLocalOnly) {
			LettuceConnectionFactory factory = factoryProvider.getIfAvailable();
			if (factory != null) {
				try {
					RedisCodec<String, byte[]> codec = RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE);
					AbstractRedisClient nativeClient = factory.getNativeClient();
					if (nativeClient instanceof RedisClusterClient cluster) {
						StatefulRedisClusterConnection<String, byte[]> c = cluster.connect(codec);
						conn = c;
						pm = Bucket4jLettuce.casBasedBuilder(c)
							.expirationAfterWrite(ExpirationAfterWriteStrategy.basedOnTimeForRefillingBucketUpToMax(Duration.ofSeconds(10)))
							.build();
					} else if (nativeClient instanceof RedisClient client) {
						StatefulRedisConnection<String, byte[]> c = client.connect(codec);
						conn = c;
						pm = Bucket4jLettuce.casBasedBuilder(c)
							.expirationAfterWrite(ExpirationAfterWriteStrategy.basedOnTimeForRefillingBucketUpToMax(Duration.ofSeconds(10)))
							.build();
					}
				} catch (RuntimeException e) {
					log.warn("初始化动态限流 Redis 令牌桶失败，退回本机内存桶: {}", e.getMessage());
				}
			}
		}
		this.connection = conn;
		this.proxyManager = pm;
	}

	/** 尝试消耗一个令牌；键中编码规则 ID、窗口和配额，改配额后立即换桶生效 */
	public ConsumeResult tryConsume(SysRateLimit rule, String targetKey) {
		int capacity = Math.max(1, rule.getLimitCount());
		int windowSeconds = Math.max(1, rule.getWindowSeconds());
		String safeTarget = (targetKey == null || targetKey.isBlank()) ? "-" : targetKey;
		String key = RateLimitConstants.BUCKET_KEY_PREFIX
			+ rule.getId() + ":" + windowSeconds + ":" + capacity + ":" + safeTarget;

		if (proxyManager != null) {
			BucketConfiguration config = BucketConfiguration.builder()
				.addLimit(Bandwidth.builder()
					.capacity(capacity)
					.refillGreedy(capacity, Duration.ofSeconds(windowSeconds))
					.build())
				.build();
			try {
				ConsumptionProbe probe = proxyManager.builder().build(key, () -> config).tryConsumeAndReturnRemaining(1);
				return toResult(probe);
			} catch (RuntimeException e) {
				log.warn("动态限流 Redis 暂不可用，本次放行 ruleCode={}: {}", rule.getRuleCode(), e.getMessage());
				return ConsumeResult.ALLOWED;
			}
		}

		if (localBuckets.size() >= MAX_LOCAL_BUCKETS && !localBuckets.containsKey(key)) {
			localBuckets.clear();
		}
		Bucket bucket = localBuckets.computeIfAbsent(key, ignored -> Bucket.builder()
			.addLimit(Bandwidth.builder()
				.capacity(capacity)
				.refillGreedy(capacity, Duration.ofSeconds(windowSeconds))
				.build())
			.build());
		return toResult(bucket.tryConsumeAndReturnRemaining(1));
	}

	private static ConsumeResult toResult(ConsumptionProbe probe) {
		if (probe.isConsumed()) {
			return ConsumeResult.ALLOWED;
		}
		long waitNanos = probe.getNanosToWaitForRefill();
		long retryAfter = Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(waitNanos)
			+ (waitNanos % 1_000_000_000L > 0 ? 1L : 0L));
		return new ConsumeResult(false, retryAfter);
	}

	public boolean isDistributed() {
		return proxyManager != null;
	}

	@PreDestroy
	void close() {
		if (connection != null) {
			try {
				connection.close();
			} catch (RuntimeException ignored) {
				// 关闭阶段忽略连接异常
			}
		}
	}
}
