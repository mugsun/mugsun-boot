package com.mugsun.boot.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 密码存储基线启动自检：确认当前容器 {@link PasswordEncoder} 默认产出 {@code {argon2}$argon2id$} 哈希、
 * 能正常验密且保留历史 {@code {bcrypt}} 兼容与自动升级能力，防误配弱哈希算法带病启动。
 */
@Component
public class PasswordStorageVerifier implements SmartInitializingSingleton {

	private static final Logger log = LoggerFactory.getLogger(PasswordStorageVerifier.class);

	private final PasswordEncoder passwordEncoder;

	public PasswordStorageVerifier(PasswordEncoder passwordEncoder) {
		this.passwordEncoder = passwordEncoder;
	}

	@Override
	public void afterSingletonsInstantiated() {
		verify(passwordEncoder);
		log.info("密码存储基线自检通过（主算法 Argon2id，兼容 legacy BCrypt 透明升级）");
	}

	public static void verify(PasswordEncoder encoder) {
		if (encoder == null) {
			throw new IllegalStateException("未注册 PasswordEncoder Bean，拒绝启动");
		}
		String sample = "Mugsun#Verify!2026";
		String encoded = encoder.encode(sample);
		if (encoded == null || !encoded.startsWith("{argon2}$argon2id$")) {
			throw new IllegalStateException("PasswordEncoder 主编码算法须为 Argon2id（{argon2}$argon2id$），实际前缀异常");
		}
		if (!encoder.matches(sample, encoded)) {
			throw new IllegalStateException("PasswordEncoder Argon2id 编码结果自校验失败");
		}
		if (encoder.upgradeEncoding(encoded)) {
			throw new IllegalStateException("最新 Argon2id 哈希不应被标记为需要升级");
		}
		String legacyBcrypt = "{bcrypt}" + new BCryptPasswordEncoder(4).encode(sample);
		if (!encoder.matches(sample, legacyBcrypt)) {
			throw new IllegalStateException("PasswordEncoder 未兼容历史 {bcrypt} 密码校验");
		}
		if (!encoder.upgradeEncoding(legacyBcrypt)) {
			throw new IllegalStateException("历史 {bcrypt} 密码应标记 upgradeEncoding=true 以触发透明升级");
		}
	}
}
