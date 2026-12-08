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
 * 启动期兜底建表：动态限流规则与触发日志表（已有则跳过）。
 */
@Component
@Order(0)
@ConditionalOnNotDemo
public class RateLimitSchemaRunner implements CommandLineRunner {

	private final DataSource dataSource;

	public RateLimitSchemaRunner(DataSource dataSource) {
		this.dataSource = dataSource;
	}

	@Override
	public void run(String... args) throws Exception {
		try (Connection connection = dataSource.getConnection()) {
			boolean dameng = isDameng(connection);
			if (!tableExists(connection, "sys_rate_limit")) {
				execute(connection, ruleDdl(dameng));
			}
			if (!tableExists(connection, "sys_rate_limit_log")) {
				execute(connection, logDdl(dameng));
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

	private static String ruleDdl(boolean dameng) {
		String method = dameng ? "VARCHAR(16) DEFAULT 'ALL' NOT NULL" : "VARCHAR(16) NOT NULL DEFAULT 'ALL'";
		String limitType = dameng ? "VARCHAR(16) DEFAULT 'IP' NOT NULL" : "VARCHAR(16) NOT NULL DEFAULT 'IP'";
		String status = dameng ? "INT DEFAULT 1 NOT NULL" : "INT NOT NULL DEFAULT 1";
		String deleted = dameng ? "INT DEFAULT 0 NOT NULL" : "INT NOT NULL DEFAULT 0";
		return "CREATE TABLE sys_rate_limit ("
			+ "id BIGINT PRIMARY KEY,"
			+ "rule_name VARCHAR(64) NOT NULL,"
			+ "rule_code VARCHAR(64) NOT NULL,"
			+ "path_pattern VARCHAR(128) NOT NULL,"
			+ "http_method " + method + ","
			+ "limit_type " + limitType + ","
			+ "limit_count INT NOT NULL,"
			+ "window_seconds INT NOT NULL,"
			+ "status " + status + ","
			+ "remark VARCHAR(255),"
			+ "create_time TIMESTAMP,"
			+ "update_time TIMESTAMP,"
			+ "is_deleted " + deleted
			+ ")";
	}

	private static String logDdl(boolean dameng) {
		String deleted = dameng ? "INT DEFAULT 0 NOT NULL" : "INT NOT NULL DEFAULT 0";
		return "CREATE TABLE sys_rate_limit_log ("
			+ "id BIGINT PRIMARY KEY,"
			+ "rule_id BIGINT,"
			+ "rule_code VARCHAR(64),"
			+ "rule_name VARCHAR(64),"
			+ "request_path VARCHAR(255),"
			+ "http_method VARCHAR(16),"
			+ "limit_type VARCHAR(16),"
			+ "limit_key VARCHAR(128),"
			+ "client_ip VARCHAR(64),"
			+ "user_id BIGINT,"
			+ "tenant_id VARCHAR(32),"
			+ "limit_count INT,"
			+ "window_seconds INT,"
			+ "user_agent VARCHAR(255),"
			+ "create_time TIMESTAMP,"
			+ "update_time TIMESTAMP,"
			+ "is_deleted " + deleted
			+ ")";
	}
}
