package com.mugsun.boot.gis;

import cn.hutool.crypto.digest.DigestUtil;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** 独立 PostGIS 测试库里的最小正文表，直接应用生产 V20。 */
final class GisReplicaFixture {

	static void create(JdbcTemplate jdbc) {
		jdbc.execute("CREATE TABLE gis_layer (id bigint PRIMARY KEY, tenant_id varchar(12), name varchar,"
			+ " kind varchar, feature_count int, data_json text, is_deleted int default 0)");
		try {
			jdbc.execute(new ClassPathResource("db/migration/V20__gis_feature_digest.sql")
				.getContentAsString(StandardCharsets.UTF_8));
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	static void save(JdbcTemplate jdbc, long id, String tenant, String data, int count) {
		String digest = DigestUtil.sha256Hex(data);
		jdbc.update("INSERT INTO gis_layer(id, tenant_id, kind, data_json, feature_count, source_digest)"
			+ " VALUES (?, ?, ?, ?, ?, ?)"
			+ " ON CONFLICT (id) DO UPDATE SET data_json = EXCLUDED.data_json, feature_count = EXCLUDED.feature_count,"
			+ " source_digest = EXCLUDED.source_digest, feature_digest = 'pending'",
			id, tenant, GisConstants.KIND_VECTOR, data, count, digest);
	}
}
