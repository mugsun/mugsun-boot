package com.mugsun.boot.cache;

import com.mugsun.boot.common.tx.AfterCommit;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.SubscriptionListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/** 只传递变更范围和标识。每个副本从已提交数据重建自己的快照。 */
@Component
public class ReplicaInvalidations implements MessageListener, SubscriptionListener, AutoCloseable {

	public enum Topic { TENANT, PACKAGE, USER, TENANT_ROLES, ROLES, DATA_SCOPE, DATASOURCE, AI_CANCEL,
		TRACK_APP, TRACK_EVENT_DEF, TRACK_VISUAL_RULE, CATCH_UP }

	private static final Logger log = LoggerFactory.getLogger(ReplicaInvalidations.class);
	private static final String CHANNEL = "mugsun:replica:invalidate";
	private final String origin = UUID.randomUUID().toString();
	private final List<BiConsumer<Topic, String>> listeners = new CopyOnWriteArrayList<>();
	private final StringRedisTemplate redis;
	private final ReentrantLock lifecycle = new ReentrantLock();
	private RedisMessageListenerContainer container;
	private volatile boolean ready;

	public ReplicaInvalidations(Optional<StringRedisTemplate> redis,
			@Value("${mugsun.redis.dev-fallback-applied:false}") boolean localOnly) {
		this.redis = localOnly ? null : redis.orElse(null);
	}

	public static ReplicaInvalidations local() {
		return new ReplicaInvalidations(Optional.empty(), true);
	}

	public void subscribe(BiConsumer<Topic, String> listener) {
		listeners.add(listener);
	}

	public void publish(Topic topic, String id) {
		AfterCommit.execute(() -> {
			deliver(topic, id);
			if (redis != null) {
				try {
					redis.convertAndSend(CHANNEL, origin + ":" + topic + ":" + id);
				} catch (RuntimeException ex) {
					log.warn("副本变更通知暂不可用 {}", topic);
				}
			}
		});
	}

	@Override
	public void onMessage(Message message, byte[] pattern) {
		String[] fields = new String(message.getBody(), StandardCharsets.UTF_8).split(":", 3);
		if (fields.length == 3 && !origin.equals(fields[0])) {
			try {
				deliver(Topic.valueOf(fields[1]), fields[2]);
			} catch (IllegalArgumentException ignored) {
				// 滚动更新期间忽略未识别的事件类型。
			}
		}
	}

	@Override
	public void onChannelSubscribed(byte[] channel, long count) {
		deliver(Topic.CATCH_UP, "");
	}

	private void deliver(Topic topic, String id) {
		for (var listener : listeners) {
			try {
				listener.accept(topic, id);
			} catch (RuntimeException ex) {
				log.warn("副本刷新失败 {} {}", topic, ex.getClass().getSimpleName());
			}
		}
	}

	@EventListener(ApplicationReadyEvent.class)
	public void start() {
		ready = true;
		connect();
	}

	/** 首次订阅失败时重试；建立连接后由 Spring 负责重新订阅。 */
	@Scheduled(fixedDelay = 30000)
	public void connect() {
		if (!ready || redis == null || !lifecycle.tryLock()) {
			return;
		}
		try {
			if (!ready || container != null || redis.getConnectionFactory() == null) {
				return;
			}
			var next = new RedisMessageListenerContainer();
			next.setConnectionFactory(redis.getConnectionFactory());
			next.addMessageListener(this, new ChannelTopic(CHANNEL));
			try {
				next.afterPropertiesSet();
				next.start();
				container = next;
			} catch (Exception ex) {
				destroy(next);
				log.warn("副本订阅暂不可用，稍后重试");
			}
		} finally {
			lifecycle.unlock();
		}
	}

	@Override
	@PreDestroy
	public void close() {
		lifecycle.lock();
		try {
			ready = false;
			if (container != null) {
				destroy(container);
				container = null;
			}
		} finally {
			lifecycle.unlock();
		}
	}

	private void destroy(RedisMessageListenerContainer listener) {
		try {
			listener.destroy();
		} catch (Exception ex) {
			log.warn("副本订阅关闭失败 {}", ex.getClass().getSimpleName());
		}
	}
}
