package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.entity.AiModel;
import com.mugsun.boot.ai.support.AiLlmClient;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

/** 虚拟线程逐帧读取，避免在 Reactor 网络线程中写 SSE 或执行数据库事务。 */
public final class AiStreamResult {
	private final StringBuilder text = new StringBuilder();
	private final StringBuilder thinking = new StringBuilder();
	private int[] usage;
	private RuntimeException failure;

	public void read(AiLlmClient client, AiModel model, List<Map<String, String>> history, int maxTokens,
					 AiStreamCancellation.Handle stop, BiConsumer<String, String> send) {
		try {
			readFrames(client, model, history, maxTokens, stop, send);
		} catch (RuntimeException ex) {
			if (empty()) {
				throw ex;
			}
			// 上游中途断流时，先结算已收到的内容，再向客户端报告错误。
			failure = ex;
		}
	}

	public RuntimeException failure() {
		return failure;
	}

	private void readFrames(AiLlmClient client, AiModel model, List<Map<String, String>> history, int maxTokens,
							AiStreamCancellation.Handle stop, BiConsumer<String, String> send) {
		if (stop.canceled()) {
			return;
		}
		var deadline = Mono.delay(Duration.ofMinutes(5)).then(Mono.error(new TimeoutException()));
		var stream = stop.untilCanceled(client.reservedStream(model, history, maxTokens)).takeUntilOther(deadline);
		// 将错误也作为有序信号读取，避免同步 onError 使迭代器跳过队列中的最后一帧。
		for (var signal : stream.materialize().toIterable(1)) {
			if (signal.isOnError()) {
				throw Exceptions.propagate(signal.getThrowable());
			}
			if (signal.isOnComplete()) {
				break;
			}
			String frame = signal.get();
			int[] reported = client.extractUsage(frame);
			// 空计量帧既不能覆盖上一个有效值，也不能让无输出的取消请求产生费用。
			if (reported != null && reported.length >= 3
				&& (reported[0] > 0 || reported[1] > 0 || reported[2] > 0)) {
				usage = reported;
			}
			String think = client.extractDeltaThink(frame);
			if (think != null && !think.isEmpty()) {
				thinking.append(think);
				send.accept(AiConstants.SSE_THINK, think);
			}
			String delta = client.extractDeltaContent(frame);
			if (delta != null && !delta.isEmpty()) {
				text.append(delta);
				send.accept(AiConstants.SSE_CHUNK, delta);
			}
		}
	}

	public String content() {
		return text.toString();
	}

	public String thought() {
		return thinking.toString();
	}

	public boolean empty() {
		return text.isEmpty() && thinking.isEmpty() && usage == null;
	}

	public AiUsage actual(AiUsage estimate, AiModel model) {
		return estimate.actual(model, usage, text.length() + thinking.length());
	}
}
