package com.mugsun.boot.ai.mapper;

import com.mugsun.boot.ai.entity.AiQuota;
import com.mybatisflex.core.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Mapper
public interface AiQuotaMapper extends BaseMapper<AiQuota> {

	/** 在同一行更新中同时裁决两个上限。预检后配额可能被别的请求占用，只有更新成功才能入账。 */
	@Update("""
		UPDATE ai_quota
		SET used_tokens = COALESCE(used_tokens, 0) + #{tokens},
		    used_amount = COALESCE(used_amount, 0) + #{amount,jdbcType=DECIMAL},
		    update_time = CURRENT_TIMESTAMP
		WHERE id = #{id}
		  AND tenant_id = #{tenantId}
		  AND is_deleted = 0
		  AND status = 1 AND reset_time = #{until}
		  AND (
		    LOWER(over_action) IN ('warn', 'warn_only')
		    OR (
		      (COALESCE(token_limit, 0) <= 0 OR COALESCE(used_tokens, 0) <= token_limit - #{tokens})
		      AND (COALESCE(amount_limit, 0) <= 0
		           OR COALESCE(used_amount, 0) + #{amount,jdbcType=DECIMAL} <= amount_limit)
		    )
		  )
		""")
	int addUsageAtomic(@Param("id") Long id, @Param("tenantId") String tenantId,
					   @Param("tokens") long tokens, @Param("amount") BigDecimal amount,
					   @Param("until") LocalDateTime until);

	/** 首次初始化保留当期余额，过期窗口只允许第一个更新者清零。 */
	@Update("""
		UPDATE ai_quota
		SET used_tokens = CASE WHEN reset_time IS NULL THEN used_tokens ELSE 0 END,
		    used_amount = CASE WHEN reset_time IS NULL THEN used_amount ELSE 0 END,
		    reset_time = #{until}, update_time = CURRENT_TIMESTAMP
		WHERE id = #{id} AND tenant_id = #{tenantId} AND status = 1 AND is_deleted = 0
		  AND period = #{period} AND (reset_time IS NULL OR reset_time <= #{now})
		""")
	int advance(@Param("id") Long id, @Param("tenantId") String tenantId, @Param("period") String period,
				@Param("now") LocalDateTime now, @Param("until") LocalDateTime until);

	/** 已发生的实际用量须如实记录。只修正预留时的窗口，不能从新周期扣回旧预留。 */
	@Update("""
		UPDATE ai_quota
		SET used_tokens = used_tokens + #{tokens},
		    used_amount = used_amount + #{amount,jdbcType=DECIMAL}, update_time = CURRENT_TIMESTAMP
		WHERE id = #{id} AND tenant_id = #{tenantId} AND reset_time = #{until} AND is_deleted = 0
		""")
	int adjust(@Param("id") Long id, @Param("tenantId") String tenantId, @Param("tokens") long tokens,
			   @Param("amount") BigDecimal amount, @Param("until") LocalDateTime until);
}
