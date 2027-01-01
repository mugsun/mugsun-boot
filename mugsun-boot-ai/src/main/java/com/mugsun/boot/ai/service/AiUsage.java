package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.entity.AiBill;
import com.mugsun.boot.ai.entity.AiModel;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 优先使用模型的计量结果。上游没有尾帧时，按实际收到的文本长度估算。 */
public record AiUsage(int prompt, int completion, int total, BigDecimal amount) {
	public static AiUsage estimate(AiModel model, List<Map<String, String>> history, int maxTokens) {
		int input = history.stream().mapToInt(m -> tokens(m.getOrDefault("content", "").length())).sum();
		return of(model, Math.max(1, input), maxTokens, 0);
	}

	public AiUsage actual(AiModel model, int[] reported, int outputLength) {
		if (reported != null && reported.length >= 3) {
			int in = Math.max(0, reported[0]);
			int out = Math.max(0, reported[1]);
			if (in + out > 0) {
				return of(model, in, out, reported[2]);
			}
			if (reported[2] > 0) {
				int input = Math.min(prompt, reported[2]);
				return of(model, input, reported[2] - input, reported[2]);
			}
		}
		return of(model, prompt, tokens(outputLength), 0);
	}

	private static int tokens(int chars) {
		return chars == 0 ? 0 : 1 + (chars - 1) / 4;
	}

	private static AiUsage of(AiModel model, int input, int output, int total) {
		BigDecimal in = model.getPriceInput() == null ? BigDecimal.ZERO : model.getPriceInput();
		BigDecimal out = model.getPriceOutput() == null ? BigDecimal.ZERO : model.getPriceOutput();
		// 单价为每千 token。合计后仅舍入一次，避免两个不足半单位的分项同时丢失。
		BigDecimal price = in.multiply(BigDecimal.valueOf(input)).add(out.multiply(BigDecimal.valueOf(output)));
		return new AiUsage(input, output, Math.max(total, Math.addExact(input, output)),
			AiQuotaBizService.money(price.movePointLeft(3)));
	}

	public AiBill bill(String tid, String rid, AiModel model, String source) {
		var bill = new AiBill();
		bill.sanitizeForInsert();
		bill.setTenantId(tid);
		bill.setRequestId(rid);
		bill.setModelId(model.getId());
		bill.setModelName(model.getModelName());
		bill.setBizType(source);
		bill.setPromptTokens(prompt);
		bill.setCompletionTokens(completion);
		bill.setTotalTokens(total);
		bill.setAmount(amount);
		bill.setCallTime(LocalDateTime.now());
		return bill;
	}
}
