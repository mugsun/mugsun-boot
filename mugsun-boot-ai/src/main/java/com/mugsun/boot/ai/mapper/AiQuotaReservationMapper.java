package com.mugsun.boot.ai.mapper;

import com.mugsun.boot.ai.entity.AiQuotaReservation;
import com.mybatisflex.core.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Mapper
public interface AiQuotaReservationMapper extends BaseMapper<AiQuotaReservation> {
	@Update("""
		UPDATE ai_quota_reservation
		SET reservation_status = #{state}, actual_tokens = #{tokens}, actual_amount = #{amount,jdbcType=DECIMAL},
		    settlement_payload = #{payload,jdbcType=VARCHAR}, update_time = CURRENT_TIMESTAMP
		WHERE tenant_id = #{tenantId} AND request_id = #{requestId}
		  AND ((reservation_status = 'RESERVED' AND #{state} IN ('PENDING_SETTLE', 'SETTLED', 'RELEASED', 'EXPIRED'))
		    OR (reservation_status = 'PENDING_SETTLE' AND #{state} = 'SETTLED'))
		  AND (#{state} <> 'EXPIRED' OR expire_at < #{now})
		""")
	int transition(@Param("tenantId") String tenantId, @Param("requestId") String requestId,
				   @Param("state") String state, @Param("tokens") long tokens, @Param("amount") BigDecimal amount,
				   @Param("now") LocalDateTime now, @Param("payload") String payload);
}
