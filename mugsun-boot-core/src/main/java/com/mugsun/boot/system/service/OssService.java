package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.OssConstants;
import com.mugsun.boot.system.entity.SysOss;
import com.mugsun.boot.system.mapper.SysOssMapper;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import org.dromara.x.file.storage.core.FileStorageProperties;
import org.dromara.x.file.storage.core.FileStorageService;
import org.dromara.x.file.storage.core.platform.AliyunOssFileStorage;
import org.dromara.x.file.storage.core.platform.AliyunOssFileStorageClientFactory;
import org.dromara.x.file.storage.core.platform.FileStorage;
import org.dromara.x.file.storage.core.platform.LocalPlusFileStorage;
import org.dromara.x.file.storage.core.platform.MinioFileStorage;
import org.dromara.x.file.storage.core.platform.MinioFileStorageClientFactory;
import io.minio.MinioClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 对象存储配置解析：按启用配置动态注册并选用 x-file-storage 存储平台，实现渠道运行时切换。
 * <p>category 固定键（{@link OssConstants}）映射 Java 配置类，禁类名入库；未知类别/缺必填项 fail-fast。
 * <p>热更新：volatile 配置指纹（行全字段拼接）+ synchronized 双检重建（同 MailNotifyChannel 范式），
 * 切主（enable 互斥）或编辑启用行后下一次取用即生效，无需重启。
 */
@Service
public class OssService {

	private static final Logger log = LoggerFactory.getLogger(OssService.class);

	private final FileStorageService fileStorageService;
	private final SysOssMapper ossMapper;

	/** 已注册启用配置指纹 + 平台名（指纹一致直接复用，变更时双检重建） */
	private volatile String fingerprint;
	private volatile String platform;

	public OssService(FileStorageService fileStorageService, SysOssMapper ossMapper) {
		this.fileStorageService = fileStorageService;
		this.ossMapper = ossMapper;
	}

	/** 不用 synchronized：锁内有阻塞 IO，虚拟线程在 synchronized 上会钉住载体线程（JDK 21） */
	private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();

	/** 当前启用的存储平台名；无启用配置时回退 yaml 默认平台 */
	public String activePlatform() {
		SysOss oss = ossMapper.selectOneByQuery(
			QueryWrapper.create().eq("status", OssConstants.STATUS_ENABLE).orderBy("id", false));
		if (oss == null) {
			return fileStorageService.getDefaultPlatform();
		}
		String fp = fingerprintOf(oss);
		if (!fp.equals(fingerprint)) {
			lock.lock();
			try {
				if (!fp.equals(fingerprint)) {
					register(oss);
					this.platform = oss.getOssCode();
					this.fingerprint = fp;
					log.info("对象存储平台已按启用配置重建 platform={}, category={}", oss.getOssCode(), oss.getCategory());
				}
			} finally {
				lock.unlock();
			}
		}
		return platform;
	}

	/** 存储平台是否仍注册在案（平台配置被删/下线的历史附件据此标记不可下载，前端预览据此跳过） */
	public boolean platformRegistered(String platform) {
		if (platform == null || platform.isBlank()) {
			return false;
		}
		if (fileStorageService.getDefaultPlatform().equals(platform)) {
			return true;
		}
		return fileStorageService.getFileStorageList().stream()
			.anyMatch(fs -> platform.equals(fs.getPlatform()));
	}

	/**
	 * 平台所属类别（local/minio/aliyun/tencent/huawei/qiniu/s3）：DB 注册平台查 sys_oss 行；
	 * yaml 默认平台及配置行已删的历史平台按 local 处理（本地下载语义兜底）。
	 */
	public String categoryOf(String platform) {
		if (platform == null || fileStorageService.getDefaultPlatform().equals(platform)) {
			return OssConstants.CATEGORY_LOCAL;
		}
		SysOss oss = ossMapper.selectOneByQuery(
			QueryWrapper.create().eq("oss_code", platform).orderBy("id", false));
		return oss == null ? OssConstants.CATEGORY_LOCAL : oss.getCategory();
	}

	/**
	 * 按平台 url 组成规则预算对象访问 url（与 x-file-storage 平台 save 后的 FileInfo.url 一致：
	 * domain + basePath + path + filename；domain 空时退化为对象键）。
	 * DB 注册平台 basePath 固定空串，与注册逻辑保持一致。
	 */
	public String predictUrl(String platform, String path, String filename) {
		SysOss oss = ossMapper.selectOneByQuery(
			QueryWrapper.create().eq("oss_code", platform).orderBy("id", false));
		String domain = oss == null || oss.getDomain() == null ? "" : oss.getDomain();
		return domain + path + filename;
	}

	/** 配置指纹：启用行全字段拼接，任一字段变更即触发重建（update_time 秒级精度不足以覆盖同秒连改，故取全字段） */
	private String fingerprintOf(SysOss oss) {
		return String.join("|", String.valueOf(oss.getId()), n(oss.getOssCode()), n(oss.getCategory()),
			n(oss.getEndpoint()), n(oss.getAccessKey()), n(oss.getSecretKey()), n(oss.getBucketName()),
			n(oss.getDomain()), n(oss.getStoragePath()));
	}

	private String n(String v) {
		return v == null ? "" : v;
	}

	/** 按启用配置重建存储平台：先关闭并移除同名旧注册再追加，确保配置变更即时生效、client 不泄漏 */
	private void register(SysOss oss) {
		List<FileStorage> list = fileStorageService.getFileStorageList();
		list.removeIf(fs -> {
			if (oss.getOssCode().equals(fs.getPlatform())) {
				try {
					fs.close();
				} catch (Exception e) {
					log.warn("关闭旧存储平台实例失败 platform={}: {}", oss.getOssCode(), e.getMessage());
				}
				return true;
			}
			return false;
		});
		list.add(buildStorage(oss));
	}

	/** 按 category 固定键构建存储平台（禁类名入库：库表只存类别键，Java 类映射收敛于此） */
	FileStorage buildStorage(SysOss oss) {
		switch (oss.getCategory() == null ? "" : oss.getCategory()) {
			case OssConstants.CATEGORY_LOCAL:
				return buildLocal(oss);
			case OssConstants.CATEGORY_MINIO:
				return buildS3Compatible(oss, "MinIO");
			case OssConstants.CATEGORY_ALIYUN:
				return buildAliyun(oss);
			case OssConstants.CATEGORY_TENCENT:
				return buildS3Compatible(oss, "腾讯云 COS");
			case OssConstants.CATEGORY_HUAWEI:
				return buildS3Compatible(oss, "华为云 OBS");
			case OssConstants.CATEGORY_QINIU:
				return buildS3Compatible(oss, "七牛云 Kodo");
			case OssConstants.CATEGORY_S3:
				return buildS3Compatible(oss, "S3 兼容存储");
			default:
				throw new ServiceException("不支持的存储类型。请选择本地存储、MinIO、阿里云、腾讯云、华为云、七牛云或 S3 兼容存储");
		}
	}

	/**
	 * 检查这一套配置能不能用：本地试写一个文件再删掉；远程只确认地址能连上，不把连接原文返回给页面。
	 */
	public String probe(SysOss oss) {
		if (oss == null) {
			throw new ServiceException("请从列表里选择一套存储后再检查");
		}
		if (OssConstants.CATEGORY_LOCAL.equals(oss.getCategory())) {
			return probeLocal(oss);
		}
		buildStorage(oss);
		String endpoint = oss.getEndpoint() == null ? "" : oss.getEndpoint().trim();
		String url = endpoint.startsWith("http://") || endpoint.startsWith("https://") ? endpoint : "http://" + endpoint;
		try {
			URI uri = URI.create(url);
			String host = uri.getHost();
			int port = uri.getPort();
			if (host == null || host.isBlank()) {
				throw new ServiceException("服务地址看不懂。请写成 http://主机:端口 这样的形式后再检查");
			}
			if (port < 0) {
				port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
			}
			try (Socket socket = new Socket()) {
				socket.connect(new InetSocketAddress(host, port), 2000);
			}
		} catch (ServiceException ex) {
			throw ex;
		} catch (RuntimeException | java.io.IOException ex) {
			log.warn("对象存储检查没有连上 category={}", oss.getCategory());
			throw new ServiceException("这套存储暂时连不上。请检查地址、桶名和密钥是否正确后再试");
		}
		return "地址可以连上。启用后，新上传的文件会存到这套存储";
	}

	private String probeLocal(SysOss oss) {
		if (oss.getStoragePath() == null || oss.getStoragePath().isBlank()) {
			throw new ServiceException("本地存储请填写目录。请先在表单里填好本机目录再检查");
		}
		Path dir = Path.of(oss.getStoragePath().trim());
		if (!Files.isDirectory(dir)) {
			throw new ServiceException("这个目录还不存在，或不是文件夹。请先在服务器上建好目录后再检查");
		}
		if (!Files.isWritable(dir)) {
			throw new ServiceException("应用写不了这个目录。请检查目录权限后再试");
		}
		Path file = dir.resolve("mugsun-probe-" + System.nanoTime() + ".txt");
		try {
			Files.writeString(file, "ok");
			Files.deleteIfExists(file);
		} catch (java.io.IOException ex) {
			try {
				Files.deleteIfExists(file);
			} catch (java.io.IOException ignored) {
				log.warn("清理试写文件失败");
			}
			throw new ServiceException("试写文件没有成功。请检查目录权限后再试");
		}
		return "这个目录可以写入。启用后，新上传的文件会存到这里";
	}

	private FileStorage buildLocal(SysOss oss) {
		require(oss.getStoragePath(), "本地存储请填写目录。请先在表单里填好本机目录再保存");
		FileStorageProperties.LocalPlusConfig config = new FileStorageProperties.LocalPlusConfig();
		config.setPlatform(oss.getOssCode());
		config.setStoragePath(oss.getStoragePath());
		config.setBasePath("");
		config.setDomain(oss.getDomain() == null ? "" : oss.getDomain());
		return new LocalPlusFileStorage(config);
	}

	/** 构建 MinIO 及标准 S3v4 兼容存储平台（MinIO / RustFS / AWS S3 / 腾讯云 COS / 华为云 OBS / 七牛云 Kodo） */
	private FileStorage buildS3Compatible(SysOss oss, String vendorLabel) {
		if (OssConstants.CATEGORY_MINIO.equals(oss.getCategory())) {
			require(oss.getEndpoint(), "MinIO 请填写服务地址。写成 http://主机:端口 后再保存");
			require(oss.getBucketName(), "MinIO 请填写桶名后再保存");
			require(oss.getAccessKey(), "MinIO 请填写 AccessKey 后再保存");
			require(oss.getSecretKey(), "MinIO 请填写 SecretKey 后再保存");
		} else {
			require(oss.getEndpoint(), "请填写服务地址后再保存");
			require(oss.getBucketName(), "请填写桶名后再保存");
			require(oss.getAccessKey(), "请填写 AccessKey 后再保存");
			require(oss.getSecretKey(), "请填写 SecretKey 后再保存");
		}
		FileStorageProperties.MinioConfig config = new FileStorageProperties.MinioConfig();
		config.setPlatform(oss.getOssCode());
		config.setEndPoint(oss.getEndpoint());
		config.setAccessKey(oss.getAccessKey());
		config.setSecretKey(oss.getSecretKey());
		config.setBucketName(oss.getBucketName());
		config.setBasePath("");
		// 平台 url = domain + basePath + path + filename 直接拼接，domain 必须空串兜底（null 会拼出 "null" 前缀）
		config.setDomain(oss.getDomain() == null ? "" : oss.getDomain());
		log.debug("构建 S3 兼容对象存储平台 platform={}, vendor={}", oss.getOssCode(), vendorLabel);
		MinioFileStorageClientFactory clientFactory = new MinioFileStorageClientFactory(config);
		// 华为云 OBS 禁止路径风格（403 VirtualHostDomainRequired），2024 年后新建的腾讯云 COS 桶同样只认虚拟主机风格。
		// 默认工厂只设端点和凭据、不设地域也不开虚拟风格（新桶的地域探测本身就是路径风格请求、探测就会失败），
		// 所以这两个厂商在这里预建带地域的客户端并打开虚拟风格，塞进工厂（工厂懒建时直接用这一把）。
		if (OssConstants.CATEGORY_HUAWEI.equals(oss.getCategory())
			|| OssConstants.CATEGORY_TENCENT.equals(oss.getCategory())
			|| OssConstants.CATEGORY_QINIU.equals(oss.getCategory())) {
			String region = regionOfEndpoint(oss.getEndpoint(), oss.getCategory());
			if (region == null) {
				throw new ServiceException(OssConstants.CATEGORY_HUAWEI.equals(oss.getCategory())
					? "华为云 OBS 的服务地址要写成带地域的 obs.地域.myhuaweicloud.com，例如 https://obs.cn-north-4.myhuaweicloud.com"
					: OssConstants.CATEGORY_QINIU.equals(oss.getCategory())
						? "七牛云 Kodo 的服务地址要写成带地域的 s3.地域.qiniucs.com，例如 https://s3.cn-east-1.qiniucs.com"
						: "腾讯云 COS 的服务地址要写成带地域的 cos.地域.myqcloud.com，例如 https://cos.ap-guangzhou.myqcloud.com");
			}
			MinioClient client = MinioClient.builder()
				.endpoint(oss.getEndpoint().trim())
				.credentials(oss.getAccessKey(), oss.getSecretKey())
				.region(region)
				.build();
			// 七牛两种风格都支持、保持默认路径风格；华为/腾讯强制虚拟主机（新桶只认它，旧桶同样支持虚拟主机风格）
			if (!OssConstants.CATEGORY_QINIU.equals(oss.getCategory())) {
				client.enableVirtualStyleEndpoint();
			}
			clientFactory.setClient(client);
		}
		return new MinioFileStorage(config, clientFactory);
	}

	/**
	 * 从厂商端点里读地域：华为 {@code obs.<region>.myhuaweicloud.com}、腾讯 {@code cos.<region>.myqcloud.com}，
	 * 读不到为 null（调用方报错让用户把地址补成带地域的写法，不猜默认地域——猜错地域签名会失败、报错还对不上）。
	 */
	static String regionOfEndpoint(String endpoint, String category) {
		if (endpoint == null || endpoint.isBlank()) {
			return null;
		}
		String url = endpoint.trim();
		if (!url.startsWith("http://") && !url.startsWith("https://")) {
			url = "https://" + url;
		}
		String host;
		try {
			host = URI.create(url).getHost();
		} catch (RuntimeException e) {
			return null;
		}
		if (host == null) {
			return null;
		}
		String[] labels = host.toLowerCase(java.util.Locale.ROOT).split("\\.");
		if (OssConstants.CATEGORY_HUAWEI.equals(category)
			&& labels.length >= 4 && "obs".equals(labels[0]) && "myhuaweicloud".equals(labels[2])) {
			return labels[1];
		}
		if (OssConstants.CATEGORY_TENCENT.equals(category)
			&& labels.length >= 4 && "cos".equals(labels[0]) && "myqcloud".equals(labels[2])) {
			return labels[1];
		}
		// 七牛：s3.<region>.qiniucs.com。显式地域避免客户端默认 us-east-1 探测（核-1）
		if (OssConstants.CATEGORY_QINIU.equals(category)
			&& labels.length >= 3 && "s3".equals(labels[0]) && "qiniucs".equals(labels[2])) {
			return labels[1];
		}
		return null;
	}

	private FileStorage buildAliyun(SysOss oss) {
		require(oss.getEndpoint(), "阿里云请填写服务地址后再保存");
		require(oss.getBucketName(), "阿里云请填写桶名后再保存");
		require(oss.getAccessKey(), "阿里云请填写 AccessKey 后再保存");
		require(oss.getSecretKey(), "阿里云请填写 SecretKey 后再保存");
		FileStorageProperties.AliyunOssConfig config = new FileStorageProperties.AliyunOssConfig();
		config.setPlatform(oss.getOssCode());
		config.setEndPoint(oss.getEndpoint());
		config.setAccessKey(oss.getAccessKey());
		config.setSecretKey(oss.getSecretKey());
		config.setBucketName(oss.getBucketName());
		config.setBasePath("");
		// 同 MinIO：domain 空串兜底，防 url 拼接出现 "null" 前缀
		config.setDomain(oss.getDomain() == null ? "" : oss.getDomain());
		return new AliyunOssFileStorage(config, new AliyunOssFileStorageClientFactory(config));
	}

	private void require(String value, String message) {
		if (value == null || value.isBlank()) {
			throw new ServiceException(message);
		}
	}
}
