package com.mugsun.boot.ai.mapper;

import com.mugsun.boot.ai.entity.AiSession;
import com.mybatisflex.core.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AiSessionMapper extends BaseMapper<AiSession> {

	@Update("""
		UPDATE ai_session
		SET total_tokens = COALESCE(total_tokens, 0) + #{tokens},
		    message_count = COALESCE(message_count, 0) + #{delta},
		    last_time = CURRENT_TIMESTAMP, update_time = CURRENT_TIMESTAMP
		WHERE id = #{id} AND tenant_id = #{tenantId} AND is_deleted = 0
		""")
	int addTotals(@Param("tenantId") String tenantId,
				  @Param("id") Long id,
				  @Param("tokens") int tokens,
				  @Param("delta") int delta);
}
