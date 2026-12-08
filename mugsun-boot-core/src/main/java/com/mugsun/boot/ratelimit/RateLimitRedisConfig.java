package com.mugsun.boot.ratelimit;

import com.mugsun.boot.ratelimit.service.RateLimitRuleRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * 动态限流多实例同步：订阅 Redis Pub/Sub 重载频道，任一实例修改规则后全集群毫秒级同步。
 * 开发态缺 Redis 降级（{@code mugsun.redis.dev-fallback-applied=true}）时不装配。
 */
@Configuration
@ConditionalOnBean(RedisConnectionFactory.class)
@ConditionalOnProperty(name = "mugsun.redis.dev-fallback-applied", havingValue = "false", matchIfMissing = true)
public class RateLimitRedisConfig {

	@Bean
	public RedisMessageListenerContainer rateLimitRedisListenerContainer(
			RedisConnectionFactory connectionFactory, RateLimitRuleRegistry registry) {
		RedisMessageListenerContainer container = new RedisMessageListenerContainer();
		container.setConnectionFactory(connectionFactory);
		container.addMessageListener((message, pattern) -> registry.reload(),
			new ChannelTopic(RateLimitConstants.REDIS_RELOAD_CHANNEL));
		return container;
	}
}
