package com.mugsun.boot.system;

import com.mugsun.boot.common.constant.OssConstants;
import com.mugsun.boot.system.entity.SysAttach;
import com.mugsun.boot.system.mapper.SysAttachMapper;
import com.mugsun.boot.system.service.AvatarUploadService;
import com.mugsun.boot.system.service.UserAvatarWriter;
import com.mybatisflex.core.query.QueryWrapper;
import com.mugsun.boot.system.service.OssService;
import com.mugsun.core.tool.exception.ServiceException;
import org.dromara.x.file.storage.core.FileInfo;
import org.dromara.x.file.storage.core.FileStorageService;
import org.dromara.x.file.storage.core.upload.UploadPretreatment;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.system.file.PendingObjectCleaner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** B4 头像专用上传：普通用户可传且为公开；非图片/伪造/超大拒绝 */
class AvatarUploadServiceTest {

	private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};

	private FileStorageService storage;
	private JdbcTransactionFixture db;
	private FileInfo info;
	private PendingObjectCleaner cleaner;
	private UploadPretreatment pre;
	private AvatarUploadService service;
	private SysAttachMapper mapper;
	private UserAvatarWriter writer;
	private OssService oss;
	private static final long ME = 7L;
	private static final String T = "100001";

	@BeforeEach
	void setUp() throws Exception {
		db = new JdbcTransactionFixture();
		cleaner = mock(PendingObjectCleaner.class);
		storage = mock(FileStorageService.class);
		pre = mock(UploadPretreatment.class);
		oss = mock(OssService.class);
		when(oss.activePlatform()).thenReturn("local-1");
		when(storage.of(any(org.springframework.web.multipart.MultipartFile.class))).thenReturn(pre);
		when(pre.setPlatform(anyString())).thenReturn(pre);
		when(pre.setPath(anyString())).thenReturn(pre);
		when(pre.putAttr(anyString(), any())).thenReturn(pre);
		when(pre.setSaveFilename(anyString())).thenReturn(pre);
		info = new FileInfo();
		info.setUrl("/file/public/avatar/x.png");
		when(pre.upload()).thenAnswer(call -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			return info;
		});
		mapper = mock(SysAttachMapper.class);
		writer = mock(UserAvatarWriter.class);
		when(mapper.insertSelective(any(SysAttach.class))).thenAnswer(call -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
			call.getArgument(0, SysAttach.class).setId(42L);
			return 1;
		});
		service = db.transactional(new AvatarUploadService(storage, oss, mapper, writer, cleaner, db.manager));
	}

	@AfterEach
	void close() {
		db.close();
	}

	@Test
	void ordinaryUserUploadsAvatarAsPublic() {
		SysAttach a = service.upload(new MockMultipartFile("file", "me.png", "image/png", PNG), ME);
		assertThat(a.getAccessLevel()).isEqualTo(OssConstants.ACCESS_PUBLIC);
		assertThat(a.getUrl()).isEqualTo("/auth/avatar/raw/42");
		verify(writer).write(ME, "/auth/avatar/raw/42");
		assertThat(a.getId()).isEqualTo(42L);
		assertThat(a.getCreateUser()).isEqualTo(ME);
		verifyNoInteractions(cleaner);
		verify(pre).putAttr(eq(OssConstants.ATTR_INTERNAL_OBJECT), anyString());
		verify(pre).setSaveFilename(matches("[0-9a-f]{32}[.]png"));
		verify(pre).setPath(AvatarUploadService.PATH_AVATAR);
		verify(pre).putAttr(OssConstants.ATTR_ACCESS, OssConstants.ACCESS_PUBLIC);
	}

	@Test
	void lostCommitAcknowledgementDefersCleanupEvenThoughAttachmentWasCommitted() {
		db.jdbc.execute("CREATE TABLE sys_attach (" + JdbcTransactionFixture.AUDIT
			+ ", url varchar, create_user bigint, access_level varchar)");
		var manager = new DataSourceTransactionManager(db.jdbc.getDataSource()) {
			@Override
			protected void doCommit(DefaultTransactionStatus status) {
				super.doCommit(status);
				throw new TransactionSystemException("commit confirmation lost");
			}
		};
		service = db.transactional(new AvatarUploadService(storage, oss, db.mapper(SysAttachMapper.class),
			writer, cleaner, manager));
		long earliest = System.currentTimeMillis() + 60_000L;
		assertThatThrownBy(() -> service.upload(new MockMultipartFile("file", "me.png", "image/png", PNG), ME))
			.hasMessage("commit confirmation lost");
		assertThat(db.jdbc.queryForObject("SELECT count(*) FROM sys_attach", Integer.class)).isOne();
		verify(cleaner).enqueueFreshAfter(eq(info), longThat(time -> time >= earliest));
		verifyNoMoreInteractions(cleaner);
	}

	@Test
	void rollbackAfterBindingFailureCleansOnlyNewObjectOutsideTransaction() {
		db.jdbc.execute("CREATE TABLE sys_attach (" + JdbcTransactionFixture.AUDIT
			+ ", url varchar, create_user bigint, access_level varchar)");
		service = db.transactional(new AvatarUploadService(storage, oss, db.mapper(SysAttachMapper.class),
			writer, cleaner, db.manager));
		doAnswer(call -> {
			assertThat(db.jdbc.queryForObject("SELECT count(*) FROM sys_attach", Integer.class)).isOne();
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
			throw new IllegalStateException("write failed");
		}).when(writer).write(eq(ME), anyString());
		doAnswer(call -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			return null;
		}).when(cleaner).deleteOrEnqueue(info, true);
		assertThatThrownBy(() -> service.upload(new MockMultipartFile("file", "me.png", "image/png", PNG), ME))
			.hasMessage("write failed");
		assertThat(db.jdbc.queryForObject("SELECT count(*) FROM sys_attach", Integer.class)).isZero();
		verify(cleaner).deleteOrEnqueue(info, true);
	}

	@Test
	void missingAttachmentIdAlsoCompensates() {
		doReturn(1).when(mapper).insertSelective(any(SysAttach.class));
		assertThatThrownBy(() -> service.upload(new MockMultipartFile("file", "me.png", "image/png", PNG), ME))
			.isInstanceOf(ServiceException.class);
		verifyNoInteractions(writer);
		verify(cleaner).deleteOrEnqueue(info, true);
	}

	@Test
	void failedRegistrationCleansUpBeforeAnyBinding() {
		doThrow(new IllegalStateException("insert failed")).when(mapper).insertSelective(any(SysAttach.class));
		assertThatThrownBy(() -> service.upload(new MockMultipartFile("file", "me.png", "image/png", PNG), ME))
			.hasMessage("insert failed");
		verifyNoInteractions(writer);
		verify(cleaner).deleteOrEnqueue(info, true);
	}

	@Test
	void missingUserFailsBinding() {
		try (var ignored = mockStatic(com.mybatisflex.core.row.Db.class)) {
			assertThatThrownBy(() -> new UserAvatarWriter().write(ME, "/auth/avatar/raw/42"))
				.isInstanceOf(ServiceException.class);
		}
	}

	@Test
	void nonImageRejected() {
		assertThatThrownBy(() -> service.upload(new MockMultipartFile("file", "a.pdf", "application/pdf", PNG), ME))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.upload(new MockMultipartFile("file", "a.svg", "image/svg+xml", "<svg/>".getBytes()), ME))
			.isInstanceOf(ServiceException.class);
		verify(storage, never()).of(any(org.springframework.web.multipart.MultipartFile.class));
	}

	@Test
	void spoofedImageRejected() {
		assertThatThrownBy(() -> service.upload(new MockMultipartFile("file", "a.png", "image/png", "<html>".getBytes()), ME))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.upload(new MockMultipartFile("file", "a.png", "text/html", PNG), ME))
			.isInstanceOf(ServiceException.class);
	}

	@Test
	void oversizeRejected() {
		byte[] big = new byte[(int) AvatarUploadService.MAX_SIZE + 1];
		System.arraycopy(PNG, 0, big, 0, PNG.length);
		assertThatThrownBy(() -> service.upload(new MockMultipartFile("file", "big.png", "image/png", big), ME))
			.isInstanceOf(ServiceException.class);
	}

	@Test
	void emptyRejected() {
		assertThatThrownBy(() -> service.upload(null, ME)).isInstanceOf(ServiceException.class);
	}

	private SysAttach stored(Long owner, String tenant, String access, String path) {
		SysAttach a = new SysAttach();
		a.setId(42L);
		a.setCreateUser(owner);
		a.setTenantId(tenant);
		a.setAccessLevel(access);
		a.setPath(path);
		a.setUrl("http://127.0.0.1:8080/file/mugsun/" + path + "x.png");
		when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(a);
		when(mapper.selectOneById(any())).thenReturn(a);
		return a;
	}

	@Test
	void rawOnlyServesAvatarArea() {
		stored(ME, T, OssConstants.ACCESS_PUBLIC, AvatarUploadService.PATH_AVATAR);
		assertThat(service.requireServable(42L).getId()).isEqualTo(42L);
		stored(ME, T, OssConstants.ACCESS_PUBLIC, OssConstants.PATH_PUBLIC);
		assertThatThrownBy(() -> service.requireServable(42L)).isInstanceOf(ServiceException.class);
		stored(ME, T, OssConstants.ACCESS_PRIVATE, AvatarUploadService.PATH_AVATAR);
		assertThatThrownBy(() -> service.requireServable(42L)).isInstanceOf(ServiceException.class);
	}
}
