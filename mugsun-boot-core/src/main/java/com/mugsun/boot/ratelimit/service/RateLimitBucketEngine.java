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
import java.util.concurrent.TimeUnit;

/**
 * 动态限流令牌桶引擎：
 * <ul>
 *   <li>有 Redis 时优先走 Bucket4j + Lettuce 分布式令牌桶，多实例共享计数；</li>
 *   <li>开发态缺 Redis（dev-fallback）时自动退化为进程内 Bucket4j 桶（带上限防内存泄漏）；</li>
 *   <li>运行期 Redis 临时不可用时退回进程内桶并记 WARN（各实例各数一份，但不整段放行）；
 *       安全类规则（登录/验证码/注册路径）例外：直接拒绝——登录口的计数最怕在故障窗口整段失效。</li>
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
	/** 期望用 Redis 但初始化没建起来（模式非 local 且无分布式桶）：安全类规则在此状态下拒绝，其余回落本机桶 */
	private final boolean redisExpectedButUnavailable;
	/** 进程内桶：访问顺序的 LinkedHashMap（synchronized 守护），满时淘汰最久未访问的一把，不整表清空 */
	private final java.util.LinkedHashMap<String, Bucket> localBuckets = new java.util.LinkedHashMap<>(16, 0.75f, true);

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
					} else {
						log.warn("动态限流 Redis 客户端类型不支持（{}），退回本机内存桶（各实例各数一份）",
							nativeClient == null ? "null" : nativeClient.getClass().getName());
					}
				} catch (RuntimeException e) {
					log.warn("初始化动态限流 Redis 令牌桶失败，退回本机内存桶: {}", e.getMessage());
				}
			}
		}
		this.connection = conn;
		this.proxyManager = pm;
		this.redisExpectedButUnavailable = !useLocalOnly && pm == null;
	}

	/** 安全类规则：路径或编码指向登录、验证码、短信、注册的规则（无显式标记列，只能按路径/编码识别） */
	static boolean isSecurityRule(SysRateLimit rule) {
		String probe = ((rule.getRuleCode() == null ? "" : rule.getRuleCode()) + " "
			+ (rule.getPathPattern() == null ? "" : rule.getPathPattern())).toLowerCase(java.util.Locale.ROOT);
		return probe.contains("/auth/") || probe.contains("captcha") || probe.contains("sms-code")
			|| probe.contains("register") || probe.contains("password") || probe.contains("login");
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
				if (isSecurityRule(rule)) {
					log.error("动态限流 Redis 暂不可用，安全类规则拒绝本次请求 ruleCode={}: {}", rule.getRuleCode(), e.getMessage());
					return new ConsumeResult(false, windowSeconds);
				}
				log.warn("动态限流 Redis 暂不可用，本次退回进程内桶 ruleCode={}: {}", rule.getRuleCode(), e.getMessage());
			}
		} else if (redisExpectedButUnavailable && isSecurityRule(rule)) {
			log.error("动态限流 Redis 未建成，安全类规则拒绝本次请求 ruleCode={}", rule.getRuleCode());
			return new ConsumeResult(false, windowSeconds);
		}
		return consumeLocal(key, capacity, windowSeconds);
	}

	/** 进程内桶扣减：满时淘汰最久未访问的桶（不整表清空，攻击者刷键洗不掉全部正在生效的配额） */
	private ConsumeResult consumeLocal(String key, int capacity, int windowSeconds) {
		Bucket bucket;
		synchronized (localBuckets) {
			bucket = localBuckets.get(key);
			if (bucket == null) {
				while (localBuckets.size() >= MAX_LOCAL_BUCKETS) {
					String eldest = localBuckets.keySet().iterator().next();
					localBuckets.remove(eldest);
				}
				bucket = Bucket.builder()
					.addLimit(Bandwidth.builder()
						.capacity(capacity)
						.refillGreedy(capacity, Duration.ofSeconds(windowSeconds))
						.build())
					.build();
				localBuckets.put(key, bucket);
			}
		}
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
