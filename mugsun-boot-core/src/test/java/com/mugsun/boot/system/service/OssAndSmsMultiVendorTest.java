package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.OssConstants;
import com.mugsun.boot.system.entity.SysOss;
import com.mugsun.boot.system.entity.SysSms;
import com.mugsun.boot.system.mapper.SysOssMapper;
import com.mugsun.boot.system.mapper.SysSmsCodeMapper;
import com.mugsun.boot.system.mapper.SysSmsMapper;
import com.mugsun.core.tool.exception.ServiceException;
import org.dromara.sms4j.aliyun.config.AlibabaConfig;
import org.dromara.sms4j.core.datainterface.SmsReadConfig;
import org.dromara.sms4j.ctyun.config.CtyunConfig;
import org.dromara.sms4j.huawei.config.HuaweiConfig;
import org.dromara.sms4j.qiniu.config.QiNiuConfig;
import org.dromara.sms4j.tencent.config.TencentConfig;
import org.dromara.sms4j.yunpian.config.YunpianConfig;
import org.dromara.x.file.storage.core.FileStorageService;
import org.dromara.x.file.storage.core.platform.AliyunOssFileStorage;
import org.dromara.x.file.storage.core.platform.FileStorage;
import org.dromara.x.file.storage.core.platform.LocalPlusFileStorage;
import org.dromara.x.file.storage.core.platform.MinioFileStorage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class OssAndSmsMultiVendorTest {

	@Test
	@DisplayName("OSS 7 种存储类型均能构建对应平台实例，非法类别被拒绝")
	void ossBuildsAllSevenCategories() {
		OssService ossService = new OssService(mock(FileStorageService.class), mock(SysOssMapper.class));

		SysOss local = new SysOss();
		local.setOssCode("local-1");
		local.setCategory(OssConstants.CATEGORY_LOCAL);
		local.setStoragePath("/tmp/mugsun-test/");
		FileStorage localStorage = ossService.buildStorage(local);
		assertThat(localStorage).isInstanceOf(LocalPlusFileStorage.class);
		localStorage.close();

		SysOss aliyun = cloudOss("ali-1", OssConstants.CATEGORY_ALIYUN, "https://oss-cn-hangzhou.aliyuncs.com");
		FileStorage aliStorage = ossService.buildStorage(aliyun);
		assertThat(aliStorage).isInstanceOf(AliyunOssFileStorage.class);
		aliStorage.close();

		for (String category : new String[]{
			OssConstants.CATEGORY_MINIO,
			OssConstants.CATEGORY_TENCENT,
			OssConstants.CATEGORY_HUAWEI,
			OssConstants.CATEGORY_QINIU,
			OssConstants.CATEGORY_S3
		}) {
			SysOss cfg = cloudOss("s3-" + category, category, "https://s3.example.com");
			FileStorage storage = ossService.buildStorage(cfg);
			assertThat(storage).as("category=" + category).isInstanceOf(MinioFileStorage.class);
			storage.close();
		}

		SysOss bad = cloudOss("bad-1", "unknown-vendor", "https://s3.example.com");
		assertThatThrownBy(() -> ossService.buildStorage(bad))
			.isInstanceOf(ServiceException.class);
	}

	@Test
	@DisplayName("SMS 6 种短信厂商均能构建对应 SMS4J 配置类，非法通道被拒绝")
	void smsBuildsAllSixVendors() {
		SmsService smsService = new SmsService(
			mock(SysSmsCodeMapper.class), mock(SysSmsMapper.class), mock(StringRedisTemplate.class));

		Map<String, Class<?>> expected = Map.of(
			"alibaba", AlibabaConfig.class,
			"tencent", TencentConfig.class,
			"huawei", HuaweiConfig.class,
			"qiniu", QiNiuConfig.class,
			"yunpian", YunpianConfig.class,
			"ctyun", CtyunConfig.class
		);
		expected.forEach((category, configClass) -> {
			SysSms sms = new SysSms();
			sms.setSmsCode("sms-" + category);
			sms.setCategory(category);
			sms.setAccessKey("ak-demo");
			sms.setSecretKey("sk-demo");
			sms.setSignature("Mugsun");
			sms.setTemplateId("TPL_001");
			SmsReadConfig readConfig = smsService.readConfigOf(sms);
			assertThat(readConfig.getSupplierConfig("sms-" + category))
				.as("category=" + category)
				.isInstanceOf(configClass);
		});

		SysSms bad = new SysSms();
		bad.setSmsCode("sms-bad");
		bad.setCategory("invalid_vendor");
		assertThatThrownBy(() -> smsService.readConfigOf(bad))
			.isInstanceOf(ServiceException.class);
	}

	private static SysOss cloudOss(String code, String category, String endpoint) {
		SysOss oss = new SysOss();
		oss.setOssCode(code);
		oss.setCategory(category);
		oss.setEndpoint(endpoint);
		oss.setBucketName("demo-bucket");
		oss.setAccessKey("ak-demo");
		oss.setSecretKey("sk-demo");
		return oss;
	}
}
