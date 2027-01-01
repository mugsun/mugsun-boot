package com.mugsun.boot.datasource;

import com.mugsun.boot.cache.ReplicaInvalidations;
import com.mugsun.boot.cache.ReplicaInvalidations.Topic;
import org.springframework.beans.factory.annotation.Autowired;
import com.mugsun.boot.datasource.spi.TenantDatasourceConfig;
import com.mugsun.boot.datasource.spi.TenantDatasourceLookupPort;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.SqlDialect;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.datasource.FlexDataSource;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import com.mugsun.boot.datasource.spi.TenantDatasourceConfig.Revision;
import com.mybatisflex.core.datasource.DataSourceKey;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** 根据主库已提交的配置管理租户连接池。每次替换使用独立路由键，正在执行的请求可继续使用旧池。 */
@Component
public class TenantDataSourceRegistry {

	private static final Logger log = LoggerFactory.getLogger(TenantDataSourceRegistry.class);
	public static final String DEFAULT_KEY = "primary";
	public static final String KEY_PREFIX = "tenant_";
	/** 隔离策略：独立库 */
	public static final int ISOLATION_DATABASE = 1;
	/** 隔离策略：独立 schema（同库） */
	public static final int ISOLATION_SCHEMA = 2;
	/** 探活连接超时（毫秒） */
	private static final long PROBE_TIMEOUT_MS = 3000L;

	private final DataSource dataSource;
	private final TenantDatasourceLookupPort lookupPort;
	private final Map<String, Pool> activeTenants = new ConcurrentHashMap<>();
	private final ReentrantLock[] stripes = Stream.generate(ReentrantLock::new).limit(64).toArray(ReentrantLock[]::new);
	private final ReentrantLock registration = new ReentrantLock();
	private final AtomicLong generation = new AtomicLong();

	private static final class Pool {
		final Revision revision;
		final String key;
		final HikariDataSource source;
		int users;

		Pool(Revision revision, String key, HikariDataSource source) {
			this.revision = revision;
			this.key = key;
			this.source = source;
		}
	}

	private final ReplicaInvalidations invalidations;

	public TenantDataSourceRegistry(DataSource dataSource, TenantDatasourceLookupPort lookupPort) {
		this(dataSource, lookupPort, ReplicaInvalidations.local());
	}

	@Autowired
	public TenantDataSourceRegistry(DataSource dataSource, TenantDatasourceLookupPort lookupPort,
			ReplicaInvalidations invalidations) {
		this.invalidations = invalidations;
		this.dataSource = dataSource;
		this.lookupPort = lookupPort;
		invalidations.subscribe(this::invalidate);
	}

	@EventListener(ApplicationReadyEvent.class)
	public void loadAll() {
		lookupPort.encryptLegacyPasswords();
		reconcile();
	}

	public void changed(String tenantCode) {
		invalidations.publish(Topic.DATASOURCE, tenantCode);
	}

	/** 删除提交后按主库现状重查，旧消息不得注销同编号的新配置。 */
	public void unregister(String tenantCode) {
		changed(tenantCode);
	}

	private void invalidate(Topic topic, String code) {
		if (topic == Topic.DATASOURCE) {
			refresh(code);
		} else if (topic == Topic.CATCH_UP) {
			reconcile();
		}
	}

	@Scheduled(initialDelay = 30000, fixedDelay = 30000)
	public void reconcile() {
		Map<String, Revision> versions = primary(lookupPort::enabledVersions);
		Stream.concat(versions.keySet().stream(), activeTenants.keySet().stream()).distinct().forEach(code -> {
			Pool current = activeTenants.get(code);
			if (!available(current, versions.get(code))) {
				try {
					refresh(code);
				} catch (RuntimeException ex) {
					log.warn("独立数据源暂不可用，等待下轮重试");
				}
			}
		});
	}

	private static <T> T primary(Supplier<T> query) {
		return DataSourceKey.use(DEFAULT_KEY, query);
	}

	private ReentrantLock stripe(String code) {
		return stripes[Math.floorMod(code.hashCode(), stripes.length)];
	}

	private boolean available(Pool pool, Revision expected) {
		if (pool == null || !pool.revision.equals(expected) || pool.source.isClosed()) {
			return false;
		}
		registration.lock();
		try {
			return dataSource instanceof FlexDataSource flex && flex.getDataSourceMap().get(pool.key) == pool.source;
		} finally {
			registration.unlock();
		}
	}

	private void refresh(String code) {
		ReentrantLock lock = stripe(code);
		lock.lock();
		try {
			TenantDatasourceConfig cfg = primary(() -> lookupPort.findEnabled(code));
			Pool current = activeTenants.get(code);
			if (cfg == null) {
				retire(activeTenants.remove(code));
			} else if (!available(current, cfg.revision())) {
				register(cfg);
			}
		} finally {
			lock.unlock();
		}
	}

	/** 独立探活（不入池、不修改运行态），供保存前预检与测试连接接口复用；探活失败直接抛 ServiceException */
	public void testConnection(TenantDatasourceConfig cfg) {
		if (cfg == null) {
			throw new ServiceException("请填写数据库地址和账号后再测试连接");
		}
		String key = KEY_PREFIX + (cfg.tenantCode() == null || cfg.tenantCode().isBlank() ? "probe" : cfg.tenantCode());
		HikariDataSource ds = buildDataSource(cfg, key);
		SqlDialect dialect = DbDialects.ofUrl(cfg.dsUrl());
		try {
			probe(ds, key, isSchema(cfg) ? cfg.schemaName() : null, dialect);
		} finally {
			if (!ds.isClosed()) {
				ds.close();
			}
		}
	}

	/** 先探活、再挂载、最后发布。任一步失败均保留上一份完整映射。 */
	public void register(TenantDatasourceConfig cfg) {
		if (!(dataSource instanceof FlexDataSource flex)) {
			throw new TenantDatasourceUnavailableException();
		}
		String code = cfg.tenantCode();
		ReentrantLock lock = stripe(code);
		lock.lock();
		try {
			String key = KEY_PREFIX + code + "_" + generation.incrementAndGet();
			HikariDataSource ds = buildDataSource(cfg, key);
			try {
				probe(ds, key, isSchema(cfg) ? cfg.schemaName() : null, DbDialects.ofUrl(cfg.dsUrl()));
				registration.lock();
				try {
					flex.addDataSource(key, ds);
				} finally {
					registration.unlock();
				}
			} catch (RuntimeException ex) {
				ds.close();
				throw ex;
			}
			retire(activeTenants.put(code, new Pool(cfg.revision(), key, ds)));
		} finally {
			lock.unlock();
		}
	}

	HikariDataSource buildDataSource(TenantDatasourceConfig cfg, String key) {
		HikariDataSource ds = new HikariDataSource();
		// JDBC-RCE 防护：注入池前校验连接串，拦多方言高危参数/内嵌库 scheme（保护独立数据源攻击面）
		ds.setJdbcUrl(com.mugsun.boot.security.JdbcUrlValidator.validate(cfg.dsUrl()));
		ds.setUsername(cfg.dsUsername());
		ds.setPassword(cfg.dsPassword());
		ds.setMaximumPoolSize(5);
		ds.setPoolName(key);
		ds.setConnectionTimeout(PROBE_TIMEOUT_MS);
		// 懒初始化，探活时才真正建连，坏配置不在构造期阻塞
		ds.setInitializationFailTimeout(-1);
		// SCHEMA 隔离：专用池 connectionInitSql 按方言设 search_path / CURRENT_SCHEMA（随连接生命周期常驻，不泄漏）
		SqlDialect dialect = DbDialects.ofUrl(cfg.dsUrl());
		if (isSchema(cfg)) {
			ds.setConnectionInitSql(dialect.schemaInitSql(cfg.schemaName()));
		}
		return ds;
	}

	/** 探活：取一次连接并校验可用；SCHEMA 模式额外校验目标 schema 存在（PG SET search_path 对不存在 schema 不报错，需显式核验）；失败即关闭并抛异常，杜绝坏源污染运行池 */
	private void probe(HikariDataSource ds, String key, String schemaName, SqlDialect dialect) {
		try (Connection c = ds.getConnection()) {
			if (!c.isValid((int) (PROBE_TIMEOUT_MS / 1000))) {
				throw new ServiceException("数据源探活失败：连接不可用");
			}
			if (schemaName != null) {
				try (var ps = c.prepareStatement(dialect.schemaExistsSql())) {
					ps.setString(1, schemaName);
					try (var rs = ps.executeQuery()) {
						if (!rs.next()) {
							throw new ServiceException(I18n.get("目标 schema 不存在：{0}", schemaName));
						}
					}
				}
			}
		} catch (ServiceException e) {
			ds.close();
			throw e;
		} catch (Exception e) {
			ds.close();
			log.warn("租户数据源探活失败 {}", e.getClass().getSimpleName());
			throw new ServiceException("数据库连接失败，请核对连接地址、账号与密码，并确认数据库服务已启动后重试");
		}
	}

	private boolean isSchema(TenantDatasourceConfig cfg) {
		return Integer.valueOf(ISOLATION_SCHEMA).equals(cfg.isolationType())
			&& cfg.schemaName() != null && !cfg.schemaName().isBlank();
	}

	private void retire(Pool pool) {
		if (pool == null || pool.users != 0) {
			return;
		}
		registration.lock();
		try {
			((FlexDataSource) dataSource).removeDatasource(pool.key);
		} finally {
			registration.unlock();
			pool.source.close();
		}
	}

	/** 路由前核实版本，包括尚未收到首次启用通知的副本。主库查询失败时也不猜测共享路由。 */
	public String resolveDsKey(String code) {
		try (Route route = acquire(code)) {
			return route.key();
		}
	}

	Route acquire(String code) {
		if (code == null || code.isBlank()) {
			return new Route(code, null);
		}
		ReentrantLock lock = stripe(code);
		lock.lock();
		try {
			Revision expected = primary(() -> lookupPort.enabledVersion(code));
			Pool pool = activeTenants.get(code);
			if (expected == null) {
				retire(activeTenants.remove(code));
				return new Route(code, null);
			}
			if (!available(pool, expected)) {
				refresh(code);
				pool = activeTenants.get(code);
			}
			if (pool == null || !available(pool, pool.revision)) {
				throw new TenantDatasourceUnavailableException();
			}
			pool.users++;
			return new Route(code, pool);
		} catch (RuntimeException ex) {
			throw new TenantDatasourceUnavailableException();
		} finally {
			lock.unlock();
		}
	}

	final class Route implements AutoCloseable {
		private final String code;
		private final Pool pool;

		Route(String code, Pool pool) {
			this.code = code;
			this.pool = pool;
		}

		String key() {
			return pool == null ? DEFAULT_KEY : pool.key;
		}

		@Override
		public void close() {
			if (pool != null) {
				ReentrantLock lock = stripe(code);
				lock.lock();
				try {
					pool.users--;
					if (activeTenants.get(code) != pool) {
						retire(pool);
					}
				} finally {
					lock.unlock();
				}
			}
		}
	}
}
