package com.mugsun.boot.gis;

import cn.hutool.crypto.digest.DigestUtil;
import com.mugsun.boot.gis.entity.GisLayer;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 要素行写入：把图层的 GeoJSON FeatureCollection 拆成 {@code gis_feature} 一要素一行。
 *
 * <p>要素行是 {@code gis_layer.data_json} 的<b>加速副本</b>，不是唯一真相——写失败只影响空间查询
 * 是否能下沉，不影响图层本身的读写。所以这里所有异常都吞掉转日志，绝不让它冒到保存图层的请求上。
 */
@Component
public class GisFeatureStore {

	private static final Logger log = LoggerFactory.getLogger(GisFeatureStore.class);

	/** 分批插入，单批太大时 PG 的参数上限与内存都不划算 */
	private static final int BATCH = 500;
	public static final String PENDING = "pending";
	private static final String SOURCE_DIGEST = "encode(sha256(convert_to(l.data_json, 'UTF8')), 'hex')";

	private static final String INSERT = "INSERT INTO gis_feature"
		+ " (tenant_id, layer_id, geom, props_json, create_time, update_time, is_deleted)"
		+ " VALUES (?, ?, ST_SetSRID(ST_GeomFromGeoJSON(?), 4326), ?, now(), now(), 0)";

	private final GisSpatialSupport support;
	private final ObjectMapper objectMapper;
	private volatile DataSourceTransactionManager txManager;

	public GisFeatureStore(GisSpatialSupport support, ObjectMapper objectMapper) {
		this.support = support;
		this.objectMapper = objectMapper;
	}

	/** 副本快照就绪结果：附带当前已对齐的正文摘要，供瓦片生成 ETag 与条件缓存 */
	public record ReadyResult<T>(String digest, T value) {
	}

	/** PostGIS 是否可用（不可用时 sync 返回 -1 是预期降级，不算失败） */
	public boolean available() {
		return support.available();
	}

	/**
	 * 重建某图层的要素行（先清后插）。返回实际落库的要素数，不支持或失败返回 -1。
	 */
	public int sync(Long layerId, String tenantId, String kind, String dataJson) {
		return sync(layerId, tenantId, kind, dataJson, false);
	}

	/** 只回填升级前尚无标记的图层。并发请求等到行锁后复用已完成的重建。 */
	public int backfillIfEmpty(Long layerId, String tenantId, String kind, String dataJson) {
		return sync(layerId, tenantId, kind, dataJson, true);
	}

	private DataSourceTransactionManager txManager() {
		DataSourceTransactionManager mgr = txManager;
		if (mgr == null) {
			mgr = new DataSourceTransactionManager(support.jdbc().getDataSource());
			txManager = mgr;
		}
		return mgr;
	}

	private TransactionTemplate transaction() {
		return new TransactionTemplate(txManager());
	}

	private int sync(Long layerId, String tenantId, String kind, String dataJson, boolean backfill) {
		if (layerId == null || !support.available() || !indexable(kind) || dataJson == null) {
			return -1;
		}
		try {
			List<Object[]> rows = rows(layerId, tenantId, dataJson);
			String digest = DigestUtil.sha256Hex(dataJson);
			Integer ok = transaction().execute(status -> support.jdbc().execute(
				(ConnectionCallback<Integer>) conn -> rebuild(conn, layerId, tenantId, kind, digest, rows, backfill)));
			if (ok != null && ok >= 0 && ok < rows.size()) {
				log.warn("图层 {} 要素行写入 {}/{}，副本未就绪", layerId, ok, rows.size());
			}
			return ok == null ? -1 : ok;
		} catch (Exception e) {
			log.warn("图层 {} 要素行同步失败，空间查询将回落 Java 侧：{}", layerId, e.getClass().getSimpleName());
			return -1;
		}
	}

	/** 正文行锁同时串行化保存、回填和重建。过期请求拿到锁后不能清除新副本。 */
	private static boolean sameDigest(String a, String b) {
		return a != null && b != null
			&& MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
	}

	private int rebuild(Connection conn, Long layerId, String tenantId, String kind, String digest,
						List<Object[]> rows, boolean backfill) throws SQLException {
		int expected;
		try (PreparedStatement lock = conn.prepareStatement(
			"SELECT l.feature_count, l.source_digest, l.feature_digest FROM gis_layer l WHERE l.id = ? AND l.is_deleted = 0"
				+ " AND l.tenant_id IS NOT DISTINCT FROM ? AND l.kind = ?"
				+ " AND (l.source_digest = ? OR (l.source_digest IS NULL AND " + SOURCE_DIGEST + " = ?)) FOR UPDATE")) {
			lock.setLong(1, layerId);
			lock.setString(2, tenantId);
			lock.setString(3, kind);
			lock.setString(4, digest);
			lock.setString(5, digest);
			try (ResultSet rs = lock.executeQuery()) {
				if (!rs.next()) {
					return -1;
				}
				expected = rs.getInt(1);
				String previousSource = rs.getString(2);
				String previousFeature = rs.getString(3);
				if (backfill && previousFeature != null) {
					return sameDigest(digest, previousFeature) && sameDigest(digest, previousSource)
						&& countInTx(conn, layerId) == expected ? expected : -1;
				}
			}
		}
		try (PreparedStatement del = conn.prepareStatement("DELETE FROM gis_feature WHERE layer_id = ?")) {
			del.setLong(1, layerId);
			del.executeUpdate();
		}
		int ok = insertRows(conn, rows);
		boolean complete = ok == expected && rows.size() == expected && countInTx(conn, layerId) == expected;
		try (PreparedStatement mark = conn.prepareStatement(
			"UPDATE gis_layer SET source_digest = ?, feature_digest = ? WHERE id = ?")) {
			mark.setString(1, digest);
			mark.setString(2, complete ? digest : PENDING);
			mark.setLong(3, layerId);
			if (mark.executeUpdate() != 1) {
				throw new SQLException("图层副本标记写入失败");
			}
		}
		return ok;
	}

	/** 校验与实际读取在同一 PG 快照中，避免校验通过后并发重建替换结果。null 表示不能使用副本。 */
	public <T> T readReady(GisLayer layer, Supplier<T> query) {
		ReadyResult<T> res = readReadyWithDigest(layer, digest -> query.get());
		return res == null ? null : res.value();
	}

	/**
	 * 轻量副本就绪校验（O(1) 主键投影比对 {@code feature_digest = source_digest}，零 data_json TOAST 读取、
	 * 零逐片 SHA-256、零 COUNT(*)），校验通过后在同一 REPEATABLE READ 快照内执行 {@code query} 并回传摘要。
	 */
	public <T> ReadyResult<T> readReadyWithDigest(GisLayer layer, Function<String, T> query) {
		Integer expected = layer.getFeatureCount();
		if (!available() || layer.getId() == null || expected == null || expected < 0) {
			return null;
		}
		if (layer.getFeatureDigest() == null) {
			if (layer.getDataJson() == null || backfillIfEmpty(
				layer.getId(), layer.getTenantId(), layer.getKind(), layer.getDataJson()) != expected) {
				return null;
			}
		}
		TransactionTemplate snapshot = transaction();
		snapshot.setReadOnly(true);
		snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		String expectedSource = layer.getSourceDigest();
		try {
			return snapshot.execute(status -> {
				List<String> digests;
				if (expectedSource != null && !expectedSource.isBlank()) {
					digests = support.jdbc().queryForList(
						"SELECT l.feature_digest FROM gis_layer l WHERE l.id = ? AND l.is_deleted = 0"
							+ " AND l.tenant_id IS NOT DISTINCT FROM ? AND l.kind = ? AND l.feature_count = ?"
							+ " AND l.source_digest = ? AND l.feature_digest = l.source_digest",
						String.class, layer.getId(), layer.getTenantId(), layer.getKind(), expected, expectedSource);
				} else {
					digests = support.jdbc().queryForList(
						"SELECT l.feature_digest FROM gis_layer l WHERE l.id = ? AND l.is_deleted = 0"
							+ " AND l.tenant_id IS NOT DISTINCT FROM ? AND l.kind = ? AND l.feature_count = ?"
							+ " AND l.source_digest IS NOT NULL AND l.feature_digest = l.source_digest",
						String.class, layer.getId(), layer.getTenantId(), layer.getKind(), expected);
				}
				if (digests.isEmpty()) {
					return null;
				}
				String readyDigest = digests.get(0);
				return new ReadyResult<>(readyDigest, query.apply(readyDigest));
			});
		} catch (DataAccessException | TransactionException e) {
			log.warn("图层 {} 空间副本读取失败：{}", layer.getId(), e.getClass().getSimpleName());
			return null;
		}
	}

	private static int countInTx(Connection conn, Long layerId) throws SQLException {
		try (PreparedStatement ps = conn.prepareStatement(
			"SELECT count(*) FROM gis_feature WHERE layer_id = ? AND is_deleted = 0")) {
			ps.setLong(1, layerId);
			try (ResultSet rs = ps.executeQuery()) {
				return rs.next() ? rs.getInt(1) : 0;
			}
		}
	}

	/**
	 * 分批插入。批内只要有一个几何被 PostGIS 判非法，整批会失败并把事务标记为异常，
	 * 后续语句全都执行不了——所以每批前打保存点，失败就回到保存点再逐行救数据。
	 */
	private int insertRows(Connection conn, List<Object[]> rows) throws SQLException {
		int ok = 0;
		for (int from = 0; from < rows.size(); from += BATCH) {
			List<Object[]> chunk = rows.subList(from, Math.min(rows.size(), from + BATCH));
			Savepoint sp = conn.setSavepoint();
			try (PreparedStatement ps = conn.prepareStatement(INSERT)) {
				for (Object[] row : chunk) {
					bind(ps, row);
					ps.addBatch();
				}
				ps.executeBatch();
				ok += chunk.size();
			} catch (SQLException batchFailed) {
				conn.rollback(sp);
				ok += insertOneByOne(conn, chunk);
			}
		}
		return ok;
	}

	private int insertOneByOne(Connection conn, List<Object[]> chunk) throws SQLException {
		int ok = 0;
		for (Object[] row : chunk) {
			Savepoint sp = conn.setSavepoint();
			try (PreparedStatement ps = conn.prepareStatement(INSERT)) {
				bind(ps, row);
				ps.executeUpdate();
				ok++;
			} catch (SQLException ignored) {
				// 单个要素几何非法，回到保存点跳过即可，不影响其余要素
				conn.rollback(sp);
			}
		}
		return ok;
	}

	private static void bind(PreparedStatement ps, Object[] row) throws SQLException {
		ps.setString(1, (String) row[0]);
		ps.setLong(2, (Long) row[1]);
		ps.setString(3, (String) row[2]);
		ps.setString(4, (String) row[3]);
	}

	public void dropLayer(Long layerId) {
		if (layerId == null || !support.available()) {
			return;
		}
		try {
			support.jdbc().update("DELETE FROM gis_feature WHERE layer_id = ?", layerId);
		} catch (Exception e) {
			log.warn("图层 {} 要素行清理失败：{}", layerId, e.getMessage());
		}
	}

	/** 仅供统计；是否允许读取副本统一由 readReady 判断。 */
	public int count(Long layerId) {
		if (layerId == null || !support.available()) {
			return -1;
		}
		try {
			Integer n = support.jdbc().queryForObject(
				"SELECT count(*) FROM gis_feature WHERE layer_id = ? AND is_deleted = 0", Integer.class, layerId);
			return n == null ? 0 : n;
		} catch (Exception e) {
			return -1;
		}
	}

	/**
	 * 副本对账：要素行是 data_json 的加速副本，写失败只记日志不报错，所以必须能主动查出漂移的图层
	 * （正文版本失配、行数不一致或尚未回填）。
	 *
	 * <p>只看可索引图层；几何非法的要素本就插不进去，所以差值不一定是故障，但需要被看见。
	 * 返回按差值绝对值从大到小，最多 limit 条。
	 */
	public List<Map<String, Object>> drift(int limit) {
		if (!support.available()) {
			return List.of();
		}
		int cap = limit <= 0 ? 50 : Math.min(limit, 500);
		// 只对账当前租户的图层：这条查询走原生 JDBC 不经过租户条件，不加 tenant_id 的话
		// 持 gis:layer:list 的人能列出别租户图层 id、名称与行数差。平台超管「查看全部」
		// 时 current 为空，保留全量（那是超管的既有语义）。
		String tenant = com.mugsun.boot.tenant.TenantContext.current();
		List<Object> params = new ArrayList<>(List.of(GisConstants.KIND_VECTOR, GisConstants.KIND_HEATMAP));
		String tenantSql = "";
		if (tenant != null) {
			tenantSql = " AND l.tenant_id = ?";
			params.add(tenant);
		}
		String sql = "SELECT l.id, l.name, l.kind, coalesce(l.feature_count, 0) AS expected,"
			+ " (SELECT count(*) FROM gis_feature f WHERE f.layer_id = l.id AND f.is_deleted = 0) AS actual"
			+ " FROM gis_layer l WHERE l.is_deleted = 0 AND l.kind IN (?, ?)" + tenantSql
			+ " AND (l.source_digest IS NULL OR l.feature_digest IS DISTINCT FROM l.source_digest"
			+ " OR l.feature_digest IS DISTINCT FROM " + SOURCE_DIGEST
			+ " OR coalesce(l.feature_count, 0) <> (SELECT count(*) FROM gis_feature f"
			+ " WHERE f.layer_id = l.id AND f.is_deleted = 0))"
			+ " ORDER BY abs(coalesce(l.feature_count, 0) - (SELECT count(*) FROM gis_feature f"
			+ " WHERE f.layer_id = l.id AND f.is_deleted = 0)) DESC LIMIT " + cap;
		try {
			List<Map<String, Object>> rows = support.jdbc().queryForList(sql, params.toArray());
			List<Map<String, Object>> out = new ArrayList<>(rows.size());
			for (Map<String, Object> row : rows) {
				long expected = row.get("expected") instanceof Number n ? n.longValue() : 0L;
				long actual = row.get("actual") instanceof Number n ? n.longValue() : 0L;
				Map<String, Object> item = new java.util.LinkedHashMap<>();
				item.put("layerId", row.get("id"));
				item.put("name", row.get("name"));
				item.put("kind", row.get("kind"));
				item.put("expected", expected);
				item.put("actual", actual);
				// 等量换坐标也属于漂移，需重存图层重建
				item.put("reason", actual == 0 ? "missing" : "mismatch");
				out.add(item);
			}
			return out;
		} catch (Exception e) {
			log.warn("要素行对账失败：{}", e.getMessage());
			return List.of();
		}
	}

	/** 只有矢量与热力图层有要素；栅格与三维切片存的是服务地址，没有几何可索引 */
	public static boolean indexable(String kind) {
		return GisConstants.KIND_VECTOR.equals(kind) || GisConstants.KIND_HEATMAP.equals(kind);
	}

	private List<Object[]> rows(Long layerId, String tenantId, String dataJson) throws Exception {
		Map<?, ?> collection = objectMapper.readValue(dataJson, Map.class);
		Object feats = collection.get("features");
		List<Object[]> rows = new ArrayList<>();
		if (!(feats instanceof List<?> list)) {
			return rows;
		}
		for (Object item : list) {
			if (!(item instanceof Map<?, ?> feat)) {
				continue;
			}
			Object geom = feat.get("geometry");
			if (!(geom instanceof Map<?, ?> g) || g.get("type") == null || g.get("coordinates") == null) {
				continue;
			}
			String geomJson = objectMapper.writeValueAsString(g);
			Object props = feat.get("properties");
			String propsJson = props == null ? null : objectMapper.writeValueAsString(props);
			rows.add(new Object[] { tenantId, layerId, geomJson, propsJson });
		}
		return rows;
	}
}
