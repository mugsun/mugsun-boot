package com.mugsun.boot.common;

import com.alicp.jetcache.anno.CacheType;
import com.alicp.jetcache.anno.Cached;
import com.mugsun.boot.system.service.DictService;
import com.mugsun.boot.tenant.AsyncConfig;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SRE 生产韧性守卫测试：
 * 1. @Async 虚拟线程执行器必须有界并发且配置未捕获异常处理器；
 * 2. 邮件发送必须配置 writetimeout 且禁止在组件内裸 new ObjectMapper()；
 * 3. application.yml 必须显式启用 health probes、SMTP writetimeout 与 HikariCP 显式上限；
 * 4. DictService 字典缓存必须走 BOTH + syncLocal=true 防止多节点陈旧。
 */
class SreHardeningGuardTest {

	@Test
	void asyncExecutorHasBoundedConcurrencyAndUncaughtExceptionHandler() {
		AsyncConfig config = new AsyncConfig();
		SimpleAsyncTaskExecutor executor = (SimpleAsyncTaskExecutor) config.getAsyncExecutor();
		assertThat(executor.getConcurrencyLimit())
			.as("虚拟线程 @Async 必须设置并发上限防止打爆数据库连接池")
			.isGreaterThan(0)
			.isLessThanOrEqualTo(512);
		assertThat(config.getAsyncUncaughtExceptionHandler())
			.as("必须显式配置 AsyncUncaughtExceptionHandler，禁止异步异常静默丢失")
			.isNotNull();
	}

	@Test
	void mailNotifyChannelSetsWriteTimeoutAndAvoidsBareObjectMapper() throws Exception {
		String code = Files.readString(Path.of("src/main/java/com/mugsun/boot/notify/channel/MailNotifyChannel.java"));
		assertThat(code).contains("mail.smtp.writetimeout");
		assertThat(code).doesNotContain("new ObjectMapper()");
	}

	@Test
	void applicationYmlDefinesProbesSmtpWriteTimeoutAndHikariBounds() throws Exception {
		String yml = Files.readString(Path.of("src/main/resources/application.yml"));
		assertThat(yml).contains("probes:").contains("enabled: true");
		assertThat(yml).contains("mail.smtp.writetimeout");
		assertThat(yml).contains("connection-timeout:").contains("maximum-pool-size:");
	}

	@Test
	void dictServiceCacheSyncsAcrossClusterNodesWithoutGenericErasureBug() throws Exception {
		Method m = DictService.class.getMethod("cachedItemsJson", String.class);
		Cached cached = m.getAnnotation(Cached.class);
		assertThat(cached).isNotNull();
		assertThat(cached.name())
			.as("字典缓存值结构由 List 升级为 JSON String 必须升级键版本，防止滚动升级读到旧 ArrayList 抛 ClassCastException")
			.isEqualTo(DictService.CACHE_NAME)
			.isNotEqualTo("dict:item:");
		assertThat(cached.cacheType()).isEqualTo(CacheType.BOTH);
		assertThat(cached.syncLocal()).isTrue();
		com.alicp.jetcache.anno.CacheInvalidate inv =
			DictService.class.getMethod("evictInternal", String.class).getAnnotation(com.alicp.jetcache.anno.CacheInvalidate.class);
		assertThat(inv).isNotNull();
		assertThat(inv.name()).isEqualTo(DictService.CACHE_NAME);
		assertThat(m.getReturnType())
			.as("JetCache BOTH 远程反序列化禁止直接缓存泛型 List，必须返回 String 等非泛型载荷避开 ClassCastException")
			.isEqualTo(String.class);

		// 真跑 JetCache Fastjson2ValueEncoder(false) / Fastjson2ValueDecoder(false) 往返验证零 ClassCastException
		com.mugsun.boot.system.entity.SysDict item = new com.mugsun.boot.system.entity.SysDict();
		item.setId(1001L);
		item.setCode("user_status");
		item.setDictKey("1");
		item.setDictValue("正常");

		com.mugsun.boot.system.mapper.SysDictMapper mapper = org.mockito.Mockito.mock(com.mugsun.boot.system.mapper.SysDictMapper.class);
		org.mockito.Mockito.when(mapper.selectListByQuery(org.mockito.ArgumentMatchers.any()))
			.thenReturn(java.util.List.of(item));
		@SuppressWarnings("unchecked")
		org.springframework.beans.factory.ObjectProvider<DictService> self = org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
		DictService svc = new DictService(mapper, self);
		org.mockito.Mockito.when(self.getObject()).thenReturn(svc);

		String cachedPayload = svc.cachedItemsJson("user_status");
		com.alicp.jetcache.support.Fastjson2ValueEncoder encoder = new com.alicp.jetcache.support.Fastjson2ValueEncoder(false);
		com.alicp.jetcache.support.Fastjson2ValueDecoder decoder = new com.alicp.jetcache.support.Fastjson2ValueDecoder(false);
		byte[] wire = encoder.apply(cachedPayload);
		Object decoded = decoder.apply(wire);
		assertThat(decoded).isInstanceOf(String.class);

		java.util.List<com.mugsun.boot.system.entity.SysDict> restored = svc.listItems("user_status");
		assertThat(restored).hasSize(1);
		assertThat(restored.get(0)).isInstanceOf(com.mugsun.boot.system.entity.SysDict.class);
		assertThat(svc.translate("user_status", "1")).isEqualTo("正常");
	}
}
