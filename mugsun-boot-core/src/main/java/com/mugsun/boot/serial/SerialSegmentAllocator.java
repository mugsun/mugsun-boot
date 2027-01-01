package com.mugsun.boot.serial;

import com.mugsun.boot.config.BizTables;
import com.mugsun.boot.datasource.TenantDataSourceRegistry;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.datasource.DataSourceKey;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.ZonedDateTime;

/** 每个号段在返回前独立提交。丢失缓存只会放弃尚未使用的号码。 */
@Component
public class SerialSegmentAllocator {
	public record Segment(long startExclusive, long endInclusive) {
	}

	private final JdbcTemplate jdbc;
	private final TransactionTemplate reservation;

	public SerialSegmentAllocator(DataSource source, PlatformTransactionManager transactions) {
		jdbc = new JdbcTemplate(source);
		reservation = new TransactionTemplate(transactions);
		reservation.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		reservation.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
	}

	public Segment reserve(SerialNumberInfo rule, ZonedDateTime now, int size) {
		if (size <= 0) {
			throw new IllegalArgumentException("size");
		}
		return DataSourceKey.use(TenantDataSourceRegistry.DEFAULT_KEY, () -> {
			try {
				return reservation.execute(status -> allocate(rule, now, size));
			} catch (DuplicateKeyException concurrentFirstInsert) {
				// 首次建行竞争：新事务可看到获胜者已提交的行，兼容冲突后事务失效的方言。
				return reservation.execute(status -> allocate(rule, now, size));
			}
		});
	}

	private Segment allocate(SerialNumberInfo rule, ZonedDateTime now, int size) {
		String table = BizTables.of("sys_serial_number_segment");
		String period = rule.periodKey(now.toLocalDate());
		Timestamp stamp = Timestamp.valueOf(now.toLocalDateTime());
		String predicate = " WHERE serial_code = ? AND period_key = ?";
		int changed = jdbc.update("UPDATE " + table + " SET max_id = max_id + ?, step_size = ?, update_time = ?"
			+ predicate, size, size, stamp, rule.code(), period);
		if (changed == 1) {
			// UPDATE 持有该行的写锁直到本事务提交。
			long end = jdbc.queryForObject("SELECT max_id FROM " + table + predicate, Long.class, rule.code(), period);
			return new Segment(Math.subtractExact(end, size), end);
		}

		// 首次切换到号段分配时承接同周期已发出的末号。后续分配仅以号段表为准。
		long start = jdbc.query("SELECT last_number, last_time FROM " + BizTables.of("sys_serial_number")
			+ " WHERE code = ? AND is_deleted = 0", rs -> {
				if (!rs.next()) {
					throw new ServiceException("这个单号规则不存在。请刷新列表核对编码后再生成");
				}
				Timestamp last = rs.getTimestamp("last_time");
				boolean samePeriod = rule.ruleType() == SerialRuleType.NONE || (last != null
					&& period.equals(rule.periodKey(last.toLocalDateTime().toLocalDate())));
				return samePeriod ? Math.max(rule.initNumber(), rs.getLong("last_number")) : rule.initNumber();
			}, rule.code());
		long end = Math.addExact(start, size);
		jdbc.update("INSERT INTO " + table
			+ " (serial_code, period_key, max_id, step_size, update_time) VALUES (?, ?, ?, ?, ?)",
			rule.code(), period, end, size, stamp);
		return new Segment(start, end);
	}
}
