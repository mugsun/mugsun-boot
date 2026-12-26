package com.mugsun.boot.config;

import com.mugsun.boot.security.KdfBoundedPasswordEncoder;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.HashMap;
import java.util.Map;

/**
 * 密码编码器：主算法升级为并发有界 Argon2id（{@code {argon2}}），保留 {@code {bcrypt}} 与历史无前缀 BCrypt 兼容，
 * 登录成功时由 {@code AuthLoginService} 透明重哈希为 {@code {argon2}}。
 */
@Configuration
public class SecurityConfig {

	@Bean
	public KdfBoundedPasswordEncoder kdfBoundedPasswordEncoder(ObjectProvider<MeterRegistry> meterRegistryProvider) {
		KdfBoundedPasswordEncoder encoder = new KdfBoundedPasswordEncoder();
		meterRegistryProvider.ifAvailable(encoder::bindMetrics);
		return encoder;
	}

	@Bean
	public PasswordEncoder passwordEncoder(KdfBoundedPasswordEncoder argon2Encoder) {
		BCryptPasswordEncoder bcryptEncoder = new BCryptPasswordEncoder();
		Map<String, PasswordEncoder> encoders = new HashMap<>();
		encoders.put("argon2", argon2Encoder);
		encoders.put("bcrypt", bcryptEncoder);
		DelegatingPasswordEncoder encoder = new DelegatingPasswordEncoder("argon2", encoders);
		// 存量无前缀裸 BCrypt 哈希（$2a$...）回退 BCrypt 校验，并在首次登录时透明升级至 {argon2}
		encoder.setDefaultPasswordEncoderForMatches(bcryptEncoder);
		return encoder;
	}
}
