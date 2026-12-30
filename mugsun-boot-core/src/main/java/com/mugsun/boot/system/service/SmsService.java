package com.mugsun.boot.system.service;

import com.mugsun.boot.common.resilience.ExternalCallResilience;
import com.mugsun.boot.common.sms.SmsGateway;
import com.mugsun.boot.system.entity.SysSms;
import com.mugsun.boot.system.entity.SysSmsCode;
import com.mugsun.boot.system.mapper.SysSmsCodeMapper;
import com.mugsun.boot.system.mapper.SysSmsMapper;
import com.mybatisflex.core.query.QueryWrapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import org.dromara.sms4j.aliyun.config.AlibabaConfig;
import org.dromara.sms4j.api.entity.SmsResponse;
import org.dromara.sms4j.comm.constant.SupplierConstant;
import org.dromara.sms4j.core.datainterface.SmsReadConfig;
import org.dromara.sms4j.core.factory.SmsFactory;
import org.dromara.sms4j.ctyun.config.CtyunConfig;
import org.dromara.sms4j.huawei.config.HuaweiConfig;
import org.dromara.sms4j.provider.config.BaseConfig;
import org.dromara.sms4j.qiniu.config.QiNiuConfig;
import org.dromara.sms4j.tencent.config.TencentConfig;
import org.dromara.sms4j.yunpian.config.YunpianConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;

/**
 * 短信服务：验证码发送与校验。发送通道由 sys_sms 启用配置驱动（SMS4J SmsReadConfig），
 * 无启用配置/凭证占位/通道异常即抛错（显式降级，不再假成功），支持前端切换渠道运行时生效。
 */
@Service
public class SmsService implements SmsGateway {

	private static final org.slf4j.Logger DEMO_LOG = org.slf4j.LoggerFactory.getLogger(SmsService.class);

	@org.springframework.beans.factory.annotation.Value("${mugsun.demo.enabled:false}")
	private boolean demoMode;

	private static final Logger log = LoggerFactory.getLogger(SmsService.class);

	/** 发送节流锁键前缀（同号 60s 一码） */
	private static final String THROTTLE_KEY = "mugsun:sms:throttle:";
	/** 注销验证码独立节流锁键前缀（同号 60s 一码，与登录隔离） */
	private static final String CANCEL_THROTTLE_KEY = "mugsun:sms:throttle:cancel:";
	/** 注销验证码独立存储键前缀（5 分钟有效，与登录验证码物理隔离） */
	private static final String CANCEL_CODE_KEY = "mugsun:sms:code:cancel:";

	private final SysSmsCodeMapper smsCodeMapper;
	private final SysSmsMapper smsMapper;
	private final org.springframework.data.redis.core.StringRedisTemplate redis;
	private final ExternalCallResilience resilience;
	private final SecureRandom random = new SecureRandom();

	/** 开发环境回显验证码（生产须 false） */
	@Value("${mugsun.sms.show-code:false}")
	private boolean showCode;

	public SmsService(SysSmsCodeMapper smsCodeMapper, SysSmsMapper smsMapper,
					  org.springframework.data.redis.core.StringRedisTemplate redis) {
		this(smsCodeMapper, smsMapper, redis, (ExternalCallResilience) null);
	}

	@org.springframework.beans.factory.annotation.Autowired
	public SmsService(SysSmsCodeMapper smsCodeMapper, SysSmsMapper smsMapper,
					  org.springframework.data.redis.core.StringRedisTemplate redis,
					  org.springframework.beans.factory.ObjectProvider<ExternalCallResilience> resilienceProvider) {
		this(smsCodeMapper, smsMapper, redis, resilienceProvider == null ? null : resilienceProvider.getIfAvailable());
	}

	SmsService(SysSmsCodeMapper smsCodeMapper, SysSmsMapper smsMapper,
			   org.springframework.data.redis.core.StringRedisTemplate redis,
			   ExternalCallResilience resilience) {
		this.smsCodeMapper = smsCodeMapper;
		this.smsMapper = smsMapper;
		this.redis = redis;
		this.resilience = resilience;
	}

	private SmsResponse dispatchSms(SysSms sms, String phone, String message) {
		java.util.function.Supplier<SmsResponse> call = () -> {
			SmsFactory.createSmsBlend(readConfigOf(sms));
			SmsResponse resp = SmsFactory.getSmsBlend(sms.getSmsCode()).sendMessage(phone, message);
			if (resp == null || !resp.isSuccess()) {
				throw new ServiceException("短信没有发出去。请核对签名、模板和密钥，确认账号可用后再试");
			}
			return resp;
		};
		return resilience == null ? call.get() : resilience.execute(ExternalCallResilience.SMS, call);
	}

	/** 是否回显验证码（开发便于联调，生产关闭） */
	@Override
	public boolean isShowCode() {
		return showCode;
	}

	/** 取该手机号最近一条未过期验证码（仅供开发回显，勿用于生产鉴权） */
	@Override
	public String peekCode(String phone) {
		SysSmsCode rec = smsCodeMapper.selectOneByQuery(QueryWrapper.create()
			.eq("phone", phone).ge("expire_time", LocalDateTime.now()).orderBy("id", false));
		return rec == null ? null : rec.getCode();
	}

	@Override
	public String peekCode(String phone, String purpose) {
		String normalized = normalizePurpose(purpose);
		if (PURPOSE_CANCEL.equals(normalized)) {
			if (phone == null || phone.isBlank()) {
				return null;
			}
			return redis.opsForValue().get(CANCEL_CODE_KEY + phone);
		}
		return peekCode(phone);
	}

	/** 按用途发送验证码：login 沿用登录表，cancel 落独立 Redis 键与节流锁，严禁跨场景复用 */
	@Override
	public void sendCode(String phone, String purpose) {
		String normalized = normalizePurpose(purpose);
		if (PURPOSE_LOGIN.equals(normalized)) {
			sendCode(phone);
			return;
		}
		if (demoMode) {
			DEMO_LOG.info("[demo] 跳过对外发送：SmsService(cancel)");
			return;
		}
		String throttleKey = CANCEL_THROTTLE_KEY + phone;
		Boolean first = redis.opsForValue().setIfAbsent(throttleKey, "1", Duration.ofSeconds(60));
		if (!Boolean.TRUE.equals(first)) {
			throw new ServiceException("发送过于频繁，请 60 秒后再试");
		}
		SysSms sms = TenantContext.ignore(() ->
			smsMapper.selectOneByQuery(QueryWrapper.create().eq("status", 1).orderBy("id", false)));
		if (sms == null) {
			redis.delete(throttleKey);
			throw new ServiceException("短信通道未配置");
		}
		String codeKey = CANCEL_CODE_KEY + phone;
		String code = String.valueOf(100000 + random.nextInt(900000));
		redis.opsForValue().set(codeKey, code, Duration.ofMinutes(5));
		try {
			dispatchSms(sms, phone, code);
			log.info("注销短信配置[{}/{}]下发成功", sms.getSmsCode(), sms.getCategory());
		} catch (ServiceException e) {
			redis.delete(codeKey);
			throw e;
		} catch (Exception e) {
			redis.delete(codeKey);
			log.warn("注销短信下发失败 code={}", sms.getSmsCode());
			throw new ServiceException("短信没有发出去。请核对签名、模板和密钥，确认账号可用后再试");
		}
	}

	private static String normalizePurpose(String purpose) {
		if (purpose == null || purpose.isBlank()) {
			return PURPOSE_LOGIN;
		}
		String normalized = purpose.trim().toLowerCase(Locale.ROOT);
		if (PURPOSE_LOGIN.equals(normalized) || PURPOSE_CANCEL.equals(normalized)) {
			return normalized;
		}
		throw new ServiceException("不支持的短信验证码用途");
	}

	/** 发送验证码：同号 60s 节流（防短信轰炸），发新作废旧码（任意时刻仅一码有效）。
	 *  通道显式降级：无启用配置/下发失败即抛错并作废刚写入的验证码，不再静默降级假成功 */
	@Override
	public void sendCode(String phone) {
		if (demoMode) {
			// 只读演示模式：不发任何短信/邮件/通知
			DEMO_LOG.info("[demo] 跳过对外发送：SmsService");
			return;
		}
		Boolean first = redis.opsForValue().setIfAbsent(THROTTLE_KEY + phone, "1", Duration.ofSeconds(60));
		if (!Boolean.TRUE.equals(first)) {
			throw new ServiceException("发送过于频繁，请 60 秒后再试");
		}
		// 验证码通道属平台级，登录前无租户上下文，故不加租户条件取启用配置
		SysSms sms = TenantContext.ignore(() ->
			smsMapper.selectOneByQuery(QueryWrapper.create().eq("status", 1).orderBy("id", false)));
		if (sms == null) {
			// 通道未配置是稳定服务端状态，释放节流锁让显式错误每次可见
			redis.delete(THROTTLE_KEY + phone);
			throw new ServiceException("短信通道未配置");
		}
		smsCodeMapper.deleteByQuery(QueryWrapper.create().eq("phone", phone));
		String code = String.valueOf(100000 + random.nextInt(900000));
		SysSmsCode entity = new SysSmsCode();
		entity.setPhone(phone);
		entity.setCode(code);
		entity.setExpireTime(LocalDateTime.now().plusMinutes(5));
		smsCodeMapper.insertSelective(entity);

		try {
			dispatchSms(sms, phone, code);
			log.info("短信配置[{}/{}]下发成功", sms.getSmsCode(), sms.getCategory());
		} catch (ServiceException e) {
			smsCodeMapper.deleteByQuery(QueryWrapper.create().eq("phone", phone));
			throw e;
		} catch (Exception e) {
			smsCodeMapper.deleteByQuery(QueryWrapper.create().eq("phone", phone));
			log.warn("短信下发失败 code={}", sms.getSmsCode());
			throw new ServiceException("短信没有发出去。请核对签名、模板和密钥，确认账号可用后再试");
		}
	}

	/**
	 * 以启用的 sys_sms 行构建 SMS4J 配置源（支持 alibaba / tencent / huawei / qiniu / yunpian / ctyun）。
	 */
	SmsReadConfig readConfigOf(SysSms sms) {
		String category = sms.getCategory() == null ? SupplierConstant.ALIBABA : sms.getCategory().trim().toLowerCase(java.util.Locale.ROOT);
		BaseConfig config = switch (category) {
			case SupplierConstant.ALIBABA -> new AlibabaConfig();
			case SupplierConstant.TENCENT -> new TencentConfig();
			case SupplierConstant.HUAWEI -> new HuaweiConfig();
			case SupplierConstant.QINIU -> new QiNiuConfig();
			case SupplierConstant.YUNPIAN -> new YunpianConfig();
			case SupplierConstant.CTYUN -> new CtyunConfig();
			default -> throw new ServiceException("不支持的短信通道。请选择阿里云、腾讯云、华为云、七牛云、云片或天翼云");
		};
		config.setConfigId(sms.getSmsCode());
		config.setFactory(category);
		config.setAccessKeyId(sms.getAccessKey());
		config.setAccessKeySecret(sms.getSecretKey());
		config.setSignature(sms.getSignature());
		config.setTemplateId(sms.getTemplateId());
		// 厂商特有必填项：华为云需通道地址与发送方号码，七牛/云片/天翼需模板变量名（sms4j templateName）
		switch (config) {
			case HuaweiConfig huawei -> {
				huawei.setUrl(sms.getEndpoint());
				huawei.setSender(sms.getSender());
			}
			case QiNiuConfig qiniu -> qiniu.setTemplateName(sms.getTemplateVar());
			case YunpianConfig yunpian -> yunpian.setTemplateName(sms.getTemplateVar());
			case CtyunConfig ctyun -> ctyun.setTemplateName(sms.getTemplateVar());
			default -> {
			}
		}
		List<BaseConfig> list = List.of(config);
		return new SmsReadConfig() {
			@Override
			public BaseConfig getSupplierConfig(String configId) {
				return sms.getSmsCode().equals(configId) ? config : null;
			}

			@Override
			public List<BaseConfig> getSupplierConfigList() {
				return list;
			}
		};
	}

	/**
	 * 通道必填项校验（保存与启用共用）：华为云缺通道地址或发送方、七牛/云片/天翼缺模板变量名时拒绝。
	 * 阿里云、腾讯云没有额外必填项。校验在保存入口做，发送时配置行里必然齐全，不靠发送失败回显。
	 */
	public static void validateChannelRequired(SysSms sms) {
		String category = sms.getCategory() == null ? "" : sms.getCategory().trim().toLowerCase(java.util.Locale.ROOT);
		switch (category) {
			case SupplierConstant.HUAWEI -> {
				if (isBlank(sms.getEndpoint()) || isBlank(sms.getSender())) {
					throw new ServiceException("华为云短信还要填通道地址和发送方号码。请补上后再保存或启用");
				}
			}
			case SupplierConstant.QINIU, SupplierConstant.YUNPIAN, SupplierConstant.CTYUN -> {
				if (isBlank(sms.getTemplateVar())) {
					throw new ServiceException("这个通道还要填模板变量名（验证码在模板里对应的参数名）。请补上后再保存或启用");
				}
			}
			default -> {
			}
		}
	}

	private static boolean isBlank(String v) {
		return v == null || v.isBlank();
	}

	/**
	 * 通用文本短信发送（统一通知调度用）：无启用配置或下发未成功即抛异常——
	 * 与验证码的降级日志语义相反，调度侧须拿到真实回执（FAILURE 留痕 + 重试）。
	 */
	@Override
	public void sendText(String phone, String text) {
		if (demoMode) {
			// 只读演示模式：不发任何短信/邮件/通知
			DEMO_LOG.info("[demo] 跳过对外发送：SmsService");
			return;
		}
		SysSms sms = TenantContext.ignore(() ->
			smsMapper.selectOneByQuery(QueryWrapper.create().eq("status", 1).orderBy("id", false)));
		if (sms == null) {
			throw new ServiceException("无启用短信配置");
		}
		try {
			dispatchSms(sms, phone, text);
		} catch (ServiceException e) {
			throw e;
		} catch (Exception e) {
			log.warn("短信下发失败 code={}", sms.getSmsCode());
			throw new ServiceException("短信没有发出去。请核对签名、模板和密钥，确认账号可用后再试");
		}
	}

	/** 按指定配置试发一条，不走登录验证码，失败时不返回网关原文。 */
	public String debugSend(SysSms sms, String phone) {
		if (demoMode) {
			// 只读演示模式：不发任何短信/邮件/通知
			DEMO_LOG.info("[demo] 跳过对外发送：SmsService");
			return "演示环境不发送短信";
		}
		if (sms == null) {
			throw new ServiceException("请从列表里选择一套短信配置后再试发");
		}
		if (phone == null || !phone.trim().matches("^1\\d{10}$")) {
			throw new ServiceException("请填写 11 位手机号，再发送这条试发短信");
		}
		if (sms.getAccessKey() == null || sms.getAccessKey().isBlank()
			|| sms.getSecretKey() == null || sms.getSecretKey().isBlank()) {
			throw new ServiceException("该配置还没有密钥。请先填好 AccessKey 和 SecretKey 再试发");
		}
		if (sms.getSignature() == null || sms.getSignature().isBlank()
			|| sms.getTemplateId() == null || sms.getTemplateId().isBlank()) {
			throw new ServiceException("请先填好短信签名和模板编号，再试发");
		}
		validateChannelRequired(sms);
		try {
			SmsFactory.createSmsBlend(readConfigOf(sms));
			SmsResponse resp = SmsFactory.getSmsBlend(sms.getSmsCode()).sendMessage(phone.trim(), "000000");
			if (resp == null || !resp.isSuccess()) {
				throw new ServiceException("试发没有成功。请核对签名、模板编号和密钥，确认账号可用后再试");
			}
		} catch (ServiceException ex) {
			throw ex;
		} catch (Exception ex) {
			log.warn("短信试发失败 code={}", sms.getSmsCode());
			throw new ServiceException("试发没有成功。请核对签名、模板编号和密钥，确认账号可用后再试");
		}
		return "试发已提交。请看手机是否收到；没收到就核对模板是不是只需要一个验证码变量";
	}

	/** 校验验证码：命中未过期记录则通过并作废 */
	@Override
	public boolean verifyCode(String phone, String code) {
		// 手机号或验证码为空直接不通过：值为 null 的查询条件会被 MyBatis-Flex 丢掉，不先挡住，下面的查询就少了这个条件
		if (phone == null || phone.isBlank() || code == null || code.isBlank()) {
			return false;
		}
		SysSmsCode rec = smsCodeMapper.selectOneByQuery(QueryWrapper.create()
			.eq("phone", phone).eq("code", code)
			.ge("expire_time", LocalDateTime.now())
			.orderBy("id", false));
		if (rec == null) {
			return false;
		}
		smsCodeMapper.deleteById(rec.getId());
		return true;
	}

	/** 按用途校验验证码：cancel 仅认独立 Redis 键，常时比对并通过原子 DEL 一次性核销 */
	@Override
	public boolean verifyCode(String phone, String code, String purpose) {
		if (phone == null || phone.isBlank() || code == null || code.isBlank()) {
			return false;
		}
		if (purpose == null || purpose.isBlank() || PURPOSE_LOGIN.equals(purpose.trim().toLowerCase(Locale.ROOT))) {
			return verifyCode(phone, code);
		}
		if (!PURPOSE_CANCEL.equals(purpose.trim().toLowerCase(Locale.ROOT))) {
			return false;
		}
		String key = CANCEL_CODE_KEY + phone;
		String stored = redis.opsForValue().get(key);
		if (stored == null || !MessageDigest.isEqual(
			stored.getBytes(StandardCharsets.UTF_8), code.getBytes(StandardCharsets.UTF_8))) {
			return false;
		}
		return Boolean.TRUE.equals(redis.delete(key));
	}
}
