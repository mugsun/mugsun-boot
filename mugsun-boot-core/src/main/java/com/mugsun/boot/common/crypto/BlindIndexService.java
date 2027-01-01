package com.mugsun.boot.common.crypto;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PostConstruct;
import org.bouncycastle.crypto.digests.SM3Digest;
import org.bouncycastle.crypto.generators.HKDFBytesGenerator;
import org.bouncycastle.crypto.macs.HMac;
import org.bouncycastle.crypto.params.HKDFParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * HMAC-SM3 盲索引服务：配合 SM4-GCM 实现加密字段的等值与模糊查询（不暴露明文、不使用 ECB）。
 * <p>密钥严格分离：优先使用独立环境变量 {@code MUGSUN_SM4_INDEX_KEY} 经 HKDF-SM3 派生 32 字节索引密钥，
 * 且强制校验 {@code MUGSUN_SM4_INDEX_KEY != MUGSUN_SM4_KEY}；未单独配置时在开发/兼容态基于主密钥通过
 * 独立域分隔盐与 info 做 HKDF-SM3 派生，确保索引密钥永不与字段加密密钥相同。
 */
@Service
@DependsOn("sm4CryptoConfig")
public class BlindIndexService {

	private static final Logger log = LoggerFactory.getLogger(BlindIndexService.class);

	private static final byte[] HKDF_SALT_EXPLICIT = "mugsun:blind-index:explicit:v1".getBytes(StandardCharsets.UTF_8);
	private static final byte[] HKDF_SALT_DERIVED = "mugsun:blind-index:derived:v1".getBytes(StandardCharsets.UTF_8);
	private static final byte[] HKDF_INFO_EXACT = "mugsun:blind-index:hmac-sm3:exact:v1".getBytes(StandardCharsets.UTF_8);
	private static final byte[] HKDF_INFO_NGRAM = "mugsun:blind-index:hmac-sm3:ngram:v1".getBytes(StandardCharsets.UTF_8);

	/** 单条模糊盲索引最多保留的 16-hex 令牌数（含空格分隔后 <= 477 字符，适配 VARCHAR(512)） */
	private static final int MAX_NGRAM_TOKENS = 28;
	/** 每个 n-gram 令牌截取 8 字节（16 hex chars = 64-bit 抗碰撞，兼顾索引体积） */
	private static final int NGRAM_TOKEN_HEX_LEN = 16;

	private static final Cache<Class<?>, List<FieldBinding>> FIELD_CACHE = Caffeine.newBuilder()
		.maximumSize(512).expireAfterWrite(1, TimeUnit.HOURS).build();

	@Value("${mugsun.crypto.sm4-index-key:}")
	private String configuredIndexKey;

	@Value("${mugsun.crypto.sm4-key:}")
	private String configuredMasterKey;

	@Value("${mugsun.crypto.strict-keys:false}")
	private boolean strictKeys;

	private volatile byte[] exactKey;
	private volatile byte[] ngramKey;

	public BlindIndexService() {
	}

	/** 测试与离线工具专用构造：直接按显式索引密钥材料（可选对照主密钥）初始化 */
	public BlindIndexService(byte[] indexKeyMaterial, byte[] masterKeyForSeparationCheck) {
		initKeys(indexKeyMaterial, masterKeyForSeparationCheck, true);
	}

	@PostConstruct
	public void init() {
		byte[] masterBytes = Sm4Util.currentRawKeyCopy();
		if (configuredIndexKey != null && !configuredIndexKey.isBlank()) {
			byte[] rawIndex = parseIndexKeyMaterial(configuredIndexKey.trim());
			byte[] masterRef = masterBytes;
			if (masterRef == null && configuredMasterKey != null && !configuredMasterKey.isBlank()) {
				masterRef = Sm4Util.parseKey(configuredMasterKey.trim());
			}
			initKeys(rawIndex, masterRef, true);
			return;
		}
		if (masterBytes == null) {
			throw new IllegalStateException("BlindIndexService 初始化失败：未找到 MUGSUN_SM4_INDEX_KEY 或已初始化的 SM4 主密钥");
		}
		if (strictKeys) {
			log.warn("生产环境建议显式配置独立密钥 MUGSUN_SM4_INDEX_KEY（当前已按域分隔 HKDF-SM3 从主密钥派生独立索引子密钥）");
		}
		initKeys(masterBytes, null, false);
	}

	private void initKeys(byte[] ikm, byte[] masterRef, boolean explicit) {
		if (ikm == null || ikm.length < 16) {
			throw new IllegalStateException("MUGSUN_SM4_INDEX_KEY 长度须至少 16 字节（推荐 32 位以上 hex）");
		}
		if (explicit && masterRef != null && Arrays.equals(ikm, masterRef)) {
			throw new IllegalStateException("MUGSUN_SM4_INDEX_KEY 不得与 MUGSUN_SM4_KEY 相同，请使用独立密钥");
		}
		byte[] salt = explicit ? HKDF_SALT_EXPLICIT : HKDF_SALT_DERIVED;
		this.exactKey = hkdfDeriveSm3(ikm, salt, HKDF_INFO_EXACT, 32);
		this.ngramKey = hkdfDeriveSm3(ikm, salt, HKDF_INFO_NGRAM, 32);
	}

	/** 解析独立索引密钥：支持偶数位 hex（>=32 字符）或 >=16 字节 UTF-8 原始材料 */
	static byte[] parseIndexKeyMaterial(String raw) {
		String k = raw.strip();
		if (k.length() >= 32 && k.length() % 2 == 0 && k.matches("[0-9a-fA-F]+")) {
			return HexFormat.of().parseHex(k);
		}
		byte[] bytes = k.getBytes(StandardCharsets.UTF_8);
		if (bytes.length < 16) {
			throw new IllegalStateException("MUGSUN_SM4_INDEX_KEY 长度须至少 16 字节（推荐 openssl rand -hex 32）");
		}
		return bytes;
	}

	/** 精确等值盲索引（64 位小写 hex HMAC-SM3） */
	public String exactHash(String plain) {
		String norm = normalize(plain);
		if (norm == null) {
			return null;
		}
		return HexFormat.of().formatHex(hmacSm3(requireExactKey(), norm.getBytes(StandardCharsets.UTF_8)));
	}

	/** 滑动 n-gram 模糊盲索引：返回首尾带空格的定界令牌串（如 {@code " a1b2c3d4e5f60718 ... "}），便于 SQL LIKE 精确命中整令牌 */
	public String ngramBlindIndex(String plain, int n) {
		String norm = normalize(plain);
		if (norm == null || n <= 0) {
			return null;
		}
		Set<String> tokens = extractNgramHashes(norm, n);
		if (tokens.isEmpty()) {
			return null;
		}
		StringBuilder sb = new StringBuilder(tokens.size() * (NGRAM_TOKEN_HEX_LEN + 1) + 2);
		sb.append(' ');
		int count = 0;
		for (String token : tokens) {
			if (count >= MAX_NGRAM_TOKENS) {
				break;
			}
			sb.append(token).append(' ');
			count++;
		}
		return sb.toString();
	}

	/** 生成模糊查询关键字对应的所有定界令牌（每个令牌用于 {@code col LIKE '% <token> %'}，全部命中即匹配） */
	public List<String> queryNgramTokens(String keyword, int n) {
		String norm = normalize(keyword);
		if (norm == null || n <= 0) {
			return List.of();
		}
		List<String> out = new ArrayList<>();
		for (String token : extractNgramHashes(norm, n)) {
			out.add(" " + token + " ");
			if (out.size() >= MAX_NGRAM_TOKENS) {
				break;
			}
		}
		return out;
	}

	/** 自动扫描实体上标注了 {@link SearchableField} 的字段，并填充对应的 {@code <field>Hash} 与 {@code <field>Bidx} 属性 */
	public void populateEntity(Object entity) {
		if (entity == null || exactKey == null) {
			return;
		}
		for (FieldBinding binding : bindingsOf(entity.getClass())) {
			try {
				Object raw = binding.sourceField.get(entity);
				if (!(raw instanceof String value) || value.isBlank()) {
					continue;
				}
				// 防误对脱敏值或密文算盲索引
				if (value.contains("*") || Sm4Util.looksLikeCipher(value)) {
					continue;
				}
				if (binding.exact && binding.hashField != null) {
					binding.hashField.set(entity, exactHash(value));
				}
				if (binding.ngram > 0 && binding.bidxField != null) {
					binding.bidxField.set(entity, ngramBlindIndex(value, binding.ngram));
				}
			} catch (IllegalAccessException ignored) {
				// 字段已在 bindingsOf 设为可访问
			}
		}
	}

	/** 返回导出用独立密钥指纹（仅测试断言密钥分离，绝不暴露原始密钥） */
	byte[] exactKeySnapshotForTest() {
		return requireExactKey().clone();
	}

	private Set<String> extractNgramHashes(String norm, int n) {
		Set<String> tokens = new LinkedHashSet<>();
		byte[] key = requireNgramKey();
		if (norm.length() <= n) {
			tokens.add(hashToken(key, norm));
			return tokens;
		}
		for (int i = 0; i <= norm.length() - n; i++) {
			tokens.add(hashToken(key, norm.substring(i, i + n)));
		}
		return tokens;
	}

	private static String hashToken(byte[] key, String gram) {
		String hex = HexFormat.of().formatHex(hmacSm3(key, gram.getBytes(StandardCharsets.UTF_8)));
		return hex.substring(0, NGRAM_TOKEN_HEX_LEN);
	}

	private static String normalize(String raw) {
		if (raw == null) {
			return null;
		}
		String trimmed = raw.trim().toLowerCase(Locale.ROOT);
		return trimmed.isEmpty() ? null : trimmed;
	}

	private byte[] requireExactKey() {
		byte[] k = exactKey;
		if (k == null) {
			throw new IllegalStateException("BlindIndexService 尚未初始化");
		}
		return k;
	}

	private byte[] requireNgramKey() {
		byte[] k = ngramKey;
		if (k == null) {
			throw new IllegalStateException("BlindIndexService 尚未初始化");
		}
		return k;
	}

	private static byte[] hmacSm3(byte[] key, byte[] data) {
		HMac hmac = new HMac(new SM3Digest());
		hmac.init(new KeyParameter(key));
		hmac.update(data, 0, data.length);
		byte[] out = new byte[hmac.getMacSize()];
		hmac.doFinal(out, 0);
		return out;
	}

	private static byte[] hkdfDeriveSm3(byte[] ikm, byte[] salt, byte[] info, int length) {
		HKDFBytesGenerator hkdf = new HKDFBytesGenerator(new SM3Digest());
		hkdf.init(new HKDFParameters(ikm, salt, info));
		byte[] out = new byte[length];
		hkdf.generateBytes(out, 0, length);
		return out;
	}

	private static List<FieldBinding> bindingsOf(Class<?> clazz) {
		return FIELD_CACHE.get(clazz, c -> {
			List<FieldBinding> list = new ArrayList<>();
			for (Class<?> cur = c; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
				for (Field f : cur.getDeclaredFields()) {
					SearchableField ann = f.getAnnotation(SearchableField.class);
					if (ann == null) {
						continue;
					}
					f.setAccessible(true);
					Field hashField = findField(c, f.getName() + "Hash");
					Field bidxField = findField(c, f.getName() + "Bidx");
					list.add(new FieldBinding(f, hashField, bidxField, ann.exact(), ann.ngram()));
				}
			}
			return List.copyOf(list);
		});
	}

	private static Field findField(Class<?> clazz, String name) {
		for (Class<?> cur = clazz; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
			try {
				Field f = cur.getDeclaredField(name);
				f.setAccessible(true);
				return f;
			} catch (NoSuchFieldException ignored) {
				// 继续向父类查找
			}
		}
		return null;
	}

	private record FieldBinding(Field sourceField, Field hashField, Field bidxField, boolean exact, int ngram) {
	}
}
