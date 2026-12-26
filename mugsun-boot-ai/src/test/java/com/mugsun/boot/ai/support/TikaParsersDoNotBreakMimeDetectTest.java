package com.mugsun.boot.ai.support;

import com.mugsun.boot.system.file.FileStorageTikaConfig;
import org.apache.commons.compress.archivers.ArchiveException;
import org.apache.tika.Tika;
import org.apache.tika.detect.CompositeDetector;
import org.apache.tika.mime.MimeTypes;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回归：验证 {@link FileStorageTikaConfig} 隔离 {@code tika-parsers} 的 Detector SPI
 * （防止历史上 {@code commons-compress} 跨版本偏斜导致 {@code DefaultZipContainerDetector}
 * 在探测 gzip 时抛出未捕获的 {@link ArchiveException}），并确认当前 {@code commons-compress 1.28+}
 * 与 {@code tika 3.2.2} 兼容对齐。
 */
class TikaParsersDoNotBreakMimeDetectTest {

	@Test
	void fileStorageFactoryIsolatesFromParsersDetectorSpi() {
		assertThat(new Tika().getDetector()).isInstanceOf(CompositeDetector.class);
		assertThat(new FileStorageTikaConfig.MimeTypesOnlyTikaFactory().getTika().getDetector())
			.isInstanceOf(MimeTypes.class)
			.isNotInstanceOf(CompositeDetector.class);
	}

	@Test
	void mimeTypesOnlyAndDefaultTikaDetectGzipCleanly() throws Exception {
		assertThat(IOException.class)
			.as("commons-compress 须为 1.28+（ArchiveException 继承 IOException）以与 tika 3.2.2 对齐")
			.isAssignableFrom(ArchiveException.class);
		byte[] gz = gzip("{\"k\":1}");
		assertThat(new Tika().detect(gz)).isEqualTo("application/gzip");
		assertThat(new Tika(MimeTypes.getDefaultMimeTypes()).detect(gz)).isEqualTo("application/gzip");
		assertThat(new FileStorageTikaConfig.MimeTypesOnlyTikaFactory().getTika().detect(gz))
			.isEqualTo("application/gzip");
	}

	private static byte[] gzip(String body) throws Exception {
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		try (GZIPOutputStream gos = new GZIPOutputStream(bos)) {
			gos.write(body.getBytes());
		}
		return bos.toByteArray();
	}
}
