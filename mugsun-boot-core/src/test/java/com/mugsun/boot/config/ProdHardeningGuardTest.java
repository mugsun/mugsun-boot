package com.mugsun.boot.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 按生产对待（没配 profile 也算）且 {@link ProdHardeningGuard#KEY}=true（含未配按库缺省 true 计）拒绝启动；
 * 开发 profile 或显式 false 放行。
 */
class ProdHardeningGuardTest {

	private static MockEnvironment env(String profiles, String value) {
		MockEnvironment env = new MockEnvironment();
		if (!profiles.isEmpty()) {
			env.setActiveProfiles(profiles.split(","));
		}
		if (value != null) {
			env.setProperty(ProdHardeningGuard.KEY, value);
		}
		return env;
	}

	@ParameterizedTest
	@CsvSource({"'',true", "staging,true", "'dev,prod',true", "prod,true", "'prod,demo',true", "PROD,TRUE", "production,' true '", "'',"})
	void refusesInProductionWhenDocsEnabled(String profiles, String value) {
		assertThatThrownBy(() -> new ProdHardeningGuard(env(profiles, value)).run())
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining(ProdHardeningGuard.KEY)
			.hasMessageContaining("prod");
	}

	@ParameterizedTest
	@CsvSource({"dev,true", "test,true", "local,true", "dev,", "'',false", "prod,false", "'prod,demo',false"})
	void startsInDevOrWhenDocsDisabled(String profiles, String value) {
		assertThatCode(() -> new ProdHardeningGuard(env(profiles, value)).run()).doesNotThrowAnyException();
	}

	@Test
	void refusesWhenOnlyDefaultProfileIsProd() {
		MockEnvironment e = env("", "true");
		e.setDefaultProfiles("prod");
		assertThatThrownBy(() -> new ProdHardeningGuard(e).run()).isInstanceOf(IllegalStateException.class);
	}
}
