package com.mugsun.boot.system.service;

import com.alicp.jetcache.anno.CacheInvalidate;
import com.alicp.jetcache.anno.CacheType;
import com.alicp.jetcache.anno.Cached;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.mugsun.boot.system.entity.SysDict;
import com.mugsun.boot.system.mapper.SysDictMapper;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 字典服务：字典项查询走两级缓存（BOTH + syncLocal 广播多实例同步），写操作按编码失效。
 * <p>以 JSON 字符串缓存（参照 {@code HolidayYearCache}），避开 JetCache 分布式反序列化
 * {@code List<SysDict>} 泛型擦除导致 Redis 命中时抛出 {@code ClassCastException}。
 */
@Service
public class DictService implements com.mugsun.boot.system.spi.DictTranslatePort {

	private static final TypeReference<List<SysDict>> DICT_LIST_TYPE = new TypeReference<>() {
	};

	private final SysDictMapper dictMapper;
	private final ObjectProvider<DictService> self;
	private final ObjectMapper objectMapper;

	@Autowired
	public DictService(SysDictMapper dictMapper, ObjectProvider<DictService> self,
					   ObjectProvider<ObjectMapper> objectMapperProvider) {
		this.dictMapper = dictMapper;
		this.self = self;
		ObjectMapper provided = objectMapperProvider == null ? null : objectMapperProvider.getIfAvailable();
		this.objectMapper = provided != null ? provided : JsonMapper.builder().findAndAddModules().build();
	}

	public DictService(SysDictMapper dictMapper, ObjectProvider<DictService> self) {
		this(dictMapper, self, null);
	}

	/** 按编码查字典项（缓存，排除分类节点）。
	 *  字典为平台全局数据（sys_dict 无 tenant_id），缓存键必须租户无关——经 ignore 固定「-」前缀，
	 *  否则同一字典按请求方租户重复缓存、管理端 evict 只清自己上下文（跨租户最长 1h 不生效）。 */
	public List<SysDict> listItems(String code) {
		String raw = com.mugsun.boot.tenant.TenantContext.ignore(() -> self.getObject().cachedItemsJson(code));
		return decodeItems(raw);
	}

	/** 失效指定编码的字典项缓存（同 listItems 统一租户无关键） */
	public void evict(String code) {
		com.mugsun.boot.tenant.TenantContext.ignore(() -> {
			self.getObject().evictInternal(code);
			return null;
		});
	}

	/** 缓存前缀带 v2 版本号，避免从旧版 List&lt;SysDict&gt; 缓存滚动升级时读到旧 ArrayList 抛 ClassCastException */
	public static final String CACHE_NAME = "dict:item:v2:";

	@Cached(name = CACHE_NAME, key = "#code", cacheType = CacheType.BOTH, syncLocal = true)
	public String cachedItemsJson(String code) {
		List<SysDict> rows = dictMapper.selectListByQuery(QueryWrapper.create()
			.eq("code", code).ne("parent_id", 0L).orderBy("sort", true));
		return encodeItems(rows);
	}

	@CacheInvalidate(name = CACHE_NAME, key = "#code")
	public void evictInternal(String code) {
	}

	String encodeItems(List<SysDict> rows) {
		if (rows == null || rows.isEmpty()) {
			return "[]";
		}
		try {
			return objectMapper.writeValueAsString(rows);
		} catch (Exception e) {
			throw new IllegalStateException("字典缓存序列化失败: " + e.getMessage(), e);
		}
	}

	List<SysDict> decodeItems(String json) {
		if (json == null || json.isBlank() || "[]".equals(json)) {
			return List.of();
		}
		try {
			return objectMapper.readValue(json, DICT_LIST_TYPE);
		} catch (Exception e) {
			throw new IllegalStateException("字典缓存反序列化失败: " + e.getMessage(), e);
		}
	}

	/** 按编码+键翻译为字典标签（找不到原样返回值） */
	public String translate(String code, String value) {
		if (value == null) {
			return null;
		}
		for (SysDict item : listItems(code)) {
			if (value.equals(item.getDictKey())) {
				return item.getDictValue();
			}
		}
		return value;
	}
}
