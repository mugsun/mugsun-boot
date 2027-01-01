package com.mugsun.boot.log;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.regex.Pattern;

/**
 * 审计参数脱敏 + 截断（两条审计切面共用）：密码/密钥/令牌类字段 JSON 值置 ***，超长截断。
 */
public final class AuditMask {

	private static final int MAX_LEN = 2000;
	// 名单与 ApiParamMask 同源：密码/密钥/令牌/凭据类 + PII（手机号/身份证）+ 验证码类（一次性码亦不落明文）
	// paramsSample 是 AI 渠道的 Webhook 地址，地址里带着群机器人的 key
	private static final String SENSITIVE_KEYS = "password|oldPassword|newPassword|initialPassword|adminPassword|oneTimePassword|dsPassword|pwd|passwd|"
		+ "secret|clientSecret|client_secret|apiKey|api_key|apikey|secretKey|secret_key|appSecret|app_secret|"
		+ "accessKeySecret|accessToken|access_token|refreshToken|refresh_token|"
		+ "token|credential|credentials|privateKey|sign|paramsSample|params_sample|"
		+ "phone|mobile|email|receiverContact|idCard|idcard|id_card|code|smsCode|captchaCode|captcha_code";
	private static final Pattern SENSITIVE = Pattern.compile(SENSITIVE_KEYS, Pattern.CASE_INSENSITIVE);
	private static final int MAX_DEPTH = 64;

	private AuditMask() {
	}

	/** 具名参数失败时只记录空对象。自动审计的旧版位置参数以 null 表示整组省略。 */
	public static String maskAndTruncate(ObjectMapper objectMapper, Object data) {
		try {
			JsonNode tree = objectMapper.valueToTree(data);
			String masked = objectMapper.writeValueAsString(mask(objectMapper, tree, 0));
			return masked.length() > MAX_LEN ? masked.substring(0, MAX_LEN) + "...(truncated)" : masked;
		} catch (RuntimeException e) {
			return data instanceof Object[] ? null : "{}";
		}
	}

	private static JsonNode mask(ObjectMapper mapper, JsonNode node, int depth) {
		if (depth >= MAX_DEPTH) {
			return mapper.valueToTree("***");
		}
		if (node instanceof ObjectNode object) {
			for (var field : object.properties()) {
				String name = field.getKey();
				if (SENSITIVE.matcher(name).matches()) {
					object.put(name, "***");
				} else {
					object.set(name, mask(mapper, field.getValue(), depth + 1));
				}
			}
		} else if (node instanceof ArrayNode array) {
			for (int i = 0; i < array.size(); i++) {
				array.set(i, mask(mapper, array.get(i), depth + 1));
			}
		} else if (node.isString()) {
			// JSON 字符串在树中已经解转义。按 JSON 解析，避免正则只遮住复合值的一部分。
			String text = node.asString().strip();
			if (text.startsWith("{") || text.startsWith("[") || text.startsWith("\"")) {
				JsonNode embedded;
				try {
					embedded = mapper.readTree(text);
				} catch (RuntimeException invalidJson) {
					return SENSITIVE.matcher(text).find() ? mapper.valueToTree("***") : node;
				}
				return mapper.valueToTree(mapper.writeValueAsString(mask(mapper, embedded, depth + 1)));
			}
			if (text.contains("\"") && text.contains(":") && SENSITIVE.matcher(text).find()) {
				return mapper.valueToTree("***");
			}
		}
		return node;
	}
}
