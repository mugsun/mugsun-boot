package com.mugsun.boot.system.service;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.app.AppTodoService;
import com.mugsun.boot.common.perm.PermissionModules;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.SqlDialect;
import com.mugsun.boot.security.spi.PermissionLookupPort;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.system.controller.FlowController;
import com.mugsun.boot.system.spi.OrgDirectoryPort;
import com.mugsun.boot.system.spi.SystemAnalyticsPort;
import com.mugsun.boot.system.spi.UserProfile;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.lock.template.LockTemplate;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class FlowBatchActionsTest {

	private final OrgDirectoryPort org = mock(OrgDirectoryPort.class);
	private final PermissionLookupPort permissions = mock(PermissionLookupPort.class);
	private final FlowService service = new FlowService(mock(HandlerSelectService.class), TestJson.prodJsonMapper(),
		org, permissions, mock(SystemAnalyticsPort.class), mock(LockTemplate.class));

	@Test
	void filtersUnauthorizedAndDeletedTasksInOneQueryAndCountsBeyondTheListCap() throws Exception {
		try (var source = new SingleConnectionDataSource("jdbc:h2:mem:", true);
			 var stp = mockStatic(StpUtil.class);
			 var dialect = mockStatic(DbDialects.class);
			 var db = mockStatic(Db.class)) {
			// 用隔离内存库执行生产查询，覆盖角色与个人指派重复命中、同名角色串租户及抄送。
			// H2 的 BINARY 缺省长度为 1，内存库按 PostgreSQL 的大小写敏感文本语义执行。
			dialect.when(DbDialects::current).thenReturn(SqlDialect.POSTGRES);
			JdbcTemplate jdbc = new JdbcTemplate(source);
			jdbc.execute("create table sys_user(id bigint primary key, tenant_id varchar, is_deleted int)");
			jdbc.execute("create index idx_user_tenant_del_id on sys_user(tenant_id,is_deleted,id)");
			jdbc.execute("insert into sys_user select x, 't1', 0 from system_range(1000,4000)");
			jdbc.execute("insert into sys_user values (11,'t1',0),(22,'t2',1)");
			jdbc.execute("create table flow_definition(id bigint primary key, flow_name varchar)");
			jdbc.execute("create table flow_instance(id bigint primary key, create_by varchar, del_flag varchar, "
				+ "business_id varchar, flow_status varchar)");
			jdbc.execute("create table flow_task(id bigint primary key, definition_id bigint, instance_id bigint, "
				+ "del_flag varchar, node_code varchar, node_name varchar, create_time timestamp)");
			jdbc.execute("create table flow_user(associated bigint, type varchar, processed_by varchar, del_flag varchar)");
			jdbc.update("insert into flow_definition values (1, 'd1')");
			jdbc.update("insert into flow_instance values (1,'11','0','b1','1'), (2,'22','0','b2','1'), (3,'11','1','b3','1')");
			jdbc.update("insert into flow_task(id,definition_id,instance_id,del_flag) values "
				+ "(1,1,1,'0'), (2,1,1,null), (3,1,2,'0'), (4,1,1,'0'), (5,1,1,'1'), (6,1,1,'0'), (7,1,1,'0'), (8,1,3,'0')");
			jdbc.update("insert into flow_user values (1,'1','9','0'), (1,'2','r1','0'), (2,'3','r1',null), "
				+ "(3,'1','r1','0'), (4,'1','8','0'), (5,'1','9','0'), (6,'C','9','0'), (7,'1','9','1'), (8,'1','9','0')");
			jdbc.update("insert into flow_task(id,definition_id,instance_id) values (9,1,1),(10,1,1),(11,2,1)");
			jdbc.update("insert into flow_user values (9,'1','Approver',null),(10,'1','approver',null),(11,'1','9',null)");
			jdbc.update("insert into flow_task(id,definition_id,instance_id) select x,1,1 from system_range(101,600)");
			jdbc.update("insert into flow_user select x,'1','9',null from system_range(101,600)");
			db.when(() -> Db.selectListBySql(anyString(), any(Object[].class))).thenAnswer(call ->
				jdbc.query((String) call.getArgument(0), (rs, index) -> {
					Row row = new Row();
					for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
						row.set(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
					}
					return row;
				}, (Object[]) call.getRawArguments()[1]));
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(9L);
			when(permissions.findRoles(9L)).thenReturn(List.of("r1", "approver"));
			when(org.findUsersByIds(anyCollection())).thenReturn(Map.of(
				11L, new UserProfile(11L, "u1", null, null, null, null, 1, "t1", null),
				22L, new UserProfile(22L, "u2", null, null, null, null, 1, "t2", null)));

			var json = TestJson.prodJsonMapper();
			var controller = new FlowController(json, service, mock(FlowGraphService.class));
			var request = json.readValue("""
				{"taskIds":[2,1,1,null,3,4,5,6,7,8,99]}
				""", FlowController.BatchActionsRequest.class);
			var actions = TenantContext.execute("t1", () -> controller.batchActions(request).getData());
			assertThat(actions.keySet()).containsExactly("2", "1");
			assertThat(actions.get("1")).containsExactly("pass", "reject", "rejectNode", "transfer", "depute",
				"addSignature", "reductionSignature", "copy", "terminate");
			assertThat(actions.get("2")).isEqualTo(actions.get("1"));
			db.verify(() -> Db.selectListBySql(anyString(), any(Object[].class)), times(1));
			verify(org).findUsersByIds(Set.of(11L, 22L));
			verify(org, never()).findUserIdsByTenant(anyString());
			verify(permissions).findRoles(9L);
			assertThat(TenantContext.execute("t1", () -> new AppTodoService(service).countOf(9L))).isEqualTo(503L);
			assertThat(TenantContext.execute("t1", () -> service.todoOf(9L))).hasSize(500);
			assertThat(TenantContext.execute("t1", () -> service.batchActions(
				LongStream.rangeClosed(1, 100).boxed().toList()))).containsOnlyKeys("1", "2", "10", "11");
			var batch = TenantContext.execute("t1", () -> service.batchActions(LongStream.rangeClosed(1, 11).boxed().toList()));
			for (long id : LongStream.rangeClosed(1, 11).toArray()) {
				assertThat(TenantContext.execute("t1", () -> service.taskButtons(id)))
					.as("task %s", id).isEqualTo(batch.getOrDefault(Long.toString(id), List.of()));
			}
			assertThat(batch).doesNotContainKey("9").containsKeys("10", "11");
			assertThat(TenantContext.execute("t2", () -> service.batchActions(List.of(1L)))).isEmpty();
			assertThat(TenantContext.execute("t2", () -> service.todoCountOf(9L))).isZero();
			assertThat(TenantContext.ignore(() -> service.todoCountOf(9L))).isEqualTo(504L);

			// 角色与用户同时命中任务只计一次，已删除的关联不参与统计。
			jdbc.execute("create table sys_user_role(user_id bigint, role_id bigint, is_deleted int)");
			jdbc.execute("create table sys_role(id bigint primary key, role_code varchar, is_deleted int)");
			jdbc.execute("insert into sys_role select x, 'v' || x, 0 from system_range(1,3001)");
			jdbc.execute("insert into sys_user_role select 9, x, 0 from system_range(1,3001)");
			jdbc.execute("insert into sys_role values (3002,'r1',0),(3003,'approver',0),(3004,'Approver',0)");
			jdbc.execute("insert into sys_user_role values (9,3002,0),(9,3003,0),(9,3004,1)");
			when(permissions.findRoles(9L)).thenReturn(jdbc.queryForList(
				"select role_code from sys_role where id < 3004", String.class));
			assertThat(TenantContext.execute("t1", () -> service.todoCountOf(9L))).isEqualTo(503L);
			assertThat(TenantContext.execute("t1", service::claimList)).hasSize(1);
			assertThat(TenantContext.execute("t2", () -> service.todoCountOf(9L))).isZero();
		}
	}

	@Test
	void countUsesCaseSensitiveComparisonOnCaseInsensitiveDialects() {

		when(permissions.findRoles(9L)).thenReturn(List.of("approver"));
		try (var db = mockStatic(Db.class); var dialect = mockStatic(DbDialects.class)) {
			db.when(() -> Db.selectListBySql(anyString(), any(Object[].class))).thenAnswer(call -> {
				String sql = call.getArgument(0);
				assertThat(sql).contains(DbDialects.current() == SqlDialect.MYSQL
					? "cast(u.processed_by as binary)" : "u.processed_by collate Latin1_General_100_BIN2");
				assertThat((Object[]) call.getRawArguments()[1]).containsExactly("approver", "9", "t1");
				return List.of(new Row().set("n", 1L));
			});
			for (var type : List.of(SqlDialect.MYSQL, SqlDialect.SQLSERVER)) {
				dialect.when(DbDialects::current).thenReturn(type);
				assertThat(TenantContext.execute("t1", () -> service.todoCountOf(9L))).isEqualTo(1L);
			}
		}
	}

	@Test
	void tenantSizeDoesNotChangeParameterCount() {
		try (var db = mockStatic(Db.class)) {
			db.when(() -> Db.selectListBySql(anyString(), any(Object[].class))).thenAnswer(call -> {
				String sql = call.getArgument(0);
				assertThat(sql).contains("count(*)", "exists (select 1 from sys_user", "creator.is_deleted = 0")
					.doesNotContain("limit", "i.create_by in");
				assertThat((Object[]) call.getRawArguments()[1]).containsExactly("9", "t1");
				return List.of(new Row().set("n", 66001L));
			});
			assertThat(TenantContext.execute("t1", () -> service.todoCountOf(9L))).isEqualTo(66001L);
			verifyNoInteractions(org);
		}
	}

	@Test
	void boundsRawInputBeforeResolvingActorsAndFailsClosedWithoutTenant() {
		assertThat(PermissionModules.isExempt("/system/flow/task/batch-actions")).isTrue();
		assertThat(service.batchActions(null)).isEmpty();
		assertThat(service.batchActions(List.of())).isEmpty();
		assertThat(service.batchActions(Collections.singletonList(null))).isEmpty();
		assertThatThrownBy(() -> service.batchActions(Collections.nCopies(101, 1L)))
			.isInstanceOf(ServiceException.class).hasMessageContaining("100");
		try (var tenant = mockStatic(TenantContext.class)) {
			assertThat(service.batchActions(List.of(1L))).isEmpty();
		}
		verifyNoInteractions(permissions, org);
	}

	@Test
	void batchesDefinitionIdsAndDeduplicatesResultsAcrossBatches() {
		var ids = new java.util.ArrayList<>(LongStream.rangeClosed(1, 3001).boxed().toList());
		ids.add(1L);
		var sizes = new java.util.ArrayList<Integer>();
		try (var db = mockStatic(Db.class)) {
			db.when(() -> Db.selectListBySql(anyString(), any(Object[].class))).thenAnswer(call -> {
				Object[] args = (Object[]) call.getRawArguments()[1];
				sizes.add(args.length);
				assertThat(args.length).isBetween(1, 500);
				return List.of(new Row().set("flowName", "v1"));
			});
			assertThat(service.definitionsByIds(ids)).hasSize(7);
			assertThat(service.startedDefinitionNames(ids)).containsExactly("v1");
			assertThat(sizes).hasSize(14);
			assertThat(sizes.stream().mapToInt(Integer::intValue).sum()).isEqualTo(6002);
		}
	}
}
