package com.mugsun.boot.log;

import com.mugsun.boot.gen.GenDatasourceController;
import com.mugsun.boot.log.spi.OperLogEntry;
import com.mugsun.boot.log.spi.OperLogSink;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.system.controller.SysJobServerController;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.validation.BindingResult;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OperationLogMaskingTest {
	@ParameterizedTest
	@ValueSource(classes = {GenDatasourceController.class, SysJobServerController.class})
	void saveLogsMapWithMaskedCompositePassword(Class<?> controller) throws Throwable {
		var method = controller.getMethod("save", Map.class);
		var point = mock(ProceedingJoinPoint.class);
		var signature = mock(MethodSignature.class);
		when(point.getSignature()).thenReturn(signature);
		when(signature.getName()).thenReturn(method.getName());
		when(signature.getDeclaringTypeName()).thenReturn(controller.getName());
		when(signature.getParameterNames()).thenReturn(new String[]{method.getParameters()[0].getName()});
		String name = controller == GenDatasourceController.class ? "dsName" : "serverName";
		Map<String, Object> body = Map.of(name, "ok", "password", List.of(42, false, Map.of("name", "v1")));
		when(point.getArgs()).thenReturn(new Object[]{body});
		var sink = mock(OperLogSink.class);
		var json = TestJson.prodJsonMapper();
		new OperationLogAspect(sink, json).around(point, method.getAnnotation(OperationLog.class));
		var logged = ArgumentCaptor.forClass(OperLogEntry.class);
		verify(sink).saveAsync(logged.capture());
		var fields = json.readTree(logged.getValue().params()).path("body");
		assertThat(fields.path(name).asString()).isEqualTo("ok");
		assertThat(fields.path("password").asString()).isEqualTo("***");
		assertThat(logged.getValue().params()).doesNotContain("v1", "42", "false");
	}

	@Test
	void scalarNamesArePreservedAndTransportParametersOmitted() {
		var point = mock(ProceedingJoinPoint.class);
		var signature = mock(MethodSignature.class);
		when(point.getSignature()).thenReturn(signature);
		when(signature.getParameterNames()).thenReturn(new String[]{"phone", "email", "idCard", "name",
			"request", "file", "bindingResult"});
		when(point.getArgs()).thenReturn(new Object[]{"13812345678", "user@example.test", "tok-a", "v1",
			new MockHttpServletRequest(), new MockMultipartFile("s1", new byte[0]), mock(BindingResult.class)});
		var aspect = new OperationLogAspect(null, TestJson.prodJsonMapper());
		assertThat(aspect.namedParams(point)).contains("phone", "email", "idCard", "v1", "***")
			.doesNotContain("13812345678", "user@example.test", "tok-a", "request", "file", "bindingResult");
		assertThat(aspect.namedParams(point, "name")).doesNotContain("v1");
		when(signature.getParameterNames()).thenReturn(null);
		assertThat(aspect.namedParams(point)).isNull();
	}

	@Test
	void serializerFailureOmitsAllArguments() {
		var broken = new Object() {
			public String getName() {
				throw new IllegalStateException();
			}
			@Override
			public String toString() {
				return "tok-a";
			}
		};
		assertThat(AuditMask.maskAndTruncate(TestJson.prodJsonMapper(), new Object[]{broken})).isNull();
		assertThat(AuditMask.maskAndTruncate(TestJson.prodJsonMapper(), java.util.Map.of("body", broken))).isEqualTo("{}");
	}
}
