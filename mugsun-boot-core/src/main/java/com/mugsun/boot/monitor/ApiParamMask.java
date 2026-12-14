package com.mugsun.boot.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mugsun.boot.common.constant.MonitorConstants;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * 访问日志参数结构化递归脱敏：Jackson tree 任意深度敏感 key 值置 {@code ***}，再整体截断。
 * <p>与 {@code AuditMask} 边界：AuditMask 是 oper_log 序列化串的正则级脱敏（保持不动）；
 * 本类面向访问日志的原始 body/query 参数，先解析成树再递归脱敏，嵌套结构不泄漏。
 * 敏感 key 名单与 AuditMask 同源（密码/密钥/令牌/签名类）。
 */
public final class ApiParamMask {

	/**
	 * 敏感 key 名单（小写比较）：密码/密钥/令牌/凭据/签名类 + PII（手机号/身份证）+ 验证码类（与 AuditMask 同源）。
	 * paramssample 是 AI 渠道的 Webhook 地址，地址里带着群机器人的 key。
	 */
	private static final Set<String> SENSITIVE = Set.of(
		"password", "oldpassword", "newpassword", "initialpassword", "adminpassword", "onetimepassword",
		"dspassword", "pwd", "passwd",
		"secret", "secretkey", "secret_key", "clientsecret", "client_secret", "apikey", "api_key",
		"accesstoken", "access_token", "accesskey", "accesskeysecret",
		"appsecret", "app_secret",
		"refreshtoken", "refresh_token", "token",
		"credential", "credentials", "privatekey", "sign", "paramssample", "params_sample",
		"phone", "mobile", "idcard", "id_card", "code", "smscode", "captchacode", "captcha_code");

	/** 解析不成 JSON 时的兜底脱敏：对原文按敏感键名遮值，不把明文整段留进日志（与 {@code AuditMask} 同源名单） */
	private static final java.util.regex.Pattern RAW_MASK = java.util.regex.Pattern.compile(
		"(?i)(\"(?:password|oldPassword|newPassword|initialPassword|adminPassword|oneTimePassword|dsPassword|pwd|passwd|"
			+ "secret|secretKey|secret_key|clientSecret|client_secret|apiKey|api_key|apikey|appSecret|app_secret|"
			+ "accessKeySecret|accessKey|accessToken|access_token|refreshToken|refresh_token|"
			+ "token|credential|credentials|privateKey|sign|paramsSample|params_sample|"
			+ "phone|mobile|idCard|idcard|id_card|code|smsCode|captchaCode|captcha_code)\"\\s*:\\s*)\"[^\"]*\"");

	private ApiParamMask() {
	}

	/** JSON 原文递归脱敏 + 截断；解析不成 JSON 时先按敏感键名对原文遮一遍再截断，query/form 走 {@link #maskParams} */
	public static String maskJson(ObjectMapper om, String raw) {
		if (raw == null || raw.isBlank()) {
			return raw;
		}
		try {
			JsonNode tree = om.readTree(raw);
			maskNode(null, tree);
			return truncate(om.writeValueAsString(tree));
		} catch (Exception e) {
			return truncate(RAW_MASK.matcher(raw).replaceAll("$1\"***\""));
		}
	}

	/** query/form 参数表脱敏 + 截断：转 JSON 树后走同一递归逻辑 */
	public static String maskParams(ObjectMapper om, Map<String, String[]> params) {
		if (params == null || params.isEmpty()) {
			return null;
		}
		ObjectNode root = om.createObjectNode();
		params.forEach((k, vs) -> {
			if (vs == null || vs.length == 0) {
				root.put(k, "");
			} else if (vs.length == 1) {
				root.put(k, vs[0]);
			} else {
				ArrayNode arr = root.putArray(k);
				for (String v : vs) {
					arr.add(v);
				}
			}
		});
		maskNode(null, root);
		try {
			return truncate(om.writeValueAsString(root));
		} catch (Exception e) {
			return null;
		}
	}

	/** 递归：命中敏感 key 的字段值整体替换为 ***（不再下钻），否则逐层下钻对象/数组 */
	private static void maskNode(String key, JsonNode node) {
		if (node == null) {
			return;
		}
		if (node.isObject()) {
			ObjectNode obj = (ObjectNode) node;
			Iterator<Map.Entry<String, JsonNode>> fields = obj.fields();
			while (fields.hasNext()) {
				Map.Entry<String, JsonNode> field = fields.next();
				if (SENSITIVE.contains(field.getKey().toLowerCase())) {
					obj.put(field.getKey(), MonitorConstants.MASK);
				} else {
					maskNode(field.getKey(), field.getValue());
				}
			}
			return;
		}
		if (node.isArray()) {
			for (JsonNode child : node) {
				maskNode(key, child);
			}
		}
	}

	private static String truncate(String s) {
		return s.length() > MonitorConstants.PARAMS_MAX_LEN
			? s.substring(0, MonitorConstants.PARAMS_MAX_LEN) + "...(truncated)" : s;
	}
}
