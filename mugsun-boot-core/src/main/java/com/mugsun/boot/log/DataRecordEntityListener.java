package com.mugsun.boot.log;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.mask.FieldMaskConfig;
import com.mugsun.boot.common.mask.FieldMaskContext;
import com.mugsun.boot.common.mask.MaskField;
import com.mugsun.core.mybatis.base.BaseEntity;
import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.InsertListener;
import com.mybatisflex.annotation.Table;
import com.mybatisflex.annotation.UpdateListener;
import com.mybatisflex.core.FlexGlobalConfig;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 声明式 {@link DataRecord} MyBatis-Flex 实体变更监听器：
 * <ul>
 *   <li>拦截标注 {@link DataRecord} 的核心实体（用户/角色/部门/租户/参数/对象存储/API 密钥）的新增与更新；</li>
 *   <li>在 {@link FieldMaskContext#maskedRead(Supplier)} 作用域内构造脱敏副本，确保差异和快照均不含明文；</li>
 *   <li>强制剥离口令、密钥、盲索引列以及敏感系统参数值，再交由 {@link AuditService} 与 {@link AuditDiffService} 落库；</li>
 *   <li>内置重入保护（防递归）与 {@link #runSuppressed(Runnable)}（兼容已有显式手工审计的写路径，避免重复记账）。</li>
 * </ul>
 */
@Component
public class DataRecordEntityListener implements InsertListener, UpdateListener, SmartInitializingSingleton {

	private static final Logger log = LoggerFactory.getLogger(DataRecordEntityListener.class);

	private static final Pattern SENSITIVE_KEY_NAME = Pattern.compile(
		"(?i)(password|passwd|pwd|secret|token|apikey|api_key|private|accesskey|access_key)");

	/** 默认注册的核心业务实体类名（按 classpath 动态解析，微服务拆分各服务按各自可见实体注册，避免跨模块硬耦合） */
	private static final List<String> MANAGED_ENTITY_NAMES = List.of(
		"com.mugsun.boot.system.entity.SysUser",
		"com.mugsun.boot.system.entity.SysRole",
		"com.mugsun.boot.system.entity.SysDept",
		"com.mugsun.boot.system.entity.SysTenant",
		"com.mugsun.boot.system.entity.SysParam",
		"com.mugsun.boot.system.entity.SysOss",
		"com.mugsun.boot.system.entity.SysApiKey"
	);

	static final Class<?>[] MANAGED_ENTITIES = resolveManagedEntities();

	private static Class<?>[] resolveManagedEntities() {
		List<Class<?>> resolved = new java.util.ArrayList<>(MANAGED_ENTITY_NAMES.size());
		for (String fqcn : MANAGED_ENTITY_NAMES) {
			try {
				resolved.add(Class.forName(fqcn));
			} catch (ClassNotFoundException ignored) {
				// 微服务拆分后仅注册当前服务 classpath 内存在的实体
			}
		}
		return resolved.toArray(Class<?>[]::new);
	}

	private static final ThreadLocal<Boolean> IN_AUDIT = new ThreadLocal<>();
	private static final ThreadLocal<Integer> SUPPRESS_DEPTH = new ThreadLocal<>();

	/** 由业务模块为含类型处理器的实体提供映射后的前镜像。 */
	public interface TypedBeforeSnapshotLoader<T> {
		Class<T> entityType();
		T load(Long id);
	}

	/** 变更前快照加载器，单测可注入内存桩。 */
	@FunctionalInterface
	public interface BeforeSnapshotLoader {
		Object load(String tableName, Class<?> entityClass, Long id);
	}

	private final AuditService auditService;
	private final AuditDiffService auditDiffService;
	private final BeforeSnapshotLoader beforeLoader;
	private final Supplier<String> operatorSupplier;

	@Autowired
	public DataRecordEntityListener(AuditService auditService, AuditDiffService auditDiffService,
									List<TypedBeforeSnapshotLoader<?>> loaders) {
		this(auditService, auditDiffService, beforeLoader(loaders), DataRecordEntityListener::defaultOperator);
	}

	private static BeforeSnapshotLoader beforeLoader(List<TypedBeforeSnapshotLoader<?>> loaders) {
		var byType = loaders.stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
			loader -> loader.entityType(), loader -> loader));
		return (table, type, id) -> {
			var loader = byType.get(type);
			// 类型化查询返回 null 表示行不存在，禁止回退到未解密的原始行。
			return loader == null ? loadFromDb(table, type, id) : loader.load(id);
		};
	}

	DataRecordEntityListener(AuditService auditService, AuditDiffService auditDiffService,
							 BeforeSnapshotLoader beforeLoader, Supplier<String> operatorSupplier) {
		this.auditService = auditService;
		this.auditDiffService = auditDiffService;
		this.beforeLoader = beforeLoader == null ? DataRecordEntityListener::loadFromDb : beforeLoader;
		this.operatorSupplier = operatorSupplier == null ? DataRecordEntityListener::defaultOperator : operatorSupplier;
	}

	@Override
	public void afterSingletonsInstantiated() {
		if (MANAGED_ENTITIES.length == 0) {
			return;
		}
		FlexGlobalConfig config = FlexGlobalConfig.getDefaultConfig();
		config.registerInsertListener(this, MANAGED_ENTITIES);
		config.registerUpdateListener(this, MANAGED_ENTITIES);
	}

	/** 在指定代码块内暂缓声明式监听（用于已有手工精确前后镜像审计的路径，防止重复写入两条审计记录） */
	public static void runSuppressed(Runnable action) {
		Integer depth = SUPPRESS_DEPTH.get();
		int next = depth == null ? 1 : depth + 1;
		SUPPRESS_DEPTH.set(next);
		try {
			action.run();
		} finally {
			if (next <= 1) {
				SUPPRESS_DEPTH.remove();
			} else {
				SUPPRESS_DEPTH.set(next - 1);
			}
		}
	}

	@Override
	public void onInsert(Object entity) {
		if (!shouldAudit(entity)) {
			return;
		}
		DataRecord meta = entity.getClass().getAnnotation(DataRecord.class);
		String table = resolveTable(entity.getClass(), meta);
		if (table == null) {
			return;
		}
		IN_AUDIT.set(Boolean.TRUE);
		try {
			Object after = maskedCopy(entity, meta);
			List<Map<String, String>> diff = auditDiffService.diff(null, after);
			if (diff.isEmpty()) {
				return;
			}
			String bizId = idOf(entity);
			auditService.record(table, bizId == null ? "new" : bizId, null, after, operatorSupplier.get());
		} catch (Exception e) {
			log.warn("声明式新增数据审计失败 table={}", table, e);
		} finally {
			IN_AUDIT.remove();
		}
	}

	@Override
	public void onUpdate(Object entity) {
		if (!shouldAudit(entity)) {
			return;
		}
		DataRecord meta = entity.getClass().getAnnotation(DataRecord.class);
		String table = resolveTable(entity.getClass(), meta);
		Long id = entity instanceof BaseEntity be ? be.getId() : null;
		if (table == null || id == null) {
			return;
		}
		IN_AUDIT.set(Boolean.TRUE);
		try {
			Object rawBefore = beforeLoader.load(table, entity.getClass(), id);
			Object before = rawBefore == null ? null : maskedCopy(rawBefore, meta);
			Object after = mergeAndMaskAfter(before, entity, meta);
			List<Map<String, String>> diff = auditDiffService.diff(before, after);
			if (diff.isEmpty()) {
				return;
			}
			auditService.record(table, String.valueOf(id), before, after, operatorSupplier.get());
		} catch (Exception e) {
			log.warn("声明式更新数据审计失败 table={} id={}", table, id, e);
		} finally {
			IN_AUDIT.remove();
		}
	}

	private static boolean shouldAudit(Object entity) {
		if (entity == null) {
			return false;
		}
		if (Boolean.TRUE.equals(IN_AUDIT.get())) {
			return false;
		}
		Integer depth = SUPPRESS_DEPTH.get();
		if (depth != null && depth > 0) {
			return false;
		}
		return entity.getClass().isAnnotationPresent(DataRecord.class);
	}

	private static String resolveTable(Class<?> clazz, DataRecord meta) {
		if (meta != null && !meta.table().isBlank()) {
			return meta.table().trim();
		}
		Table tbl = clazz.getAnnotation(Table.class);
		return tbl == null || tbl.value().isBlank() ? null : tbl.value().trim();
	}

	private static String idOf(Object entity) {
		if (entity instanceof BaseEntity be && be.getId() != null) {
			return String.valueOf(be.getId());
		}
		return null;
	}

	/** 显式审计与实体监听共用，先脱敏再计算差异，保留原始实体供业务继续使用。 */
	public static Object auditSnapshot(Object source) {
		return source == null ? null : maskedCopy(source, source.getClass().getAnnotation(DataRecord.class));
	}

	/** 构造快照时应用 @MaskField，并剥离忽略字段。 */
	static Object maskedCopy(Object source, DataRecord meta) {
		if (source == null) {
			return null;
		}
		Set<String> ignored = ignoredFieldSet(meta);
		return FieldMaskContext.maskedRead(() -> {
			Object copy = instantiate(source.getClass());
			boolean sensitiveParam = isSensitiveParam(source);
			for (Class<?> c = source.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
				for (Field f : c.getDeclaredFields()) {
					if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
						continue;
					}
					if (ignored.contains(f.getName())) {
						continue;
					}
					f.setAccessible(true);
					try {
						Object val = f.get(source);
						if (sensitiveParam && "paramValue".equals(f.getName()) && val != null) {
							val = "***";
						} else if (val != null) {
							val = applyMask(f, val);
						}
						f.set(copy, val);
					} catch (IllegalAccessException ignoredEx) {
						// ignore
					}
				}
			}
			return copy;
		});
	}

	/** 合并 before 与非空更新字段（对齐 MyBatis-Flex ignoreNulls=true 语义）并脱敏 */
	private static Object mergeAndMaskAfter(Object maskedBefore, Object updatePatch, DataRecord meta) {
		Object maskedPatch = maskedCopy(updatePatch, meta);
		if (maskedBefore == null) {
			return maskedPatch;
		}
		Object merged = instantiate(updatePatch.getClass());
		Set<String> ignored = ignoredFieldSet(meta);
		boolean sensitiveParam = isSensitiveParam(updatePatch) || isSensitiveParam(maskedBefore);
		for (Class<?> c = updatePatch.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
			for (Field f : c.getDeclaredFields()) {
				if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || ignored.contains(f.getName())) {
					continue;
				}
				f.setAccessible(true);
				try {
					Object patchVal = f.get(maskedPatch);
					Object val = patchVal != null ? patchVal : f.get(maskedBefore);
					if (sensitiveParam && "paramValue".equals(f.getName()) && val != null) {
						val = "***";
					}
					f.set(merged, val);
				} catch (IllegalAccessException ignoredEx) {
					// ignore
				}
			}
		}
		return merged;
	}

	private static boolean isSensitiveParam(Object entity) {
		if (entity == null || !"SysParam".equals(entity.getClass().getSimpleName())) {
			return false;
		}
		try {
			Object key = entity.getClass().getMethod("getParamKey").invoke(entity);
			return key instanceof String s && SENSITIVE_KEY_NAME.matcher(s).find();
		} catch (Exception ignored) {
			return false;
		}
	}

	private static Object applyMask(Field field, Object value) {
		MaskField mask = field.getAnnotation(MaskField.class);
		return mask == null ? value : FieldMaskConfig.processor(mask.type()).mask((String) value);
	}

	private static Set<String> ignoredFieldSet(DataRecord meta) {
		Set<String> set = new HashSet<>();
		if (meta != null) {
			set.addAll(Arrays.asList(meta.ignoreFields()));
		}
		return set;
	}

	private static Object instantiate(Class<?> clazz) {
		try {
			var ctor = clazz.getDeclaredConstructor();
			ctor.setAccessible(true);
			return ctor.newInstance();
		} catch (Exception e) {
			throw new IllegalStateException("无法实例化审计实体快照：" + clazz.getName(), e);
		}
	}

	private static Object loadFromDb(String tableName, Class<?> entityClass, Long id) {
		try {
			Row row = Db.selectOneById(tableName, "id", id);
			if (row == null) {
				return null;
			}
			Object entity = instantiate(entityClass);
			for (Class<?> c = entityClass; c != null && c != Object.class; c = c.getSuperclass()) {
				for (Field f : c.getDeclaredFields()) {
					if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
						continue;
					}
					Column col = f.getAnnotation(Column.class);
					if (col != null && col.ignore()) {
						continue;
					}
					String colName = (col != null && !col.value().isBlank())
						? col.value() : camelToSnake(f.getName());
					Object raw = row.get(colName);
					if (raw == null) {
						raw = row.get(colName.toUpperCase(Locale.ROOT));
					}
					if (raw != null && f.getType().isInstance(raw)) {
						f.setAccessible(true);
						f.set(entity, raw);
					} else if (raw instanceof Number num) {
						f.setAccessible(true);
						if (f.getType() == Long.class || f.getType() == long.class) {
							f.set(entity, num.longValue());
						} else if (f.getType() == Integer.class || f.getType() == int.class) {
							f.set(entity, num.intValue());
						}
					}
				}
			}
			return entity;
		} catch (Exception e) {
			log.debug("按表加载变更前快照失败 table={} id={}: {}", tableName, id, e.getMessage());
			return null;
		}
	}

	private static String camelToSnake(String name) {
		StringBuilder sb = new StringBuilder(name.length() + 4);
		for (int i = 0; i < name.length(); i++) {
			char ch = name.charAt(i);
			if (Character.isUpperCase(ch)) {
				if (i > 0) {
					sb.append('_');
				}
				sb.append(Character.toLowerCase(ch));
			} else {
				sb.append(ch);
			}
		}
		return sb.toString();
	}

	private static String defaultOperator() {
		try {
			Object loginId = StpUtil.getLoginIdDefaultNull();
			return loginId == null ? null : loginId.toString();
		} catch (Exception ignored) {
			return null;
		}
	}
}
