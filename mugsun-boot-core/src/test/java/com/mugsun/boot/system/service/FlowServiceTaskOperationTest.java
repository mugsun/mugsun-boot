package com.mugsun.boot.system.service;

import com.mugsun.boot.security.spi.PermissionLookupPort;
import com.mugsun.boot.system.spi.OrgDirectoryPort;
import com.mugsun.boot.system.spi.SystemAnalyticsPort;
import com.mugsun.core.lock.template.LockTemplate;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class FlowServiceTaskOperationTest {

	private final FlowService flowService = new FlowService(
		mock(HandlerSelectService.class),
		new ObjectMapper(),
		mock(OrgDirectoryPort.class),
		mock(PermissionLookupPort.class),
		mock(SystemAnalyticsPort.class),
		mock(LockTemplate.class));

	@Test
	void nullOperationThrowsServiceExceptionInsteadOfNpe() {
		ServiceException ex = assertThrows(ServiceException.class,
			() -> flowService.taskOperation(1L, null, List.of("1"), "test"));
		assertEquals("请选择转办、委派、加签或减签", ex.getMessage());
	}
}
