package com.mugsun.boot.serial.impl;

import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.RuntimeSql;
import com.mugsun.boot.serial.AbstractSerialNumberGenerator;
import com.mugsun.boot.serial.GenerateResult;
import com.mugsun.boot.serial.SerialNumberInfo;
import com.mugsun.boot.serial.mapper.SysSerialNumberMapper;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * DB 行锁实现：事务内按六方言加行锁串行化取末值（SQL Server 走 WITH (UPDLOCK, ROWLOCK)，其余走 FOR UPDATE），
 * 适合无 Redis 或强一致场景。
 */
@Component
public class DbSerialNumberGenerator extends AbstractSerialNumberGenerator {

	private final JdbcTemplate jdbc;

	public DbSerialNumberGenerator(SysSerialNumberMapper serialMapper, DataSource dataSource) {
		super(serialMapper);
		this.jdbc = new JdbcTemplate(dataSource);
	}

	@Override
	@Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
	public List<String> generate(SerialNumberInfo info, int count) {
		List<LockedSerial> rows = jdbc.query(
			RuntimeSql.lockRow(DbDialects.current(), "sys_serial_number",
				"last_number, last_time", "code = ? AND is_deleted = 0"),
			(rs, n) -> {
				Object ln = rs.getObject("last_number");
				Timestamp lt = rs.getTimestamp("last_time");
				return new LockedSerial(ln == null ? null : ((Number) ln).longValue(),
					lt == null ? null : lt.toLocalDateTime());
			}, info.code());
		if (rows.isEmpty()) {
			throw new ServiceException("这个单号规则不存在。请刷新列表核对编码后再生成");
		}
		LockedSerial locked = rows.get(0);
		GenerateResult result = loop(locked.lastNumber(), locked.lastTime(), info, count);
		persist(result, count, false);
		return format(result, info);
	}

	private record LockedSerial(Long lastNumber, LocalDateTime lastTime) {
	}

	@Override
	public String type() {
		return "db";
	}
}
