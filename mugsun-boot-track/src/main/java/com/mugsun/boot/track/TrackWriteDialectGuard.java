package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/** 建库后、消费线程启动前检查实际路由的连接，不能用主库方言或未知方言的默认值推断可写。 */
@Component
@DependsOn("trackFlywayInitializer")
public class TrackWriteDialectGuard {

	static final String UNSUPPORTED = "埋点写入仅支持 PostgreSQL，尚不支持 MySQL。请将 TRACK_JDBC_URL 指向独立 PostgreSQL 或设置 mugsun.track.enabled=false";

	public TrackWriteDialectGuard(DataSource dataSource) throws SQLException {
		if (dataSource instanceof FlexDataSource flex
			&& !flex.getDataSourceMap().containsKey(TrackConstants.DS_KEY)) {
			throw new IllegalStateException("未配置 track 数据源。" + UNSUPPORTED);
		}
		DataSourceKey.use(TrackConstants.DS_KEY);
		try (Connection connection = dataSource.getConnection()) {
			var metadata = connection.getMetaData();
			if (metadata == null || !"PostgreSQL".equalsIgnoreCase(metadata.getDatabaseProductName())) {
				throw new IllegalStateException(UNSUPPORTED);
			}
		} finally {
			DataSourceKey.clear();
		}
	}
}
