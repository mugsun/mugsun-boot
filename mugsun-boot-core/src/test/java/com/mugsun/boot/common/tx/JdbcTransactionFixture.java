package com.mugsun.boot.common.tx;

import com.mybatisflex.core.tenant.TenantFactory;
import com.mybatisflex.core.tenant.TenantManager;
import com.mybatisflex.spring.FlexSqlSessionFactoryBean;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/** 独立内存库，真实 Flex Mapper + Spring 事务代理，不启动应用或外部容器。 */
public final class JdbcTransactionFixture implements AutoCloseable {

	public static final String AUDIT = "id bigint primary key, create_time timestamp, update_time timestamp,"
		+ " is_deleted int default 0 not null";
	private final SqlSessionTemplate session;
	private final TenantFactory previousTenantFactory;
	public final JdbcTemplate jdbc;
	public final DataSourceTransactionManager manager;
	public final TransactionTemplate tx;

	public JdbcTransactionFixture() throws Exception {
		this.previousTenantFactory = TenantManager.getTenantFactory();
		TenantManager.setTenantFactory(null);
		var factory = new FlexSqlSessionFactoryBean();
		factory.setDataSource(new DriverManagerDataSource(
			"jdbc:h2:mem:" + UUID.randomUUID()
				+ ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000"));
		factory.setTransactionFactory(new SpringManagedTransactionFactory());
		SqlSessionFactory sessions = factory.getObject();
		session = new SqlSessionTemplate(sessions);
		var source = sessions.getConfiguration().getEnvironment().getDataSource();
		jdbc = new JdbcTemplate(source);
		manager = new DataSourceTransactionManager(source);
		tx = new TransactionTemplate(manager);
	}

	public <T> T mapper(Class<T> type) {
		session.getConfiguration().addMapper(type);
		return session.getMapper(type);
	}

	@SuppressWarnings("unchecked")
	public <T> T transactional(T service) {
		TransactionInterceptor interceptor = new TransactionInterceptor();
		interceptor.setTransactionManager(manager);
		interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
		ProxyFactory factory = new ProxyFactory(service);
		factory.setProxyTargetClass(true);
		factory.addAdvice(interceptor);
		return (T) factory.getProxy();
	}

	@Override
	public void close() {
		try {
			jdbc.execute("SHUTDOWN");
		} finally {
			TenantManager.setTenantFactory(previousTenantFactory);
		}
	}
}
