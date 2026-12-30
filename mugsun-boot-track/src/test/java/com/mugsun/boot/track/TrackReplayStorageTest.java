package com.mugsun.boot.track;

import org.dromara.x.file.storage.core.FileInfo;
import org.dromara.x.file.storage.core.FileStorageService;
import org.dromara.x.file.storage.spring.SpringFileStorageProperties;
import org.junit.jupiter.api.Test;

import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class TrackReplayStorageTest {
	private final FileStorageService files = mock(FileStorageService.class);
	private final TrackReplayStorage storage = new TrackReplayStorage(files, mock(SpringFileStorageProperties.class));
	@Test
	void plansTheConfiguredLocalRootBeforeUpload() {
		var properties = mock(SpringFileStorageProperties.class);
		var local = mock(SpringFileStorageProperties.SpringLocalPlusConfig.class);
		when(local.getPlatform()).thenReturn("archive");
		when(local.getBasePath()).thenReturn("archive/");
		doReturn(java.util.List.of(local)).when(properties).getLocalPlus();
		when(files.getDefaultPlatform()).thenReturn("archive");
		TrackReplayBlock block = new TrackReplayBlock();
		block.setAppKey("app");
		block.setSessionId("s");
		block.setSegmentId("p");
		FileInfo info = new TrackReplayStorage(files, properties).plan(block);
		assertThat(info.getBasePath()).isEqualTo("archive/");
		assertThat(info.getPath()).endsWith("/app/197001/s/p/");
		assertThat(info.getFilename()).matches("^0-[0-9a-f]{12}\\.gz$");
		assertThat(info.getUrl()).isEqualTo(info.getBasePath() + info.getPath() + info.getFilename());
		FileInfo rebuilt = TrackReplayStorage.toFileInfo("archive", "archive/", info.getUrl());
		assertThat(rebuilt.getPath()).isEqualTo(info.getPath());
		assertThat(rebuilt.getFilename()).isEqualTo(info.getFilename());
		verify(files, never()).of(any(byte[].class));
	}


	@Test
	void maximumSegmentPathFitsBothColumnsAndRoundTrips() {
		TrackReplayBlock block = new TrackReplayBlock();
		block.setAppKey("a".repeat(32));
		block.setSessionId("s".repeat(36));
		block.setSegmentId("z".repeat(64));
		block.setSeq(100000);
		String path = TrackReplayStorage.blockPath(block);
		assertThat(TrackReplayStorage.fullKey("b".repeat(110), path, 0)).hasSize(263);
		assertThat(TrackReplayStorage.fullKey("b".repeat(110), path, block.getSeq())).hasSize(268);
		String base = "b".repeat(254) + "/";
		String key = base + path + TrackReplayStorage.blockFilename(block.getSeq(), "0123456789ab");
		assertThat(key).hasSize(426).hasSizeLessThanOrEqualTo(512);
		FileInfo exact = TrackReplayStorage.toFileInfo("local", base, key);
		assertThat(exact.getPath()).isEqualTo(path);
		assertThat(exact.getFilename()).isEqualTo("100000-0123456789ab.gz");
	}

	@Test
	void ambiguousFalseRequiresAnAbsenceCheck() {
		when(files.delete(any(FileInfo.class))).thenReturn(false);
		when(files.exists(any(FileInfo.class))).thenReturn(true, false);
		assertThat(storage.deleteBlock("local", "", "p/0.gz", 0)).isFalse();
		assertThat(storage.deleteBlock("local", "", "p/0.gz", 0)).isTrue();
	}

	@Test
	void missingIsIdempotentButAccessAndNetworkErrorsRetainTheRow() {
		when(files.delete(any(FileInfo.class)))
			.thenThrow(new RuntimeException(new NoSuchFileException("missing")))
			.thenThrow(new RuntimeException(new AccessDeniedException("denied")))
			.thenThrow(new RuntimeException(new java.net.SocketTimeoutException()));
		assertThat(storage.deleteBlock("local", "", "p/0.gz", 0)).isTrue();
		assertThat(storage.deleteBlock("local", "", "p/0.gz", 0)).isFalse();
		assertThat(storage.deleteBlock("local", "", "p/0.gz", 0)).isFalse();
	}
}
