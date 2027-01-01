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
import org.dromara.x.file.storage.core.upload.UploadPretreatment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.track.job.TrackJobGuard;
import org.dromara.x.file.storage.spring.SpringFileStorageProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.InputStream;
import static org.mockito.Mockito.doAnswer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
	private JdbcTransactionFixture db;
	private TrackSourcemapJournal journal;

	@AfterEach
	void close() {
		db.close();
	}

	@BeforeEach
	void setUp() throws Exception {
		db = new JdbcTransactionFixture();
		db.jdbc.execute("CREATE TABLE track_sourcemap (app_key varchar, app_release varchar, filename varchar,"
			+ " storage_platform varchar, storage_key varchar, is_deleted int)");
		String migration = Files.readString(Path.of("src/main/resources/db/track/migration/T7__track_application_scoped_identity.sql"));
		db.jdbc.execute(migration.substring(migration.indexOf("CREATE TABLE track_sourcemap_gc")));
		sourcemapMapper = mock(TrackSourcemapMapper.class);
		appMapper = mock(TrackAppMapper.class);
		storage = mock(TrackSourcemapStorage.class);
		when(sourcemapMapper.insertSelective(any(TrackSourcemap.class))).thenReturn(1);
		when(sourcemapMapper.updateByQuery(any(TrackSourcemap.class), any(QueryWrapper.class))).thenReturn(1);
		when(sourcemapMapper.deleteByQuery(any(QueryWrapper.class))).thenReturn(1);
		when(storage.delete(anyString(), anyString(), anyString())).thenReturn(true);
		journal = new TrackSourcemapJournal(db.jdbc.getDataSource(), storage, mock(TrackJobGuard.class));
		service = new TrackSourcemapService(sourcemapMapper, appMapper, storage, journal);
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
		when(unreadable.getInputStream()).thenThrow(new IOException("disk error"));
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
		when(storage.plan(eq("ak_1"), eq("1.2.3")))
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
		when(storage.plan(anyString(), anyString()))
			.thenReturn(storedInfo(null, "sourcemap/ak_1/1.0/", "a.map"));
		when(sourcemapMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);

		MockMultipartFile file = new MockMultipartFile("file", "a.map", "application/json", VALID_SM_V3);
		service.upload(file, "ak_1", "1.0", 7L);

		ArgumentCaptor<TrackSourcemap> savedCap = ArgumentCaptor.forClass(TrackSourcemap.class);
		verify(sourcemapMapper).insertSelective(savedCap.capture());
		assertThat(savedCap.getValue().getTenantId()).isEqualTo(TenantConstants.DEFAULT_TENANT_ID);
		assertThat(savedCap.getValue().getStorageBasePath()).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void insertFailureDeletesNewObjectAndPreservesDatabaseError(boolean cleanupFails) {
		when(appMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(app("ak_1", "100001"));
		when(storage.plan(anyString(), anyString()))
			.thenReturn(storedInfo("s3/", "sourcemap/ak_1/1.0.0/", "v2.map"));
		when(sourcemapMapper.insertSelective(any(TrackSourcemap.class))).thenThrow(new IllegalStateException("insert"));
		if (cleanupFails) {
			when(storage.delete(anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("cleanup"));
		}
		assertThatThrownBy(this::upload).isInstanceOf(IllegalStateException.class).hasMessage("insert");
		verify(storage).delete("local-plus-1", "s3/", "s3/sourcemap/ak_1/1.0.0/v2.map");
	}

	private Map<String, Object> upload() {
		return service.upload(new MockMultipartFile("file", "app.js.map", "application/json", VALID_SM_V3),
			"ak_1", "1.0.0", 99L);
	}

	private TrackSourcemap prepareReplacement() {
		when(appMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(app("ak_1", "100001"));
		when(storage.plan(eq("ak_1"), eq("1.0.0")))
			.thenReturn(storedInfo("s3/", "sourcemap/ak_1/1.0.0/", "v2.map"));
		TrackSourcemap existing = new TrackSourcemap();
		existing.setId(500L);
		existing.setAppKey("ak_1");
		existing.setAppRelease("1.0.0");
		existing.setFilename("app.js.map");
		existing.setTenantId("100001");
		existing.setStoragePlatform("old");
		existing.setStorageBasePath("base/");
		existing.setStorageKey("base/sourcemap/ak_1/1.0.0/app.js.map");
		when(sourcemapMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(existing);
		return existing;
	}

	@Test
	void failedReplacementRemovesOnlyNewObject() {
		var existing = prepareReplacement();
		when(sourcemapMapper.updateByQuery(any(TrackSourcemap.class), any(QueryWrapper.class)))
			.thenThrow(new IllegalStateException("update"));
		assertThatThrownBy(this::upload).isInstanceOf(IllegalStateException.class).hasMessage("update");
		verify(storage).delete("local-plus-1", "s3/", "s3/sourcemap/ak_1/1.0.0/v2.map");
		verify(storage, never()).delete(eq("old"), anyString(), anyString());
		assertThat(existing.getStorageKey()).isEqualTo("base/sourcemap/ak_1/1.0.0/app.js.map");
	}

	@Test
	void concurrentVersionChangeRecoversOnlyLosingUpload() {
		prepareReplacement();
		when(sourcemapMapper.updateByQuery(any(TrackSourcemap.class), any(QueryWrapper.class))).thenReturn(0);
		assertThatThrownBy(this::upload).isInstanceOf(ServiceException.class);
		verify(storage).delete("local-plus-1", "s3/", "s3/sourcemap/ak_1/1.0.0/v2.map");
		verify(storage, never()).delete(eq("old"), anyString(), anyString());
	}

	@Test
	void rollbackKeepsPreviouslyCommittedObject() {
		prepareReplacement();
		when(sourcemapMapper.updateByQuery(any(TrackSourcemap.class), any(QueryWrapper.class))).thenAnswer(inv -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void beforeCommit(boolean readOnly) {
					verify(storage, never()).delete(anyString(), anyString(), anyString());
					throw new IllegalStateException("rollback");
				}
			});
			return 1;
		});
		assertThatThrownBy(this::upload).hasMessage("rollback");
		verify(storage).delete("local-plus-1", "s3/", "s3/sourcemap/ak_1/1.0.0/v2.map");
		verify(storage, never()).delete(eq("old"), anyString(), anyString());
		assertThat(countIntents()).isZero();
	}

	@Test
	void reUploadReplacesMetadataBeforeDeletingPreviousObject() {
		TrackSourcemap existing = prepareReplacement();
		Map<String, Object> projection = upload();
		verify(sourcemapMapper, never()).insertSelective(any());
		var saved = ArgumentCaptor.forClass(TrackSourcemap.class);
		var order = inOrder(sourcemapMapper, storage);
		order.verify(sourcemapMapper).updateByQuery(saved.capture(), any(QueryWrapper.class));
		order.verify(storage).delete("old", "base/", existing.getStorageKey());
		assertThat(saved.getValue().getStorageKey()).isEqualTo("s3/sourcemap/ak_1/1.0.0/v2.map");
		assertThat(saved.getValue().getCreateBy()).isEqualTo(99L);
		assertThat(projection).containsEntry("id", 500L).containsEntry("sizeBytes", (long) VALID_SM_V3.length);

		when(sourcemapMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(saved.getValue());
		when(storage.load("local-plus-1", "s3/", saved.getValue().getStorageKey())).thenReturn(VALID_SM_V3);
		assertThat(service.raw(500L)).isEqualTo(VALID_SM_V3);
		service.remove(500L);
		verify(storage).delete("local-plus-1", "s3/", saved.getValue().getStorageKey());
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
	void storageUsesDistinctKeysForRepeatedUploadsOfSameFilename() {
		var files = mock(FileStorageService.class);
		var upload = mock(UploadPretreatment.class, RETURNS_SELF);
		var properties = new SpringFileStorageProperties();
		var local = new SpringFileStorageProperties.SpringLocalPlusConfig();
		local.setPlatform("v1");
		properties.setLocalPlus(List.of(local));
		when(files.getDefaultPlatform()).thenReturn("v1");
		when(files.of(any(java.io.File.class))).thenReturn(upload);
		var realStorage = new TrackSourcemapStorage(files, properties);
		for (int i = 0; i < 2; i++) {
			var plan = realStorage.plan("v1", "v1");
			when(upload.upload()).thenReturn(plan);
			realStorage.save(plan, "app.js.map", Path.of("v1.map"));
		}
		var names = ArgumentCaptor.forClass(String.class);
		verify(upload, times(2)).setOriginalFilename("app.js.map");
		verify(upload, times(2)).setSaveFilename(names.capture());
		assertThat(names.getAllValues()).doesNotHaveDuplicates().allSatisfy(name ->
			assertThat(name).endsWith(".map").isNotEqualTo("app.js.map"));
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

		TrackSourcemapStorage realStorage = new TrackSourcemapStorage(fss, new SpringFileStorageProperties());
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

	private int countIntents() {
		return db.jdbc.queryForObject("SELECT count(*) FROM track_sourcemap_gc", Integer.class);
	}

	private void expireIntents() {
		db.jdbc.update("UPDATE track_sourcemap_gc SET due_at = ?", java.time.LocalDateTime.of(2000, 1, 1, 0, 0));
	}

	@Test
	void uploadIntentSurvivesProcessLossAndLatePublicationCannotResurrectIt() {
		var row = prepareReplacement();
		var pending = journal.reserve(row);
		assertThat(journal.sweep()).isZero();
		expireIntents();
		var restarted = new TrackSourcemapJournal(db.jdbc.getDataSource(), storage, mock(TrackJobGuard.class));
		assertThat(restarted.sweep()).isOne();
		verify(storage).delete("old", "base/", row.getStorageKey());
		assertThat(countIntents()).isZero();
		assertThatThrownBy(() -> restarted.commit(pending, null, () -> {
			throw new AssertionError();
		})).isInstanceOf(ServiceException.class);
	}

	@Test
	void failedOldObjectDeleteIsDurableAndRetriesOnlyAfterCommit() {
		var row = prepareReplacement();
		when(storage.delete("old", "base/", row.getStorageKey())).thenAnswer(inv -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			return false;
		}).thenReturn(true);
		upload();
		assertThat(countIntents()).isOne();
		assertThat(journal.sweep()).isZero();
		expireIntents();
		assertThat(journal.sweep()).isOne();
		assertThat(countIntents()).isZero();
		verify(storage, times(2)).delete("old", "base/", row.getStorageKey());
		verify(storage, never()).delete(eq("local-plus-1"), anyString(), anyString());
	}

	@Test
	void partiallyUploadedObjectIsRecoveredEvenWhenFirstDeleteFails() {
		prepareReplacement();
		doAnswer(inv -> {
			assertThat(countIntents()).isOne();
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			throw new IllegalStateException("upload");
		}).when(storage).save(any(), anyString(), any());
		when(storage.delete(anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("v1")).thenReturn(true);
		assertThatThrownBy(this::upload).hasMessage("upload");
		assertThat(countIntents()).isOne();
		expireIntents();
		journal.sweep();
		assertThat(countIntents()).isZero();
		verify(sourcemapMapper, never()).updateByQuery(any(TrackSourcemap.class), any(QueryWrapper.class));
	}

	@Test
	void completedIntentCannotDeleteLiveObjectEvenIfCommitAcknowledgementIsLost() {
		var row = prepareReplacement();
		var pending = journal.reserve(row);
		journal.commit(pending, null, () -> db.jdbc.update("INSERT INTO track_sourcemap VALUES (?, ?, ?, ?, ?, 0)",
			row.getAppKey(), row.getAppRelease(), row.getFilename(), row.getStoragePlatform(), row.getStorageKey()));
		journal.collect(pending.id(), false);
		journal.commit(pending, null, () -> { throw new AssertionError(); });
		journal.uploadFailed(pending);
		assertThat(countIntents()).isZero();
		verify(storage, never()).delete(anyString(), anyString(), anyString());
	}

	@ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(strings = {
		"{\"sources\":[],\"mappings\":\"\"}",
		"{\"version\":2,\"sources\":[],\"mappings\":\"\"}",
		"{\"version\":3,\"sources\":[1],\"mappings\":\"\"}",
		"{\"version\":3,\"sources\":{},\"mappings\":\"\"}",
		"{\"version\":3,\"sources\":[],\"mappings\":\"\"}{}",
		"{\"version\":3,\"sources\":[],\"mappings\":\"\",\"mappings\":\"\"}"
	})
	void rejectsInvalidStructureBeforeStorage(String invalid) {
		when(appMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(app("v1", "s1"));
		var file = new MockMultipartFile("file", "v1.map", "application/json", invalid.getBytes(StandardCharsets.UTF_8));
		assertThatThrownBy(() -> service.upload(file, "v1", "v1", 1L)).isInstanceOf(ServiceException.class);
		verify(storage, never()).plan(anyString(), anyString());
		assertThat(countIntents()).isZero();
	}

	@ParameterizedTest
	@ValueSource(ints = {0, 1})
	void streamsActualBytesEvenWhenDeclaredLengthIsSmaller(int excess) throws Exception {
		byte[] prefix = "{\"version\":3,\"sources\":[\"v1\"],\"mappings\":\"".getBytes(StandardCharsets.UTF_8);
		byte[] suffix = "\"}".getBytes(StandardCharsets.UTF_8);
		long total = com.mugsun.boot.common.constant.TrackConstants.SOURCEMAP_MAX_BYTES + excess;
		InputStream repeat = new InputStream() {
			long left = total - prefix.length - suffix.length;

			@Override
			public int read() {
				throw new AssertionError("expected bounded bulk reads");
			}

			@Override
			public int read(byte[] dst, int offset, int len) {
				if (left == 0) return -1;
				assertThat(len).isLessThanOrEqualTo(16384);
				int n = (int) Math.min(left, len);
				java.util.Arrays.fill(dst, offset, offset + n, (byte) 'A');
				left -= n;
				return n;
			}
		};
		var stream = new java.io.SequenceInputStream(java.util.Collections.enumeration(
			List.of(new java.io.ByteArrayInputStream(prefix), repeat, new java.io.ByteArrayInputStream(suffix))));
		MultipartFile file = mock(MultipartFile.class);
		when(file.getOriginalFilename()).thenReturn("v1.map");
		when(file.getSize()).thenReturn(1L);
		when(file.getInputStream()).thenReturn(stream);
		when(appMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(app("v1", "s1"));
		when(storage.plan("v1", "v1")).thenReturn(storedInfo("", "sourcemap/v1/v1/", "v1.map"));
		if (excess > 0) {
			assertThatThrownBy(() -> service.upload(file, "v1", "v1", 1L)).hasMessageContaining("20MB");
			verify(storage, never()).plan(anyString(), anyString());
		} else {
			var sha = java.security.MessageDigest.getInstance("SHA-256");
			doAnswer(inv -> {
				Path path = inv.getArgument(2);
				assertThat(Files.size(path)).isEqualTo(total);
				assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
				assertThat(countIntents()).isOne();
				try (var in = new java.security.DigestInputStream(Files.newInputStream(path), sha)) {
					in.transferTo(java.io.OutputStream.nullOutputStream());
				}
				return null;
			}).when(storage).save(any(), anyString(), any());
			assertThat(service.upload(file, "v1", "v1", 1L)).containsEntry("sizeBytes", total);
			var saved = ArgumentCaptor.forClass(TrackSourcemap.class);
			verify(sourcemapMapper).insertSelective(saved.capture());
			assertThat(saved.getValue().getContentSha256()).isEqualTo(java.util.HexFormat.of().formatHex(sha.digest()));
			var tmp = ArgumentCaptor.forClass(Path.class);
			verify(storage).save(any(), anyString(), tmp.capture());
			assertThat(tmp.getValue()).doesNotExist();
		}
		verify(file, never()).getBytes();
		assertThat(countIntents()).isZero();
	}

	@Test
	void slowUploadCompletingAfterTheSweeperStillHasDurableCleanup() {
		prepareReplacement();
		doAnswer(inv -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			expireIntents();
			assertThat(journal.sweep()).isOne();
			assertThat(countIntents()).isZero();
			// 首次回收发生在写入完成前，此时才收到上传成功回执。
			return null;
		}).when(storage).save(any(), anyString(), any());
		when(storage.delete(anyString(), anyString(), anyString())).thenReturn(true, false, true);
		assertThatThrownBy(this::upload).isInstanceOf(ServiceException.class);
		verify(sourcemapMapper, never()).updateByQuery(any(TrackSourcemap.class), any(QueryWrapper.class));
		verify(storage, never()).delete(eq("old"), anyString(), anyString());
		assertThat(countIntents()).isOne();
		expireIntents();
		assertThat(journal.sweep()).isOne();
		assertThat(countIntents()).isZero();
	}

	@Test
	void lateStorageFailureAfterSweepReRegistersThePartialUpload() {
		prepareReplacement();
		doAnswer(inv -> {
			expireIntents();
			assertThat(journal.sweep()).isOne();
			throw new IllegalStateException("v1");
		}).when(storage).save(any(), anyString(), any());
		when(storage.delete(anyString(), anyString(), anyString())).thenReturn(true, false, true);
		assertThatThrownBy(this::upload).hasMessage("v1");
		assertThat(countIntents()).isOne();
		expireIntents();
		assertThat(journal.sweep()).isOne();
		assertThat(countIntents()).isZero();
		verify(storage, never()).delete(eq("old"), anyString(), anyString());
	}
}
