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
 * 已灌过 0.1 基线的库不会重跑脚本。这里补变更记录的操作类型、请求方法和来源地址，已有则跳过。
 */
@Component
@Order(0)
@ConditionalOnNotDemo
public class DataAuditSchemaRunner implements CommandLineRunner {

	private final DataSource dataSource;

	public DataAuditSchemaRunner(DataSource dataSource) {
		this.dataSource = dataSource;
	}

	@Override
	public void run(String... args) throws Exception {
		try (Connection connection = dataSource.getConnection()) {
			// 四列各自判断、各自补：只看 action 在不在的话，第一次补到一半失败退出后，
			// 半成品会被当成已完成，剩下三列永远补不上，写审计时带这三列直接失败、变更审计静默丢失
			boolean dameng = isDameng(connection);
			String add = dameng ? "ADD " : "ADD COLUMN ";
			if (!columnExists(connection, "sys_data_audit", "action")) {
				execute(connection, "ALTER TABLE sys_data_audit " + add + "action VARCHAR(16)");
			}
			if (!columnExists(connection, "sys_data_audit", "http_method")) {
				execute(connection, "ALTER TABLE sys_data_audit " + add + "http_method VARCHAR(16)");
			}
			if (!columnExists(connection, "sys_data_audit", "request_path")) {
				execute(connection, "ALTER TABLE sys_data_audit " + add + "request_path VARCHAR(255)");
			}
			if (!columnExists(connection, "sys_data_audit", "client_ip")) {
				execute(connection, "ALTER TABLE sys_data_audit " + add + "client_ip VARCHAR(64)");
			}
		}
	}

	private static boolean isDameng(Connection connection) throws Exception {
		String product = connection.getMetaData().getDatabaseProductName();
		return product != null && product.toLowerCase().contains("dm");
	}

	private static boolean columnExists(Connection connection, String table, String column) throws Exception {
		DatabaseMetaData meta = connection.getMetaData();
		return has(meta, table, column) || has(meta, table.toUpperCase(), column.toUpperCase());
	}

	private static boolean has(DatabaseMetaData meta, String table, String column) throws Exception {
		try (ResultSet rs = meta.getColumns(null, null, table, column)) {
			return rs.next();
		}
	}

	private static void execute(Connection connection, String sql) throws Exception {
		try (Statement statement = connection.createStatement()) {
			statement.execute(sql);
		}
	}
}
