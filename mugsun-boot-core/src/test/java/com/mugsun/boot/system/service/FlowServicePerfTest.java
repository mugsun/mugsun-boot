package com.mugsun.boot.system.service;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.security.spi.PermissionLookupPort;
import com.mugsun.boot.system.spi.OrgDirectoryPort;
import com.mugsun.boot.system.spi.SystemAnalyticsPort;
import com.mugsun.core.lock.template.LockTemplate;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.dromara.warm.flow.core.FlowEngine;
import org.dromara.warm.flow.core.entity.Instance;
import org.dromara.warm.flow.core.service.InsService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * FlowService DBA 性能根治 TDD 单测：
 * 1. 源码零 {@code coalesce(...del_flag...)} 函数包裹索引列；
 * 2. {@link FlowService#history(Long)} 批量去重查询审批人用户名，杜绝循环内 N+1；
 * 3. 无分页列表查询附加硬上限保护，防止百万行 OOM。
 */
class FlowServicePerfTest {

	@Test
	@DisplayName("FlowService 零 coalesce(del_flag) 破坏索引写法，改用索引友好的 del_flag = '0'")
	void flowServiceHasNoCoalesceDelFlagAntiPattern() throws Exception {
		Path path = Path.of("src/main/java/com/mugsun/boot/system/service/FlowService.java");
		if (!Files.exists(path)) {
			path = Path.of("mugsun-boot-core/src/main/java/com/mugsun/boot/system/service/FlowService.java");
		}
		String source = Files.readString(path, StandardCharsets.UTF_8);
		assertThat(source.toLowerCase())
			.as("FlowService 不得再使用 coalesce(...del_flag...) 破坏 B-tree / 部分索引")
			.doesNotContain("coalesce(del_flag")
			.doesNotContain("coalesce(i.del_flag")
			.doesNotContain("coalesce(t.del_flag")
			.doesNotContain("coalesce(u.del_flag")
			.doesNotContain("coalesce(u2.del_flag")
			.doesNotContain("coalesce(h.del_flag");
	}

	@Test
	@DisplayName("Warm-Flow 显式插入 del_flag=NULL 时，myTodo/flow 查询须兼容 (del_flag = '0' or del_flag is null)")
	void warmFlowNullDelFlagRowsAreMatchedWithoutCoalesce() throws Exception {
		Path path = Path.of("src/main/java/com/mugsun/boot/system/service/FlowService.java");
		if (!Files.exists(path)) {
			path = Path.of("mugsun-boot-core/src/main/java/com/mugsun/boot/system/service/FlowService.java");
		}
		String source = Files.readString(path, StandardCharsets.UTF_8);
		assertThat(source)
			.as("flow_user / flow_task 活跃行过滤须写 (u.del_flag = '0' or u.del_flag is null) 以兼容 Warm-Flow 显式插 NULL")
			.contains("(u.del_flag = '0' or u.del_flag is null)")
			.contains("(t.del_flag = '0' or t.del_flag is null)")
			.contains("(del_flag = '0' or del_flag is null)")
			.contains("(i.del_flag = '0' or i.del_flag is null)");
	}

	@Test
	@DisplayName("FlowService.history() 一次批量去重查询全部审批人，彻底消灭循环内 N+1")
	@SuppressWarnings("unchecked")
	void historyBatchesApproverUsernamesInSingleCall() {
		HandlerSelectService selectService = mock(HandlerSelectService.class);
		when(selectService.usernames(anyList())).thenReturn(List.of(
			Map.of("id", "101", "name", "张三"),
			Map.of("id", "102", "name", "李四")
		));

		FlowService service = new FlowService(
			selectService,
			com.mugsun.boot.support.TestJson.prodJsonMapper(),
			mock(OrgDirectoryPort.class),
			mock(PermissionLookupPort.class),
			mock(SystemAnalyticsPort.class),
			mock(LockTemplate.class)
		);

		Row r1 = new Row();
		r1.set("nodeCode", "n1");
		r1.set("approver", "101");
		Row r2 = new Row();
		r2.set("nodeCode", "n2");
		r2.set("approver", "102");
		Row r3 = new Row();
		r3.set("nodeCode", "n3");
		r3.set("approver", "101"); // 重复审批人应去重

		Instance ins = mock(Instance.class);
		when(ins.getCreateBy()).thenReturn("999");
		InsService insService = mock(InsService.class);
		when(insService.getById(88L)).thenReturn(ins);

		try (MockedStatic<FlowEngine> fe = mockStatic(FlowEngine.class);
			 MockedStatic<StpUtil> stp = mockStatic(StpUtil.class);
			 MockedStatic<Db> db = mockStatic(Db.class)) {
			fe.when(FlowEngine::insService).thenReturn(insService);
			stp.when(StpUtil::getLoginIdAsString).thenReturn("999");
			db.when(() -> Db.selectListBySql(anyString(), any())).thenReturn(List.of(r1, r2, r3));

			List<Row> rows = service.history(88L);
			assertThat(rows).hasSize(3);
			assertThat(rows.get(0).getString("approver")).isEqualTo("张三");
			assertThat(rows.get(1).getString("approver")).isEqualTo("李四");
			assertThat(rows.get(2).getString("approver")).isEqualTo("张三");

			ArgumentCaptor<List<String>> captor = ArgumentCaptor.forClass(List.class);
			verify(selectService, times(1)).usernames(captor.capture());
			assertThat(captor.getValue()).containsExactly("101", "102");
		}
	}

	@Test
	@DisplayName("FlowService 无分页列表方法携带上限保护（LIMIT / FETCH FIRST）")
	void unboundedListQueriesApplyHardLimit() {
		FlowService service = new FlowService(
			mock(HandlerSelectService.class),
			com.mugsun.boot.support.TestJson.prodJsonMapper(),
			mock(OrgDirectoryPort.class),
			mock(PermissionLookupPort.class),
			mock(SystemAnalyticsPort.class),
			mock(LockTemplate.class)
		);
		try (MockedStatic<Db> db = mockStatic(Db.class)) {
			db.when(() -> Db.selectListBySql(anyString())).thenReturn(List.of());
			service.definitions();
			ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
			db.verify(() -> Db.selectListBySql(sqlCaptor.capture()));
			assertThat(sqlCaptor.getValue().toUpperCase())
				.contains("DEL_FLAG = '0'")
				.contains("LIMIT 500");
		}
	}
}
