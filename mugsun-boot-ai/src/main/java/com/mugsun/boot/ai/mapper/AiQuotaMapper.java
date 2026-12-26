package com.mugsun.boot.ai.mapper;

import com.mugsun.boot.ai.entity.AiQuota;
import com.mybatisflex.core.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;

@Mapper
public interface AiQuotaMapper extends BaseMapper<AiQuota> {

	/** 原子累加已用 Token 与金额：显式约束 tenant_id 与 is_deleted=0，单条 SQL 消除并发丢失更新 */
	@Update("""
		UPDATE ai_quota
		SET used_tokens = COALESCE(used_tokens, 0) + #{tokens},
		    used_amount = COALESCE(used_amount, 0) + COALESCE(#{amount,jdbcType=DECIMAL}, 0),
		    update_time = CURRENT_TIMESTAMP
		WHERE id = #{id}
		  AND tenant_id = #{tenantId}
		  AND is_deleted = 0
		""")
	int addUsageAtomic(@Param("id") Long id, @Param("tenantId") String tenantId,
					   @Param("tokens") long tokens, @Param("amount") BigDecimal amount);
}
