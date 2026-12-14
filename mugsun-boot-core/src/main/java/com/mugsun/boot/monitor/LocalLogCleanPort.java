package com.mugsun.boot.monitor;

import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.config.BizTables;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.log.spi.LogCleanPort;
import com.mugsun.boot.system.service.ParamService;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 日志保留期本地清理实现：物理清除超保留期的访问、错误与操作日志，并在删除操作日志前更新哈希链截断锚点。
 */
@Service
public class LocalLogCleanPort implements LogCleanPort {

	private final ParamService paramService;

	public LocalLogCleanPort(ParamService paramService) {
		this.paramService = paramService;
	}

	@Override
	public Map<String, Integer> cleanExpired(int apiErrorRetentionDays, int operRetentionDays) {
		LocalDateTime deadline = LocalDateTime.now().minusDays(apiErrorRetentionDays);
		int api = Db.deleteBySql("DELETE FROM " + BizTables.of("sys_api_log")
			+ " WHERE create_time < ?", deadline);
		int error = Db.deleteBySql("DELETE FROM " + BizTables.of("sys_error_log")
			+ " WHERE create_time < ?", deadline);
		LocalDateTime operDeadline = LocalDateTime.now().minusDays(operRetentionDays);
		Row anchor = Db.selectOneBySql(
			"SELECT id, record_hash FROM " + BizTables.of("sys_oper_log")
				+ " WHERE create_time < ? AND record_hash IS NOT NULL "
				+ "ORDER BY id DESC" + DbDialects.current().limitOne(), operDeadline);
		// 审计 87：删除范围收敛到锚点 id 之内——「按时间删」会漏掉 id ≤ 锚点但 create_time
		// 因时钟偏差未到期的残留行，验签全量续链（从锚点 hash 起）时它们变成假「断链」。
		// 先定边界 id、删除 id ≤ 边界、锚点存「边界id:哈希」，验签侧据此跳过边界内残留行。
		int oper;
		if (anchor != null && anchor.getLong("id") != null) {
			oper = Db.deleteBySql("DELETE FROM " + BizTables.of("sys_oper_log")
				+ " WHERE create_time < ? AND id <= ?", operDeadline, anchor.getLong("id"));
		} else {
			oper = Db.deleteBySql("DELETE FROM " + BizTables.of("sys_oper_log")
				+ " WHERE create_time < ?", operDeadline);
		}
		if (oper > 0 && anchor != null && anchor.getString("record_hash") != null) {
			paramService.setValue(MonitorConstants.PARAM_CHAIN_ANCHOR,
				anchor.getLong("id") + ":" + anchor.getString("record_hash"));
		}
		return Map.of("apiLog", api, "errorLog", error, "operLog", oper);
	}
}
