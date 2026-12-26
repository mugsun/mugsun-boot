package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.track.entity.TrackApp;
import com.mugsun.boot.track.entity.TrackSourcemap;
import com.mugsun.boot.track.mapper.TrackAppMapper;
import com.mugsun.boot.track.mapper.TrackSourcemapMapper;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.dromara.x.file.storage.core.Downloader;
import org.dromara.x.file.storage.core.FileInfo;
import org.dromara.x.file.storage.core.FileStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Sourcemap 管理与存储服务单测：SourceMap v3 格式/VLQ mappings 校验、路径穿越防护、覆盖 upsert、降级容错（零 Docker）。 */
class TrackSourcemapServiceTest {

	private static final byte[] VALID_SM_V3 =
		"{\"version\":3,\"file\":\"app.min.js\",\"sources\":[\"src/app.ts\"],\"names\":[\"init\",\"render\"],\"mappings\":\"AAAA,SAASA,IAAI,CAAC,EAAE,CAAC,CAACC,MAAM\"}"
			.getBytes(StandardCharsets.UTF_8);

	private TrackSourcemapMapper sourcemapMapper;
	private TrackAppMapper appMapper;
	private TrackSourcemapStorage storage;
	private TrackSourcemapService service;

	@BeforeEach
	void setUp() {
		sourcemapMapper = mock(TrackSourcemapMapper.class);
		appMapper = mock(TrackAppMapper.class);
		storage = mock(TrackSourcemapStorage.class);
		service = new TrackSourcemapService(sourcemapMapper, appMapper, storage);
	}

	private TrackApp app(String appKey, String tenantId) {
		TrackApp a = new TrackApp();
		a.setAppKey(appKey);
		a.setTenantId(tenantId);
		return a;
	}

	private FileInfo storedInfo(String basePath, String path, String filename) {
		FileInfo info = new FileInfo();
		info.setPlatform("local-plus-1");
		info.setBasePath(basePath);
		info.setPath(path);
		info.setFilename(filename);
		return info;
	}

	@Test
	void uploadRejectsInvalidAppKeyAndReleaseAndPathTraversal() {
		MockMultipartFile file = new MockMultipartFile("file", "app.js.map", "application/json", VALID_SM_V3);

		assertThatThrownBy(() -> service.upload(file, null, "1.0.0", 1L)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.upload(file, "a".repeat(33), "1.0.0", 1L)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.upload(file, "ak_1", "", 1L)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.upload(file, "ak_1", "r".repeat(129), 1L)).isInstanceOf(ServiceException.class);

		for (String traversal : List.of("../etc", "v1/../../evil", "v1\\bad", "v1 0", "v1;rm")) {
			assertThatThrownBy(() -> service.upload(file, "ak_1", traversal, 1L))
				.as("release=%s 应因不安全字符被拒", traversal)
				.isInstanceOf(ServiceException.class);
		}
	}

	@Test
	void uploadRejectsNonExistentOrCrossTenantApp() {
		MockMultipartFile file = new MockMultipartFile("file", "app.js.map", "application/json", VALID_SM_V3);
		when(appMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);

		assertThatThrownBy(() -> service.upload(file, "ak_missing", "1.0.0", 1L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("应用不存在");
	}

	@Test
	void uploadRejectsEmptyNonMapOversizeAndUnreadableFiles() throws Exception {
		when(appMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(app("ak_1", "100001"));

		assertThatThrownBy(() -> service.upload(null, "ak_1", "1.0.0", 1L)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.upload(
			new MockMultipartFile("file", "empty.map", "application/json", new byte[0]), "ak_1", "1.0.0", 1L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.upload(
			new MockMultipartFile("file", "app.js", "application/javascript", VALID_SM_V3), "ak_1", "1.0.0", 1L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.upload(
			new MockMultipartFile("file", "bad name.map", "application/json", VALID_SM_V3), "ak_1", "1.0.0", 1L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.upload(
			new MockMultipartFile("file", "a".repeat(252) + ".map", "application/json", VALID_SM_V3), "ak_1", "1.0.0", 1L))
			.isInstanceOf(ServiceException.class);

		MultipartFile oversize = mock(MultipartFile.class);
		when(oversize.isEmpty()).thenReturn(false);
		when(oversize.getOriginalFilename()).thenReturn("huge.js.map");
		when(oversize.getSize()).thenReturn(TrackConstants.SOURCEMAP_MAX_BYTES + 1);
		assertThatThrownBy(() -> service.upload(oversize, "ak_1", "1.0.0", 1L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("20MB");

		MultipartFile unreadable = mock(MultipartFile.class);
		when(unreadable.isEmpty()).thenReturn(false);
		when(unreadable.getOriginalFilename()).thenReturn("broken.js.map");
		when(unreadable.getSize()).thenReturn(100L);
		when(unreadable.getBytes()).thenThrow(new IOException("disk error"));
		assertThatThrownBy(() -> service.upload(unreadable, "ak_1", "1.0.0", 1L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("文件读取失败");
	}

	@Test
	void uploadRejectsCorruptJsonArrayOrMissingMappingsField() {
		when(appMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(app("ak_1", "100001"));

		MockMultipartFile corrupt = new MockMultipartFile("file", "a.map", "application/json", "{not-json".getBytes());
		assertThatThrownBy(() -> service.upload(corrupt, "ak_1", "1.0.0", 1L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("不是合法的 JSON");

		MockMultipartFile arrayJson = new MockMultipartFile("file", "a.map", "application/json", "[1,2,3]".getBytes());
		assertThatThrownBy(() -> service.upload(arrayJson, "ak_1", "1.0.0", 1L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("mappings");

		MockMultipartFile missingMappings = new MockMultipartFile(
			"file", "a.map", "application/json", "{\"version\":3,\"sources\":[]}".getBytes());
		assertThatThrownBy(() -> service.upload(missingMappings, "ak_1", "1.0.0", 1L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("mappings");

		MockMultipartFile numericMappings = new MockMultipartFile(
			"file", "a.map", "application/json", "{\"version\":3,\"mappings\":42}".getBytes());
		assertThatThrownBy(() -> service.upload(numericMappings, "ak_1", "1.0.0", 1L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("mappings");
	}

	@Test
	void uploadStripsTraversalPathSegmentsAndInsertsMetadataWithAppTenant() {
		when(appMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(app("ak_1", "100009"));
		when(storage.save(eq("ak_1"), eq("1.2.3"), eq("app.js.MAP"), any()))
			.thenReturn(storedInfo("uploads/", "sourcemap/ak_1/1.2.3/", "app.js.MAP"));
		when(sourcemapMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);

		MockMultipartFile file = new MockMultipartFile(
			"file", "../../dist\\assets/app.js.MAP", "application/json", VALID_SM_V3);
		Map<String, Object> projection = service.upload(file, " ak_1 ", " 1.2.3 ", 88L);

		ArgumentCaptor<TrackSourcemap> savedCap = ArgumentCaptor.forClass(TrackSourcemap.class);
		verify(sourcemapMapper).insertSelective(savedCap.capture());
		TrackSourcemap saved = savedCap.getValue();
		assertThat(saved.getAppKey()).isEqualTo("ak_1");
		assertThat(saved.getAppRelease()).isEqualTo("1.2.3");
		assertThat(saved.getFilename()).isEqualTo("app.js.MAP");
		assertThat(saved.getStorageKey()).isEqualTo("uploads/sourcemap/ak_1/1.2.3/app.js.MAP");
		assertThat(saved.getTenantId()).isEqualTo("100009");
		assertThat(saved.getCreateBy()).isEqualTo(88L);
		assertThat(saved.getSizeBytes()).isEqualTo((long) VALID_SM_V3.length);

		// 投影不得泄露对象存储内部坐标
		assertThat(projection)
			.containsEntry("appKey", "ak_1")
			.containsEntry("appRelease", "1.2.3")
			.containsEntry("filename", "app.js.MAP")
			.containsEntry("tenantId", "100009")
			.doesNotContainKeys("storageKey", "storagePlatform", "storageBasePath");
	}

	@Test
	void uploadFallsBackToDefaultTenantWhenAppTenantIsBlank() {
		when(appMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(app("ak_1", "  "));
		when(storage.save(anyString(), anyString(), anyString(), any()))
			.thenReturn(storedInfo(null, "sourcemap/ak_1/1.0/", "a.map"));
		when(sourcemapMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);

		MockMultipartFile file = new MockMultipartFile("file", "a.map", "application/json", VALID_SM_V3);
		service.upload(file, "ak_1", "1.0", 7L);

		ArgumentCaptor<TrackSourcemap> savedCap = ArgumentCaptor.forClass(TrackSourcemap.class);
		verify(sourcemapMapper).insertSelective(savedCap.capture());
		assertThat(savedCap.getValue().getTenantId()).isEqualTo(TenantConstants.DEFAULT_TENANT_ID);
		assertThat(savedCap.getValue().getStorageBasePath()).isEmpty();
	}

	@Test
	void reUploadOverwritesExistingMetadataRowInsteadOfInsertingDuplicate() {
		when(appMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(app("ak_1", "100001"));
		when(storage.save(eq("ak_1"), eq("1.0.0"), eq("app.js.map"), any()))
			.thenReturn(storedInfo("s3/", "sourcemap/ak_1/1.0.0/", "app.js.map"));
		TrackSourcemap existing = new TrackSourcemap();
		existing.setId(500L);
		existing.setAppKey("ak_1");
		existing.setAppRelease("1.0.0");
		existing.setFilename("app.js.map");
		existing.setTenantId("100001");
		when(sourcemapMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(existing);

		MockMultipartFile file = new MockMultipartFile("file", "app.js.map", "application/json", VALID_SM_V3);
		Map<String, Object> projection = service.upload(file, "ak_1", "1.0.0", 99L);

		verify(sourcemapMapper, never()).insertSelective(any());
		verify(sourcemapMapper).update(existing, true);
		assertThat(existing.getStorageKey()).isEqualTo("s3/sourcemap/ak_1/1.0.0/app.js.map");
		assertThat(existing.getCreateBy()).isEqualTo(99L);
		assertThat(projection).containsEntry("id", 500L).containsEntry("sizeBytes", (long) VALID_SM_V3.length);
	}

	@Test
	void pageValidatesAppKeyAndReturnsSafeProjection() {
		assertThatThrownBy(() -> service.page("", null, 1, 10)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.page("a".repeat(33), null, 1, 10)).isInstanceOf(ServiceException.class);
		when(appMapper.selectCountByQuery(any(QueryWrapper.class))).thenReturn(0L);
		assertThatThrownBy(() -> service.page("ak_missing", null, 1, 10)).isInstanceOf(ServiceException.class);

		when(appMapper.selectCountByQuery(any(QueryWrapper.class))).thenReturn(1L);
		TrackSourcemap row = new TrackSourcemap();
		row.setId(10L);
		row.setAppKey("ak_1");
		row.setAppRelease("2.0.0");
		row.setFilename("bundle.js.map");
		row.setStorageKey("secret/internal/path");
		row.setSizeBytes(1234L);
		when(sourcemapMapper.paginate(anyLong(), anyLong(), any(QueryWrapper.class)))
			.thenReturn(new Page<>(List.of(row), 1, 20, 1));

		Page<Map<String, Object>> page = service.page("ak_1", "2.0.0", 1, 20);
		assertThat(page.getTotalRow()).isEqualTo(1L);
		assertThat(page.getRecords()).hasSize(1);
		assertThat(page.getRecords().get(0))
			.containsEntry("filename", "bundle.js.map")
			.doesNotContainKeys("storageKey", "storagePlatform", "storageBasePath");
	}

	@Test
	void removeDeletesStorageBestEffortAndSoftDeletesRow() {
		when(sourcemapMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);
		assertThatThrownBy(() -> service.remove(404L)).isInstanceOf(ServiceException.class);

		TrackSourcemap row = new TrackSourcemap();
		row.setId(77L);
		row.setStoragePlatform("local-plus-1");
		row.setStorageBasePath("base/");
		row.setStorageKey("base/sourcemap/ak_1/1.0/a.map");
		when(sourcemapMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(row);
		when(storage.delete(anyString(), anyString(), anyString())).thenThrow(new RuntimeException("storage offline"));

		TrackSourcemap removed = service.remove(77L);
		assertThat(removed.getId()).isEqualTo(77L);
		verify(sourcemapMapper).deleteByQuery(any(QueryWrapper.class));
	}

	@Test
	void rawReturnsBytesAndWrapsMissingStorageGracefully() {
		TrackSourcemap row = new TrackSourcemap();
		row.setId(12L);
		row.setStoragePlatform("local-plus-1");
		row.setStorageBasePath("base/");
		row.setStorageKey("base/sourcemap/ak_1/1.0/a.map");
		when(sourcemapMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(row);
		when(storage.load("local-plus-1", "base/", "base/sourcemap/ak_1/1.0/a.map")).thenReturn(VALID_SM_V3);

		assertThat(service.raw(12L)).isEqualTo(VALID_SM_V3);

		when(storage.load(anyString(), anyString(), anyString())).thenThrow(new RuntimeException("NoSuchKey: internal bucket"));
		assertThatThrownBy(() -> service.raw(12L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("文件不存在，或存储已经下线")
			.hasMessageNotContaining("NoSuchKey");
	}

	@Test
	void storagePathAndFullKeyAndFileInfoReconstructionAreConsistent() {
		assertThat(TrackSourcemapStorage.pathOf("ak_1", "1.0.0")).isEqualTo("sourcemap/ak_1/1.0.0/");
		assertThat(TrackSourcemapStorage.fullKey("base/", "sourcemap/ak_1/1.0.0/", "app.js.map"))
			.isEqualTo("base/sourcemap/ak_1/1.0.0/app.js.map");
		assertThat(TrackSourcemapStorage.fullKey(null, "sourcemap/ak_1/1.0.0/", "app.js.map"))
			.isEqualTo("sourcemap/ak_1/1.0.0/app.js.map");

		FileStorageService fss = mock(FileStorageService.class);
		Downloader downloader = mock(Downloader.class);
		when(fss.download(any(FileInfo.class))).thenReturn(downloader);
		when(downloader.bytes()).thenReturn(VALID_SM_V3);
		when(fss.delete(any(FileInfo.class))).thenReturn(true);

		TrackSourcemapStorage realStorage = new TrackSourcemapStorage(fss);
		assertThat(realStorage.load("minio-1", "base/", "base/sourcemap/ak_1/1.0.0/app.js.map")).isEqualTo(VALID_SM_V3);
		assertThat(realStorage.delete("minio-1", "base/", "base/sourcemap/ak_1/1.0.0/app.js.map")).isTrue();

		ArgumentCaptor<FileInfo> cap = ArgumentCaptor.forClass(FileInfo.class);
		verify(fss).download(cap.capture());
		FileInfo info = cap.getValue();
		assertThat(info.getPlatform()).isEqualTo("minio-1");
		assertThat(info.getBasePath()).isEqualTo("base/");
		assertThat(info.getPath()).isEqualTo("sourcemap/ak_1/1.0.0/");
		assertThat(info.getFilename()).isEqualTo("app.js.map");
		assertThat(info.getUrl()).isEqualTo("base/sourcemap/ak_1/1.0.0/app.js.map");
	}
}
