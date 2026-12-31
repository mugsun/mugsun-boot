package com.mugsun.boot.ai.service;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** 诊断只使用本地生成的提示语，不把异常文本或第三方回复当作摘要。 */
final class AiConnectivity {

	private AiConnectivity() {
	}

	static Map<String, Object> complete(Map<String, Object> data, long started, String provider, String model) {
		boolean ok = Boolean.TRUE.equals(data.get("ok"));
		data.put("success", ok);
		data.put("latencyMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
		data.put("provider", Objects.toString(provider, ""));
		data.put("model", Objects.toString(model, ""));
		data.put("checkedAt", Instant.now().toString());
		data.put("errorSummary", ok ? "" : data.get("message"));
		return data;
	}
}
