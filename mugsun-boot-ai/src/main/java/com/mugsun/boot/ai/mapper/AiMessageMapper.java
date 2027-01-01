package com.mugsun.boot.ai.mapper;

import com.mugsun.boot.ai.entity.AiMessage;
import com.mybatisflex.core.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AiMessageMapper extends BaseMapper<AiMessage> {

	@Update("""
		UPDATE ai_message SET generation_version = generation_version + 1,
		    owner_request_id = #{requestId}, request_id = #{requestId}, status = 'streaming',
		    cancel_requested = 0, model_id = #{modelId}, content = NULL, think_content = NULL,
		    prompt_tokens = 0, completion_tokens = 0, total_tokens = 0, amount = 0, update_time = CURRENT_TIMESTAMP
		WHERE id = #{id} AND tenant_id = #{tenantId} AND session_id = #{sessionId}
		  AND generation_version = #{generationVersion} AND role = 'assistant' AND is_deleted = 0
		""")
	int claimGeneration(AiMessage message);

	@Update("""
		UPDATE ai_message SET cancel_requested = 1, update_time = CURRENT_TIMESTAMP
		WHERE id = #{id} AND generation_version = #{generationVersion} AND status = 'streaming'
		  AND tenant_id = #{tenantId} AND owner_request_id = #{ownerRequestId} AND is_deleted = 0
		""")
	int requestCancel(AiMessage message);

	@Update("""
		UPDATE ai_message
		SET content = #{content,jdbcType=LONGVARCHAR}, think_content = #{thinkContent,jdbcType=LONGVARCHAR},
		    status = CASE WHEN cancel_requested = 1 THEN 'canceled' ELSE #{status} END,
		    prompt_tokens = #{promptTokens}, completion_tokens = #{completionTokens},
		    total_tokens = #{totalTokens}, amount = #{amount,jdbcType=DECIMAL}, update_time = CURRENT_TIMESTAMP
		WHERE id = #{id} AND generation_version = #{generationVersion} AND status = 'streaming'
		  AND tenant_id = #{tenantId} AND owner_request_id = #{ownerRequestId} AND is_deleted = 0
		""")
	int finishGeneration(AiMessage message);

	@Select("""
		SELECT COUNT(*) FROM ai_message
		WHERE id = #{id} AND generation_version = #{generationVersion} AND status = 'streaming'
		  AND tenant_id = #{tenantId} AND owner_request_id = #{ownerRequestId}
		  AND cancel_requested = 0 AND is_deleted = 0
		""")
	int stillRunning(AiMessage message);
}
