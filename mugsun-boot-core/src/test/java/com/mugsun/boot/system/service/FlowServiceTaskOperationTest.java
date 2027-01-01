package com.mugsun.boot.system.service;

import com.mugsun.boot.security.spi.PermissionLookupPort;
import com.mugsun.boot.system.spi.OrgDirectoryPort;
import com.mugsun.boot.system.spi.SystemAnalyticsPort;
import com.mugsun.core.lock.template.LockTemplate;
import com.mugsun.core.lock.template.LockHandle;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.mugsun.boot.support.TestJson;
import com.mugsun.core.lock.client.LockClient;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import cn.dev33.satoken.stp.StpUtil;
import org.dromara.warm.flow.core.FlowEngine;
import org.dromara.warm.flow.core.entity.Instance;
import org.dromara.warm.flow.core.entity.Task;
import org.dromara.warm.flow.core.service.InsService;
import org.dromara.warm.flow.core.service.TaskService;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.junit.jupiter.api.AfterEach;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FlowServiceTaskOperationTest {

	private final LockTemplate locks = spy(new LockTemplate(mock(LockClient.class)));
	private final FlowService flowService = new FlowService(
		mock(HandlerSelectService.class),
		TestJson.prodJsonMapper(),
		mock(OrgDirectoryPort.class),
		mock(PermissionLookupPort.class),
		mock(SystemAnalyticsPort.class),
		locks);

	@AfterEach
	void stop() {
		locks.destroy();
	}

	@ParameterizedTest
	@ValueSource(strings = {"revoke", "terminateRunning", "suspendRunning", "resumeRunning", "copy", "claim",
		"pass", "reject", "rejectNode", "transfer", "depute", "addSignature", "reductionSignature",
		"terminate", "missingClaim"})
	void allMutationsShareInstanceLockUntilCommit(String operation) throws Exception {
		var held = new AtomicBoolean();
		LockHandle handle = mock(LockHandle.class);
		doAnswer(call -> {
			held.set(false);
			return null;
		}).when(handle).close();
		doAnswer(call -> held.compareAndSet(false, true) ? Optional.of(handle) : Optional.empty())
			.when(locks).tryLock("flow:instance:1");

		try (var source = new SingleConnectionDataSource("jdbc:h2:mem:", true);
			 var db = mockStatic(Db.class);
			 var engine = mockStatic(FlowEngine.class);
			 var stp = mockStatic(StpUtil.class)) {
			var instances = mock(InsService.class);
			var tasks = mock(TaskService.class);
			var instance = mock(Instance.class);
			var task = mock(Task.class);
			engine.when(FlowEngine::insService).thenReturn(instances);
			engine.when(FlowEngine::taskService).thenReturn(tasks);
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(1L);
			stp.when(StpUtil::getLoginIdAsString).thenReturn("1");
			when(instance.getFlowStatus()).thenReturn("1");
			when(instance.getActivityStatus()).thenReturn(operation.equals("resumeRunning") ? 0 : 1);
			when(instances.getById(1L)).thenReturn(instance);
			when(task.getId()).thenReturn(2L);
			when(task.getDefinitionId()).thenReturn(1L);
			when(task.getNodeCode()).thenReturn("s1");
			var nodes = mock(org.dromara.warm.flow.core.service.NodeService.class);
			engine.when(FlowEngine::nodeService).thenReturn(nodes);
			var previous = mock(org.dromara.warm.flow.core.entity.Node.class);
			when(previous.getNodeCode()).thenReturn("v1");
			doReturn(List.of(previous)).when(nodes).previousNodeList(1L, "s1");
			when(task.getInstanceId()).thenReturn(1L);
			when(tasks.getById(2L)).thenReturn(task);
			when(tasks.revoke(eq(1L), any())).thenReturn(instance);
			when(tasks.skip(eq(2L), any())).thenReturn(instance);
			when(tasks.rejectLast(eq(2L), any())).thenReturn(instance);
			when(tasks.termination(eq(2L), any())).thenReturn(instance);
			db.when(() -> Db.selectListBySql(anyString(), any(Object[].class))).thenAnswer(call -> {
				String sql = call.getArgument(0);
				if (sql.contains("flow_his_task")) return List.of(new Row().set("nodeCode", "v1"));
				if (operation.equals("missingClaim") && sql.contains("FROM flow_task")) return List.of();
				if (sql.contains("instance_id")) return List.of(new Row().set("instanceId", 1L));
				return List.of(new Row().set("v", "1"), new Row().set("v", "2"));
			});
			var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
			tx.executeWithoutResult(status -> {
				switch (operation) {
					case "revoke" -> flowService.revoke(1L, "v1");
					case "terminateRunning" -> flowService.terminateRunning(1L, "v1");
					case "suspendRunning" -> flowService.suspendRunning(1L);
					case "resumeRunning" -> flowService.resumeRunning(1L);
					case "copy" -> flowService.copyTo(2L, List.of("1"));
					case "claim" -> flowService.claim(2L);
					case "pass" -> flowService.pass(2L, "v1", Map.of());
					case "reject" -> flowService.rejectLast(2L, "v1");
					case "rejectNode" -> flowService.rejectToNode(2L, "v1", "v1");
					case "transfer", "depute", "addSignature", "reductionSignature" ->
						flowService.taskOperation(2L, operation, List.of("1"), "v1");
					case "missingClaim" -> {
						assertThrows(ServiceException.class, () -> flowService.claim(2L));
						db.verify(() -> Db.updateBySql(anyString(), any(Object[].class)), never());
						status.setRollbackOnly();
					}
					case "terminate" -> flowService.terminate(2L, "v1");
					default -> fail();
				}
				assertTrue(held.get());
				verify(locks).releaseAfterTransaction(handle);
				verify(handle, never()).close();
				CompletableFuture.runAsync(() -> assertThrows(ServiceException.class,
					() -> flowService.revoke(1L, "v1"))).join();
			});
			verify(handle).close();
			assertFalse(held.get());
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void failureClosesAtRollbackOrImmediatelyOutsideTransaction(boolean transactional) throws Exception {
		var handle = mock(LockHandle.class);
		doReturn(Optional.of(handle)).when(locks).tryLock("flow:instance:1");
		try (var source = new SingleConnectionDataSource("jdbc:h2:mem:", true);
			 var engine = mockStatic(FlowEngine.class)) {
			engine.when(FlowEngine::insService).thenReturn(mock(InsService.class));
			Runnable action = () -> assertThrows(ServiceException.class, () -> flowService.revoke(1L, "v1"));
			if (transactional) {
				new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
					action.run();
					verify(handle, never()).close();
					status.setRollbackOnly();
				});
			} else {
				action.run();
			}
			verify(handle).close();
		}
	}

	@Test
	void nullOperationThrowsServiceExceptionInsteadOfNpe() {
		ServiceException ex = assertThrows(ServiceException.class,
			() -> flowService.taskOperation(1L, null, List.of("1"), "test"));
		assertEquals("请选择转办、委派、加签或减签", ex.getMessage());
	}

	@Test
	void startLockAlsoCoversCallingTransaction() throws Exception {
		var handle = mock(LockHandle.class);
		doReturn(Optional.of(handle)).when(locks).tryLock("flow:start:s1:v1:v1");
		try (var db = new SingleConnectionDataSource("jdbc:h2:mem:", true);
			 var stp = mockStatic(StpUtil.class)) {
			var session = mock(cn.dev33.satoken.session.SaSession.class);
			stp.when(StpUtil::getSession).thenReturn(session);
			when(session.get(com.mugsun.boot.tenant.TenantContext.TENANT_SESSION_KEY)).thenReturn("s1");
			new TransactionTemplate(new DataSourceTransactionManager(db)).executeWithoutResult(status -> {
				assertEquals("v1", flowService.startLocked("v1", "v1", () -> "v1"));
				verify(locks).releaseAfterTransaction(handle);
				verify(handle, never()).close();
			});
			verify(handle).close();
		}
	}
}
