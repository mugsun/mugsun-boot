package com.mugsun.boot.config;

import com.mugsun.boot.demo.ConditionalOnNotDemo;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 启动期兜底建表：节假日与调休补班配置表（已有则跳过）。
 */
@Component
@Order(0)
@ConditionalOnNotDemo
public class HolidaySchemaRunner implements CommandLineRunner {

	private final DataSource dataSource;

	public HolidaySchemaRunner(DataSource dataSource) {
		this.dataSource = dataSource;
	}

	@Override
	public void run(String... args) throws Exception {
		try (Connection connection = dataSource.getConnection()) {
			boolean dameng = isDameng(connection);
			if (!tableExists(connection, "sys_holiday")) {
				execute(connection, holidayDdl(dameng));
			}
		}
	}

	private static boolean isDameng(Connection connection) throws Exception {
		String product = connection.getMetaData().getDatabaseProductName();
		return product != null && product.toLowerCase().contains("dm");
	}

	private static boolean tableExists(Connection connection, String table) throws Exception {
		DatabaseMetaData meta = connection.getMetaData();
		return exists(meta, table) || exists(meta, table.toUpperCase());
	}

	private static boolean exists(DatabaseMetaData meta, String table) throws Exception {
		try (ResultSet rs = meta.getTables(null, null, table, new String[]{"TABLE"})) {
			return rs.next();
		}
	}

	private static void execute(Connection connection, String sql) throws Exception {
		try (Statement statement = connection.createStatement()) {
			statement.execute(sql);
		}
	}

	private static String holidayDdl(boolean dameng) {
		String deleted = dameng ? "INT DEFAULT 0 NOT NULL" : "INT NOT NULL DEFAULT 0";
		return "CREATE TABLE sys_holiday ("
			+ "id BIGINT PRIMARY KEY,"
			+ "holiday_date DATE NOT NULL,"
			+ "holiday_year INT NOT NULL,"
			+ "holiday_name VARCHAR(64) NOT NULL,"
			+ "day_type VARCHAR(16) NOT NULL,"
			+ "remark VARCHAR(255),"
			+ "create_time TIMESTAMP,"
			+ "update_time TIMESTAMP,"
			+ "is_deleted " + deleted
			+ ")";
	}
}
