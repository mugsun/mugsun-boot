package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.entity.AiMessage;
import com.mugsun.boot.ai.mapper.AiMessageMapper;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 在独立短事务内写入新问答或接管现有回复。 */
@Service
public class AiGenerationService {
	private final AiMessageMapper messages;

	public AiGenerationService(AiMessageMapper messages) {
		this.messages = messages;
	}

	@Transactional(rollbackFor = Exception.class)
	public AiMessage claim(AiMessage question, AiMessage reply) {
		if (question != null) {
			reply.setGenerationVersion(1L);
			if (messages.insert(question) != 1 || messages.insert(reply) != 1) {
				throw new IllegalStateException("Message insert failed");
			}
		}
		if (messages.claimGeneration(reply) != 1) {
			throw new ServiceException("回复已更新，请刷新会话后重试");
		}
		reply.setGenerationVersion(reply.getGenerationVersion() + 1);
		reply.setOwnerRequestId(reply.getRequestId());
		reply.setStatus(AiConstants.MSG_STATUS_STREAMING);
		reply.setCancelRequested(0);
		return reply;
	}
}
