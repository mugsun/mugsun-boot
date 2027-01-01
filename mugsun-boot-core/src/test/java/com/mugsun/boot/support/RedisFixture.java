package com.mugsun.boot.support;

import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.TimeUnit;

/** 每个测试类独享临时 Redis，使用真实 Lua、时间和过期策略。 */
public final class RedisFixture implements AutoCloseable {
	private Process process;
	private GenericContainer<?> container;
	private LettuceConnectionFactory factory;
	public final StringRedisTemplate redis;

	public RedisFixture() throws Exception {
		String host = "127.0.0.1";
		int port;
		try (var socket = new ServerSocket()) {
			socket.bind(new InetSocketAddress(host, 0));
			port = socket.getLocalPort();
		}
		try {
			try {
				process = new ProcessBuilder("redis-server", "--bind", host, "--port", Integer.toString(port),
					"--save", "", "--appendonly", "no").redirectErrorStream(true)
					.redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
			} catch (IOException missing) {
				container = new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);
				container.start();
				host = container.getHost();
				port = container.getMappedPort(6379);
			}
			if (process != null) {
				for (int n = 0; n < 100; n++) {
					if (!process.isAlive()) {
						throw new IOException("临时 Redis 启动失败");
					}
					try (var probe = new Socket()) {
						probe.connect(new InetSocketAddress(host, port), 100);
						break;
					} catch (IOException ex) {
						if (n == 99) throw ex;
						TimeUnit.MILLISECONDS.sleep(20);
					}
				}
			}
			factory = new LettuceConnectionFactory(host, port);
			factory.afterPropertiesSet();
			redis = new StringRedisTemplate(factory);
		} catch (Exception ex) {
			close();
			throw ex;
		}
	}

	@Override
	public void close() {
		if (factory != null) factory.destroy();
		if (container != null) container.stop();
		if (process != null) {
			process.destroy();
			try {
				if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
			} catch (InterruptedException ex) {
				process.destroyForcibly();
				Thread.currentThread().interrupt();
			}
		}
	}
}
