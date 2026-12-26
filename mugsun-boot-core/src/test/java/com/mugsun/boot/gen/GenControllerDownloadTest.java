package com.mugsun.boot.gen;

import com.mugsun.boot.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GenControllerDownloadTest {

	@Test
	void downloadSetsRfc5987ContentDisposition() throws Exception {
		GenRenderService renderService = mock(GenRenderService.class);
		when(renderService.zip(42L)).thenReturn(new byte[] {0x50, 0x4B, 0x03, 0x04});

		GenController controller = new GenController(
			mock(GenService.class),
			mock(GenMetaService.class),
			renderService,
			mock(GenDatasourceService.class),
			mock(org.springframework.core.env.Environment.class)
		);
		MockHttpServletResponse response = new MockHttpServletResponse();
		try (MockedStatic<TenantContext> tc = Mockito.mockStatic(TenantContext.class)) {
			controller.download(42L, response);
		}

		String cd = response.getHeader("Content-Disposition");
		assertThat(cd)
			.contains("attachment;")
			.contains("filename=\"mugsun-gen-42.zip\"")
			.contains("filename*=UTF-8''mugsun-gen-42.zip");
	}
}
