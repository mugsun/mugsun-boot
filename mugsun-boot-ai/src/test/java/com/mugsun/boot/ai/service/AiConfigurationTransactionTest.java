package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.entity.AiModel;
import com.mugsun.boot.ai.mapper.AiDatasetMapper;
import com.mugsun.boot.ai.mapper.AiDatasetTableMapper;
import com.mugsun.boot.ai.mapper.AiMcpToolMapper;
import com.mugsun.boot.ai.mapper.AiModelMapper;
import com.mugsun.boot.ai.support.AiLlmClient;
import com.mugsun.boot.ai.support.AiOutboundProperties;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class AiConfigurationTransactionTest {

	private final AiModuleService module = mock(AiModuleService.class);
	private JdbcTransactionFixture db;

	@BeforeEach
	void setup() throws Exception {
		db = new JdbcTransactionFixture();
		String ddl = new ClassPathResource("db/migration/V1__baseline.sql").getContentAsString(StandardCharsets.UTF_8);
		for (String name : List.of("ai_dataset", "ai_dataset_table", "ai_mcp_tool", "ai_model")) {
			var matcher = Pattern.compile("CREATE TABLE IF NOT EXISTS " + name + " [^;]+;").matcher(ddl);
			assertThat(matcher.find()).as(name).isTrue();
			db.jdbc.execute(matcher.group());
		}
	}

	@AfterEach
	void close() {
		db.close();
	}

	@Test
	void slowProbeCannotCarryAnotherTypesDefaultBackIntoChat() throws Exception {
		var client = mock(AiLlmClient.class);
		var models = db.transactional(new AiModelBizService(module, db.mapper(AiModelMapper.class),
			client, mock(AiOutboundProperties.class)));
		db.jdbc.update("""
			insert into ai_model(id,tenant_id,model_name,model_type,activate_flag,default_flag) values
			(1,'one','first','chat',1,1),(2,'one','second','chat',1,0)
			""");
		var probing = new CountDownLatch(1);
		var resume = new CountDownLatch(1);
		var slowEdit = modelEdit("chat");
		doAnswer(call -> {
			if (call.getArgument(0) == slowEdit) {
				probing.countDown();
				assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
			}
			return true;
		}).when(client).probe(any(AiModel.class));
		try (var executor = Executors.newSingleThreadExecutor()) {
			var slow = executor.submit(() -> models.submit(slowEdit));
			try {
				assertThat(probing.await(5, TimeUnit.SECONDS)).isTrue();
				models.submit(modelEdit("embedding"));
				models.setDefault(2L);
			} finally {
				resume.countDown();
			}
			assertThatThrownBy(() -> slow.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(ServiceException.class);
		}
		String defaults = "select model_type from ai_model where default_flag=1 order by id";
		assertThat(db.jdbc.queryForList(defaults, String.class)).containsExactly("chat", "embedding");
		models.submit(modelEdit("chat"));
		assertThat(db.jdbc.queryForList(defaults, String.class)).containsExactly("chat");
		models.setDefault(2L);
		assertThat(models.submit(modelEdit("chat")).getDefaultFlag()).isOne();
	}

	private static AiModel modelEdit(String type) {
		AiModel edit = new AiModel();
		edit.setId(2L);
		edit.setModelName("second");
		edit.setModelType(type);
		edit.setModelCode("local");
		edit.setProvider("ollama");
		edit.setBaseUrl("https://example.invalid/v1");
		edit.setDimensions(768);
		return edit;
	}

	@Test
	void singleTableWritesWaitForConfigAndDeletionAndRecheckParent() throws Exception {
		var service = datasetService();
		db.jdbc.update("insert into ai_dataset(id,tenant_id,name) values (1,'one','test')");
		try (var executor = Executors.newSingleThreadExecutor()) {
			for (boolean deleting : List.of(false, true)) {
				var waiting = db.tx.execute(status -> {
					if (deleting) {
						service.remove(List.of(1L));
					} else {
						service.saveConfig(1L, 2L, List.of("orders"), "sales");
					}
					var task = executor.submit(() -> service.saveTable(null, 1L, 2L,
						deleting ? "items" : "orders", "duplicate", null, null, null));
					awaitRowLock(task);
					return task;
				});
				assertThatThrownBy(() -> waiting.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(ServiceException.class);
				assertThat(db.jdbc.queryForObject("select count(*) from ai_dataset_table where is_deleted=0",
					Integer.class)).isEqualTo(deleting ? 0 : 1);
			}
		}
	}

	@Test
	void deletionWaitsForInFlightSingleTableInsertBeforeRemovingChildren() throws Exception {
		var service = datasetService();
		db.jdbc.update("insert into ai_dataset(id,tenant_id,name) values (1,'one','test')");
		try (var executor = Executors.newSingleThreadExecutor()) {
			var deleting = db.tx.execute(status -> {
				service.saveTable(null, 1L, 2L, "orders", "sales", null, null, null);
				var task = executor.submit(() -> service.remove(List.of(1L, 1L)));
				awaitRowLock(task);
				return task;
			});
			assertThat(deleting.get(5, TimeUnit.SECONDS)).hasSize(1);
		}
		assertThat(db.jdbc.queryForObject("select count(*) from ai_dataset where is_deleted=0",
			Integer.class)).isZero();
		assertThat(db.jdbc.queryForObject("select count(*) from ai_dataset_table where is_deleted=0",
			Integer.class)).isZero();
	}

	private void awaitRowLock(Future<?> task) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (db.jdbc.queryForObject("select count(*) from information_schema.sessions "
				+ "where blocker_id is not null", Integer.class) == 0) {
			assertThat(task.isDone()).isFalse();
			assertThat(System.nanoTime()).isLessThan(deadline);
			java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
		}
	}

	@Test
	void editsCheckActualSourceAndRemovalRollsBackWithItsChildren() {
		var service = datasetService();
		db.jdbc.update("insert into ai_dataset(id,tenant_id,name) values (1,'one','test')");
		var a = service.saveTable(null, 1L, 2L, "orders", "first", null, null, null);
		var b = service.saveTable(null, 1L, 2L, "items", "second", null, null, null);
		service.saveTable(a.getId(), 1L, 2L, "orders", "edited", null, null, null);
		service.saveTable(null, 1L, 3L, "orders", "other", null, null, null);
		assertThatThrownBy(() -> service.saveTable(b.getId(), 1L, null, " orders ", null, null, null, null))
			.isInstanceOf(ServiceException.class);
		db.jdbc.execute("alter table ai_dataset add check (is_deleted=0)");
		assertThatThrownBy(() -> service.remove(List.of(1L))).isInstanceOf(DataIntegrityViolationException.class);
		assertThat(service.tables(1L)).hasSize(3);
		db.jdbc.update("update ai_dataset_table set table_name='orders' where id=?", b.getId());
		assertThatThrownBy(() -> service.saveConfig(1L, 2L, List.of("orders"), "lost"))
			.isInstanceOf(ServiceException.class);
		assertThat(service.tables(1L)).extracting(t -> t.getTableAlias())
			.containsExactlyInAnyOrder("edited", "second", "other");
	}

	private AiDatasetBizService datasetService() {
		return db.transactional(new AiDatasetBizService(module, db.mapper(AiDatasetMapper.class),
			db.mapper(AiDatasetTableMapper.class), null, null, mock(AiDatasourceBizService.class), null, null, null,
			db.jdbc.getDataSource()));
	}

	@Test
	void retainMetadataRemoveOnlyDifferenceAndRollbackOnSecondInsert() {
		var service = datasetService();
		db.jdbc.update("insert into ai_dataset(id, tenant_id, name, description) values (1,'one','test','old')");
		var original = service.saveTable(null, 1L, 2L, "orders", "sales", "comment", "[1]", "[2]");
		service.saveConfig(1L, 2L, List.of(" orders ", "orders"), "description");
		assertThat(service.tables(1L)).singleElement().satisfies(table -> {
			assertThat(table.getId()).isEqualTo(original.getId());
			assertThat(table.getTableAlias()).isEqualTo("sales");
			assertThat(table.getTableComment()).isEqualTo("comment");
			assertThat(table.getFieldsJson()).isEqualTo("[1]");
			assertThat(table.getRelationsJson()).isEqualTo("[2]");
		});
		service.saveConfig(1L, 2L, List.of("orders", "customers"), "description");
		assertThat(service.tables(1L)).hasSize(2);
		service.saveConfig(1L, 2L, List.of("orders"), "description");
		assertThat(service.tables(1L)).singleElement().satisfies(t -> assertThat(t.getId()).isEqualTo(original.getId()));
		db.jdbc.execute("alter table ai_dataset_table add check (table_name <> 'reject')");
		assertThatThrownBy(() -> service.saveConfig(1L, 2L, List.of("items", "reject"), "lost"))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThat(service.detail(1L).getDescription()).isEqualTo("description");
		assertThat(service.tables(1L)).singleElement().satisfies(t -> assertThat(t.getId()).isEqualTo(original.getId()));
		service.saveConfig(1L, 3L, List.of("orders"), "");
		assertThat(service.detail(1L).getDescription()).isNull();
		assertThat(service.tables(1L)).singleElement().satisfies(t -> {
			assertThat(t.getId()).isNotEqualTo(original.getId());
			assertThat(t.getDatasourceId()).isEqualTo(3L);
			assertThat(t.getTableAlias()).isNull();
		});
	}

	@Test
	void simultaneousFirstDefaultsAndFailedSwitchKeepOnePerScope() throws Exception {
		var models = db.transactional(new AiModelBizService(module, db.mapper(AiModelMapper.class), null, null));
		var tools = db.transactional(new AiMcpBizService(module, db.mapper(AiMcpToolMapper.class), null, null, null));
		db.jdbc.update("""
			insert into ai_model(id,tenant_id,model_name,model_type,activate_flag,default_flag) values
			(1,'one','m1','chat',1,0),(2,'one','m2','chat',1,0),(3,'one','m3','chat',1,0),
			(4,'two','m4','chat',1,1),(5,'one','m5','embedding',1,1)
			""");
		db.jdbc.update("""
			insert into ai_mcp_tool(id,tenant_id,name,status,default_flag) values
			(1,'one','t1',1,0),(2,'one','t2',1,0),(3,'one','t3',1,0),(4,'two','t4',1,1)
			""");
		checkSwitch("ai_model", models::setDefault, List.of(4L, 5L));
		checkSwitch("ai_mcp_tool", tools::setDefault, List.of(4L));
	}

	private void checkSwitch(String table, LongConsumer choose, List<Long> unaffected) throws Exception {
		String defaults = "select id from " + table + " where default_flag = 1 order by id";
		db.jdbc.execute("alter table " + table + " add check(id <> 3 or default_flag = 0)");
		try (var executor = Executors.newFixedThreadPool(2)) {
			var start = new CyclicBarrier(2);
			var a = executor.submit(() -> { start.await(5, TimeUnit.SECONDS); choose.accept(1L); return null; });
			var b = executor.submit(() -> { start.await(5, TimeUnit.SECONDS); choose.accept(2L); return null; });
			a.get(10, TimeUnit.SECONDS);
			b.get(10, TimeUnit.SECONDS);
		}
		var before = db.jdbc.queryForList(defaults, Long.class);
		assertThat(before).hasSize(unaffected.size() + 1).containsAll(unaffected);
		assertThat(before.getFirst()).isIn(1L, 2L);
		assertThatThrownBy(() -> choose.accept(3L)).isInstanceOf(DataIntegrityViolationException.class);
		assertThat(db.jdbc.queryForList(defaults, Long.class)).isEqualTo(before);
	}
}
