package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.OssConstants;
import com.mugsun.boot.common.resilience.ExternalCallResilience;
import com.mugsun.boot.common.resilience.ExternalResilienceConfig;
import com.mugsun.boot.system.entity.SysOss;
import com.mugsun.boot.system.mapper.SysOssMapper;
import com.mugsun.core.tool.exception.ServiceException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.dromara.x.file.storage.core.FileStorageService;
import org.dromara.x.file.storage.core.platform.FileStorage;
import org.dromara.x.file.storage.core.platform.MinioFileStorage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * OSS RustFS / 显式 region & pathStyle 路由与外部调用 Resilience4j CircuitBreaker + Retry 测试。
 */
class OssRustFsAndResilienceTest {

	@Test
	@DisplayName("OSS 支持 RustFS 预设、自定义 VPC 域名显式 region 及 pathStyle 覆盖")
	void ossSupportsRustFsExplicitRegionAndPathStyle() {
		OssService ossService = new OssService(mock(FileStorageService.class), mock(SysOssMapper.class));

		SysOss rustfs = new SysOss();
		rustfs.setOssCode("rustfs-1");
		rustfs.setCategory(OssConstants.CATEGORY_RUSTFS);
		rustfs.setEndpoint("https://rustfs.example.com:9000");
		rustfs.setBucketName("demo-bucket");
		rustfs.setAccessKey("ak");
		rustfs.setSecretKey("sk");
		rustfs.setRegion("us-east-1");
		FileStorage fs = ossService.buildStorage(rustfs);
		assertThat(fs).isInstanceOf(MinioFileStorage.class);
		assertThat(OssService.resolveVirtualStyle(rustfs)).isFalse();
		fs.close();

		// 华为云自定义 VPC 域名：过去正则抽不出 region 会失败，现在显式 region + pathStyle=1 正常构建
		SysOss huaweiVpc = new SysOss();
		huaweiVpc.setOssCode("hw-vpc");
		huaweiVpc.setCategory(OssConstants.CATEGORY_HUAWEI);
		huaweiVpc.setEndpoint("https://obs-vpc-gateway.corp.example");
		huaweiVpc.setBucketName("corp-bucket");
		huaweiVpc.setAccessKey("ak");
		huaweiVpc.setSecretKey("sk");
		huaweiVpc.setRegion("cn-north-4");
		huaweiVpc.setPathStyle(1);
		FileStorage hwFs = ossService.buildStorage(huaweiVpc);
		assertThat(hwFs).isInstanceOf(MinioFileStorage.class);
		assertThat(OssService.resolveVirtualStyle(huaweiVpc)).isFalse();
		hwFs.close();

		// 显式 pathStyle=0 强制开启虚拟主机风格
		rustfs.setPathStyle(0);
		assertThat(OssService.resolveVirtualStyle(rustfs)).isTrue();
	}

	@Test
	@DisplayName("ExternalCallResilience 重试瞬时错误、连续失败打开熔断器、导出 Prometheus 指标与 Actuator Health")
	void circuitBreakerTripsRetriesAndExportsMetricsAndHealth() {
		SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
		CircuitBreakerConfig cbCfg = CircuitBreakerConfig.custom()
			.slidingWindowSize(4)
			.minimumNumberOfCalls(4)
			.failureRateThreshold(50f)
			.waitDurationInOpenState(Duration.ofSeconds(30))
			.build();
		RetryConfig retryCfg = RetryConfig.custom()
			.maxAttempts(2)
			.waitDuration(Duration.ofMillis(1))
			.ignoreExceptions(io.github.resilience4j.circuitbreaker.CallNotPermittedException.class)
			.build();
		ExternalCallResilience resilience = new ExternalCallResilience(cbCfg, retryCfg, meterRegistry);

		// 1) 瞬时故障重试一次后恢复成功
		AtomicInteger flakyCalls = new AtomicInteger();
		String ok = resilience.execute(ExternalCallResilience.SMS, () -> {
			if (flakyCalls.incrementAndGet() == 1) {
				throw new RuntimeException("transient 502");
			}
			return "sent";
		});
		assertThat(ok).isEqualTo("sent");
		assertThat(flakyCalls.get()).isEqualTo(2);

		// 2) 持续上游故障打满滑动窗口，熔断器进入 OPEN 态并快速拒绝后续调用（不再打上游）
		AtomicInteger upstreamCalls = new AtomicInteger();
		for (int i = 0; i < 2; i++) {
			assertThatThrownBy(() -> resilience.execute(ExternalCallResilience.AI_LLM, () -> {
				upstreamCalls.incrementAndGet();
				throw new RuntimeException("upstream 503");
			})).isInstanceOf(RuntimeException.class);
		}
		assertThat(resilience.circuitBreaker(ExternalCallResilience.AI_LLM).getState())
			.isEqualTo(CircuitBreaker.State.OPEN);
		int callsBeforeOpen = upstreamCalls.get();

		assertThatThrownBy(() -> resilience.execute(ExternalCallResilience.AI_LLM, () -> {
			upstreamCalls.incrementAndGet();
			return "should-not-run";
		}))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("熔断保护中");
		assertThat(upstreamCalls.get()).isEqualTo(callsBeforeOpen);

		// 3) Prometheus 指标与 Actuator HealthIndicator 均可观测
		assertThat(meterRegistry.find("resilience4j.circuitbreaker.state")
			.tag("name", ExternalCallResilience.AI_LLM)
			.gauges()).isNotEmpty();

		Health health = new ExternalResilienceConfig().externalResilienceHealthIndicator(resilience).health();
		assertThat(health.getStatus()).isEqualTo(Status.UP);
		assertThat(health.getDetails()).containsKeys(
			ExternalCallResilience.AI_LLM, ExternalCallResilience.SMS,
			ExternalCallResilience.MAIL, ExternalCallResilience.OSS_PROBE);
	}
}
