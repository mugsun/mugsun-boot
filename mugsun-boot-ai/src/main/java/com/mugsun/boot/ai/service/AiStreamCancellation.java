package com.mugsun.boot.ai.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.mugsun.boot.cache.ReplicaInvalidations;
import com.mugsun.core.tool.exception.ServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** 每个订阅独立取消。信号只关闭上游，结算线程仍可完成短事务。 */
@Component
public class AiStreamCancellation {
	private static final Logger log = LoggerFactory.getLogger(AiStreamCancellation.class);
	private static final Duration TTL = Duration.ofMinutes(10);
	private final Cache<String, Handle> active = Caffeine.newBuilder()
		.maximumSize(10000).expireAfterWrite(TTL)
		.removalListener((String key, Handle handle, RemovalCause cause) -> {
			if (cause.wasEvicted() && handle != null) {
				handle.cancel();
			}
		}).build();
	private final ReplicaInvalidations replicas;
	private final StringRedisTemplate redis;

	public AiStreamCancellation(ReplicaInvalidations replicas, Optional<StringRedisTemplate> redis,
			@Value("${mugsun.redis.dev-fallback-applied:false}") boolean localOnly) {
		this.replicas = replicas;
		this.redis = localOnly ? null : redis.orElse(null);
		replicas.subscribe((topic, key) -> {
			if (topic == ReplicaInvalidations.Topic.AI_CANCEL) {
				Handle owner = active.getIfPresent(key);
				if (owner != null) {
					owner.cancel();
				}
			}
		});
	}

	private static String key(String tenant, String rid) {
		return "mugsun:ai:cancel:{" + rid + "}:" + tenant;
	}

	Handle register(String tenant, String rid) {
		String key = key(tenant, rid);
		Handle handle = new Handle();
		if (active.asMap().putIfAbsent(key, handle) != null) {
			throw new ServiceException("该请求正在生成回复，请勿重复发送");
		}
		if (marked(tenant, rid)) {
			handle.cancel();
		}
		return handle;
	}

	void remove(String tenant, String rid, Handle handle) {
		active.asMap().remove(key(tenant, rid), handle);
	}

	boolean running(String tenant, String rid) {
		return active.getIfPresent(key(tenant, rid)) != null;
	}

	void publish(String tenant, String rid) {
		String key = key(tenant, rid);
		if (redis != null) {
			try {
				redis.opsForValue().set(key, "1", TTL);
			} catch (RuntimeException ignored) {
				// 数据库已记录取消，仍尝试通知持有订阅的副本。
			}
		}
		replicas.publish(ReplicaInvalidations.Topic.AI_CANCEL, key);
	}

	boolean marked(String tenant, String rid) {
		return check(key(tenant, rid), () -> false);
	}

	private boolean check(String key, BooleanSupplier fallback) {
		if (redis != null) {
			try {
				if (Boolean.TRUE.equals(redis.hasKey(key))) {
					return true;
				}
			} catch (RuntimeException ignored) {
				// 连接中断时也可从生成记录恢复取消状态。
			}
		}
		return fallback.getAsBoolean();
	}

	/** 即使 Pub/Sub 在断线期间漏掉事件，也能停止没有新数据帧的连接。 */
	@Scheduled(fixedDelay = 2000)
	public void poll() {
		active.asMap().forEach((key, handle) -> {
			try {
				if (!handle.canceled() && check(key, handle.checkDatabase)) {
					handle.cancel();
				}
			} catch (RuntimeException e) {
				log.warn("AI 取消状态暂不可用 {}", e.getClass().getSimpleName());
			}
		});
	}

	public static final class Handle {
		private final AtomicBoolean canceled = new AtomicBoolean();
		private final Sinks.Empty<Void> signal = Sinks.empty();
		private volatile BooleanSupplier checkDatabase = () -> false;

		void observe(BooleanSupplier checkDatabase) {
			this.checkDatabase = checkDatabase;
		}

		public boolean canceled() {
			return canceled.get();
		}

		public void cancel() {
			if (canceled.compareAndSet(false, true)) {
				signal.tryEmitEmpty();
			}
		}

		public Flux<String> untilCanceled(Flux<String> source) {
			return source.takeUntilOther(signal.asMono());
		}
	}
}
