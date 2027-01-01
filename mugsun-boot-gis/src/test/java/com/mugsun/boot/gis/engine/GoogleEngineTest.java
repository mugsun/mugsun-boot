package com.mugsun.boot.gis.engine;

import com.mugsun.boot.support.TestJson;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class GoogleEngineTest {

	private final GisUpstreamHttp http = mock(GisUpstreamHttp.class);
	private final GoogleEngine engine = new GoogleEngine(http);

	@Test
	void collidingStringHashesAndDifferentMapTypesNeverShareSessions() throws Exception {
		assertThat("Aa".hashCode()).isEqualTo("BB".hashCode());
		var mapper = TestJson.prodJsonMapper();
		when(http.postJson(any(), any(), any())).thenReturn(
			mapper.createObjectNode().put("session", "v1"),
			mapper.createObjectNode().put("session", "v2"),
			mapper.createObjectNode().put("session", "v3"));
		assertThat(engine.tileUri("img", 1, 0, 0, "Aa")).contains("session=v1&");
		assertThat(engine.tileUri("img", 1, 0, 0, "BB")).contains("session=v2&");
		assertThat(engine.tileUri("vec", 1, 0, 0, "Aa")).contains("session=v3&");
		assertThat(engine.tileUri("img", 1, 1, 0, "Aa")).contains("session=v1&");
		verify(http, times(3)).postJson(any(), any(), any());
	}

	@Test
	void concurrentMissesCreateOneSessionAndFailedCreationIsRetried() throws Exception {
		var response = TestJson.prodJsonMapper().createObjectNode().put("session", "v1");
		when(http.postJson(any(), any(), any())).thenThrow(new IOException("offline")).thenReturn(response);
		assertThatThrownBy(() -> engine.tileUri("img", 1, 0, 0, "Aa")).isInstanceOf(IOException.class);
		int threads = 10;
		var ready = new CountDownLatch(threads);
		var start = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(threads)) {
			var results = new ArrayList<Future<String>>();
			for (int i = 0; i < threads; i++) {
				results.add(pool.submit(() -> {
					ready.countDown();
					assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
					return engine.tileUri("img", 1, 0, 0, "Aa");
				}));
			}
			assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
			start.countDown();
			for (var result : results) {
				assertThat(result.get(5, TimeUnit.SECONDS)).contains("session=v1&");
			}
		}
		verify(http, times(2)).postJson(any(), any(), any());
	}
}
