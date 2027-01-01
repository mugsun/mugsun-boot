package com.mugsun.boot.notify.mapper;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import java.time.LocalDateTime;

import com.mugsun.boot.notify.entity.SysNotifyRecord;
import com.mybatisflex.core.BaseMapper;

public interface SysNotifyRecordMapper extends BaseMapper<SysNotifyRecord> {

	/** 领取时再检查原状态、重试次数和到期条件，避免扫描与执行之间的并发更新。 */
	@Update("""
		UPDATE sys_notify_record
		   SET retry_count = retry_count + CASE WHEN status = 'FAILURE' THEN 1 ELSE 0 END,
		       status = 'PROCESSING', lease_owner = #{owner}, lease_until = #{until}, update_time = #{now}
		 WHERE id = #{row.id}
		   AND (tenant_id = #{row.tenantId,jdbcType=VARCHAR}
		        OR (tenant_id IS NULL AND #{row.tenantId,jdbcType=VARCHAR} IS NULL))
		   AND status = #{row.status} AND retry_count = #{row.retryCount}
		   AND (status = 'INIT' OR (status = 'FAILURE' AND next_retry_time <= #{now})
		        OR (status = 'PROCESSING' AND lease_until < #{now}))
		""")
	int claim(@Param("row") SysNotifyRecord row, @Param("owner") String owner,
			  @Param("now") LocalDateTime now, @Param("until") LocalDateTime until);

	@Update("""
		UPDATE sys_notify_record
		   SET status = #{row.status}, error_msg = #{row.errorMsg,jdbcType=VARCHAR}, cost_ms = #{row.costMs},
		       next_retry_time = #{row.nextRetryTime,jdbcType=TIMESTAMP}, update_time = #{now},
		       lease_owner = NULL, lease_until = NULL
		 WHERE id = #{row.id}
		   AND (tenant_id = #{row.tenantId,jdbcType=VARCHAR}
		        OR (tenant_id IS NULL AND #{row.tenantId,jdbcType=VARCHAR} IS NULL))
		   AND status = 'PROCESSING' AND lease_owner = #{owner}
		""")
	int complete(@Param("row") SysNotifyRecord row, @Param("owner") String owner, @Param("now") LocalDateTime now);
}
