package com.mugsun.boot.config;

import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 生产 fail-fast 守卫：生产判定（见 {@link DeployProfiles}，没配 profile 也算生产）下 API 文档开启即拒绝启动。
 * <p>主配置 {@code application.yml} 已把 {@code springdoc.api-docs.enabled} 缺省关、prod profile 同样关、本机开发走 dev 开；
 * 本守卫兜「显式把文档开回来」：不管是激活了 prod 还忘加 profile，只要按生产对待且该项为 true（缺省未配按 springdoc 库缺省 true 计），
 * 就拒绝启动，避免接口定义连同公开白名单一起裸奔。报错给出两条出路：激活 prod profile，或显式关 springdoc；本地开发请显式激活 dev profile。
 * 写法与 {@link GmCryptoProdGuard} 一致，先于所有播种 Runner 执行。
 */
@Component
@Order(Integer.MIN_VALUE)
public class ProdHardeningGuard implements CommandLineRunner {

	static final String KEY = "springdoc.api-docs.enabled";

	private final Environment environment;

	public ProdHardeningGuard(Environment environment) {
		this.environment = environment;
	}

	@Override
	public void run(String... args) {
		if (!DeployProfiles.isProduction(environment)) {
			return;
		}
		if (!Boolean.TRUE.equals(environment.getProperty(KEY, Boolean.class, true))) {
			return;
		}
		throw new IllegalStateException("生产环境（未激活 dev/test/local 时按生产对待，见 DeployProfiles）禁止开启 API 文档（"
			+ KEY + "=true）。请激活 prod profile（--spring.profiles.active=prod，缺省关闭文档），"
			+ "或显式设置 " + KEY + "=false；本地开发请显式激活 dev profile");
	}
}
