package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.SqlDialect;
import com.mybatisflex.core.datasource.FlexDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.Locale;

/**
 * 埋点库方言适配：按 JDBC URL / DataSource / Connection 识别方言族，
 * 自动切换 Flyway 迁移目录（MySQL 8 非分区目录 vs PG/金仓/openGauss 分区目录），
 * 并为分区维护与时间线分区索引任务提供方言门禁（MySQL 非分区模式安全跳过 PG 分区 DDL）。
 */
public final class TrackSchemaAdapter {

	private TrackSchemaAdapter() {
	}

	/** 按 JDBC URL 归族（委托 {@link DbDialects#ofUrl(String)}；未知/空回退 PG） */
	public static SqlDialect dialectOfUrl(String jdbcUrl) {
		return DbDialects.ofUrl(jdbcUrl);
	}

	/** 该 JDBC URL 是否为 MySQL 兼容族（MySQL / MariaDB / OceanBase MySQL 等） */
	public static boolean isMysqlUrl(String jdbcUrl) {
		return DbDialects.ofUrl(jdbcUrl) == SqlDialect.MYSQL;
	}

	/**
	 * 该数据源是否为 MySQL 兼容族；若为 {@link FlexDataSource} 则优先检查 {@code track} 子数据源，
	 * 避免混合部署下误读 primary 数据源方言。
	 */
	public static boolean isMysql(DataSource dataSource) {
		if (dataSource == null) {
			return false;
		}
		if (dataSource instanceof FlexDataSource flex) {
			DataSource trackDs = flex.getDataSourceMap().get(TrackConstants.DS_KEY);
			if (trackDs != null) {
				return DbDialects.of(trackDs) == SqlDialect.MYSQL;
			}
		}
		return DbDialects.of(dataSource) == SqlDialect.MYSQL;
	}

	/** 该 JDBC 连接是否为 MySQL 兼容族（优先解析 URL，缺失时按 DatabaseProductName 兜底） */
	public static boolean isMysql(Connection conn) {
		if (conn == null) {
			return false;
		}
		try {
			DatabaseMetaData meta = conn.getMetaData();
			if (meta == null) {
				return false;
			}
			String url = meta.getURL();
			if (url != null && !url.isBlank()) {
				return DbDialects.ofUrl(url) == SqlDialect.MYSQL;
			}
			String product = meta.getDatabaseProductName();
			if (product != null) {
				String lower = product.toLowerCase(Locale.ROOT);
				return lower.contains("mysql") || lower.contains("mariadb");
			}
		} catch (Exception ignored) {
			// 元数据不可读时回退 PG 主路径
		}
		return false;
	}

	/**
	 * 解析埋点库 Flyway 迁移目录：
	 * MySQL 族返回 {@value TrackConstants#FLYWAY_LOCATIONS_MYSQL}，
	 * PG / 金仓 / openGauss 及缺省返回 {@value TrackConstants#FLYWAY_LOCATIONS}。
	 */
	public static String flywayLocations(String jdbcUrl) {
		return isMysqlUrl(jdbcUrl)
			? TrackConstants.FLYWAY_LOCATIONS_MYSQL
			: TrackConstants.FLYWAY_LOCATIONS;
	}

	/** 是否应执行 PG 分区维护 DDL（CREATE TABLE ... PARTITION OF / DETACH / pg_inherits）：MySQL 非分区模式返回 false */
	public static boolean supportsPartitionDdl(String jdbcUrl) {
		return !isMysqlUrl(jdbcUrl);
	}

	/** 按数据源判定是否应执行 PG 分区维护 DDL */
	public static boolean supportsPartitionDdl(DataSource dataSource) {
		return !isMysql(dataSource);
	}

	/** 按 JDBC 连接判定是否应执行 PG 分区维护 DDL */
	public static boolean supportsPartitionDdl(Connection conn) {
		return !isMysql(conn);
	}
}
