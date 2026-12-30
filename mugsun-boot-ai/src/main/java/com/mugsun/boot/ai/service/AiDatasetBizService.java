package com.mugsun.boot.ai.service;

import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.support.AiIds;
import com.mugsun.boot.ai.entity.*;
import com.mugsun.boot.ai.mapper.AiDatasetMapper;
import com.mugsun.boot.ai.mapper.AiDatasetTableMapper;
import com.mugsun.boot.ai.mapper.AiDatasetTermMapper;
import com.mugsun.boot.ai.mapper.AiTerminologyMapper;
import com.mugsun.boot.ai.support.AiLlmClient;
import com.mugsun.boot.ai.support.SqlReadOnlyChecker;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.RuntimeSql;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.util.UpdateEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;

import java.util.*;
import com.mugsun.boot.common.web.PageBounds;

@Service
public class AiDatasetBizService {

	private final AiModuleService moduleService;
	private final AiDatasetMapper datasetMapper;
	private final AiDatasetTableMapper tableMapper;
	private final AiTerminologyMapper terminologyMapper;
	private final AiDatasetTermMapper termLinkMapper;
	private final AiDatasourceBizService datasourceBizService;
	private final AiModelBizService modelBizService;
	private final AiLlmClient llmClient;
	private final ObjectMapper objectMapper;
	private final JdbcTemplate jdbc;

	public AiDatasetBizService(AiModuleService moduleService, AiDatasetMapper datasetMapper,
							   AiDatasetTableMapper tableMapper, AiTerminologyMapper terminologyMapper,
							   AiDatasetTermMapper termLinkMapper, AiDatasourceBizService datasourceBizService,
							   AiModelBizService modelBizService, AiLlmClient llmClient, ObjectMapper objectMapper,
							   DataSource dataSource) {
		this.moduleService = moduleService;
		this.datasetMapper = datasetMapper;
		this.tableMapper = tableMapper;
		this.terminologyMapper = terminologyMapper;
		this.termLinkMapper = termLinkMapper;
		this.datasourceBizService = datasourceBizService;
		this.modelBizService = modelBizService;
		this.llmClient = llmClient;
		this.objectMapper = objectMapper;
		this.jdbc = new JdbcTemplate(dataSource);
	}

	public Page<AiDataset> page(long pageNum, long pageSize, String name) {
		moduleService.requireEnabled();
		if (pageNum < 1) {
			throw new ServiceException("页码请从 1 开始");
		}
		if (pageSize < 1 || pageSize > 100) {
			throw new ServiceException("每页条数请在 1 到 100 之间");
		}
		QueryWrapper q = QueryWrapper.create().orderBy("id", false);
		if (name != null && !name.isBlank()) {
			String keyword = name.trim();
			if (keyword.length() > 64) {
				keyword = keyword.substring(0, 64);
			}
			q.like("name", AiIds.escapeLike(keyword));
		}
		return datasetMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), q);
	}

	public AiDataset detail(Long id) {
		moduleService.requireEnabled();
		return require(id);
	}

	@Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
	public AiDataset submit(AiDataset body) {
		moduleService.requireEnabled();
		if (body == null) {
			throw new ServiceException("请填写问数名称。用来在列表里区分");
		}
		String name = body.getName() == null ? "" : body.getName().trim();
		if (name.isEmpty()) {
			throw new ServiceException("请填写问数名称。用来在列表里区分");
		}
		if (name.length() > 64) {
			throw new ServiceException("问数名称请控制在 64 个字以内");
		}
		String description = body.getDescription() == null ? "" : body.getDescription().trim();
		if (description.length() > 200) {
			throw new ServiceException("描述请控制在 200 个字以内");
		}
		if (body.getEnabled() != null && body.getEnabled() != 0 && body.getEnabled() != 1) {
			throw new ServiceException("状态请选择启用或停用");
		}
		requireUnique(name, body.getId());
		if (body.getId() == null) {
			body.sanitizeForInsert();
			body.setTenantId(TenantContext.current());
			body.setName(name);
			body.setDescription(description.isEmpty() ? null : description);
			if (body.getEnabled() == null) {
				body.setEnabled(AiConstants.FLAG_YES);
			}
			datasetMapper.insert(body);
			return body;
		}
		AiDataset db = lockDataset(body.getId());
		db.setName(name);
		db.setDescription(description.isEmpty() ? null : description);
		if (body.getEnabled() != null) {
			db.setEnabled(body.getEnabled());
		}
		datasetMapper.update(db);
		return db;
	}

	@Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
	public List<AiDataset> remove(List<Long> ids) {
		moduleService.requireEnabled();
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请先选择要删除的问数");
		}
		AiIds.requireBatchLimit(ids);
		List<AiDataset> rows = new ArrayList<>();
		for (Long id : ids.stream().distinct().sorted(Comparator.nullsFirst(Long::compareTo)).toList()) {
			rows.add(lockDataset(id));
		}
		for (AiDataset row : rows) {
			tableMapper.deleteByQuery(QueryWrapper.create().eq("dataset_id", row.getId()));
			if (datasetMapper.deleteById(row.getId()) != 1) {
				throw new ServiceException(AiConstants.MSG_DATASET_MISSING);
			}
		}
		return rows;
	}

	@Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
	public AiDataset copy(Long id) {
		moduleService.requireEnabled();
		AiDataset source = lockDataset(id);
		String name = source.getName() + "-副本";
		if (name.length() > 64) {
			throw new ServiceException("复制后的名称会超过 64 个字。请先把原问数名称改短再复制");
		}
		requireUnique(name, null);
		AiDataset copy = new AiDataset();
		copy.sanitizeForInsert();
		copy.setTenantId(TenantContext.current());
		copy.setName(name);
		copy.setDescription(source.getDescription());
		copy.setDatasetType(source.getDatasetType());
		copy.setModelId(source.getModelId());
		copy.setEnabled(source.getEnabled());
		copy.setMaxRows(source.getMaxRows());
		copy.setTimeoutMs(source.getTimeoutMs());
		copy.setIcon(source.getIcon());
		if (datasetMapper.insert(copy) != 1) {
			throw new ServiceException("问数复制失败，请刷新后重试");
		}
		for (AiDatasetTable table : checkedTables(id)) {
			AiDatasetTable row = new AiDatasetTable();
			row.sanitizeForInsert();
			row.setTenantId(copy.getTenantId());
			row.setDatasetId(copy.getId());
			row.setDatasourceId(table.getDatasourceId());
			row.setTableName(table.getTableName());
			row.setTableAlias(table.getTableAlias());
			row.setTableComment(table.getTableComment());
			row.setFieldsJson(table.getFieldsJson());
			row.setRelationsJson(table.getRelationsJson());
			if (tableMapper.insert(row) != 1) {
				throw new ServiceException("选表配置保存失败，请刷新后重试");
			}
		}
		return copy;
	}

	public Map<String, Object> config(Long id) {
		moduleService.requireEnabled();
		AiDataset dataset = require(id);
		List<AiDatasetTable> rows = tables(id);
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("tables", rows.stream().map(AiDatasetTable::getTableName).toList());
		data.put("datasourceId", rows.isEmpty() || rows.get(0).getDatasourceId() == null
			? null : String.valueOf(rows.get(0).getDatasourceId()));
		data.put("bizDesc", dataset.getDescription() == null ? "" : dataset.getDescription());
		return data;
	}

	@Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
	public void saveConfig(Long id, Long datasourceId, List<String> tableNames, String bizDesc) {
		moduleService.requireEnabled();
		if (datasourceId == null) {
			throw new ServiceException("请先选择数据源。选好后才能保存表");
		}
		datasourceBizService.requireRaw(datasourceId);
		String description = bizDesc == null ? "" : bizDesc.trim();
		if (description.length() > 200) {
			throw new ServiceException("描述请控制在 200 个字以内");
		}
		Set<String> names = new LinkedHashSet<>();
		if (tableNames != null) {
			for (String raw : tableNames) {
				if (raw == null || raw.isBlank()) {
					continue;
				}
				String tableName = raw.trim();
				if (!tableName.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
					throw new ServiceException("表名只能包含字母、数字和下划线。请重新选择");
				}
				names.add(tableName);
			}
		}
		if (names.isEmpty()) {
			throw new ServiceException("请至少选择一张表。没有表就没法问数");
		}
		AiDataset dataset = lockDataset(id);
		// 只改描述，允许显式清空。
		AiDataset patch = UpdateEntity.of(AiDataset.class, id);
		patch.setDescription(description.isEmpty() ? null : description);
		if (datasetMapper.update(patch) != 1) {
			throw new ServiceException(AiConstants.MSG_DATASET_MISSING);
		}
		for (AiDatasetTable old : checkedTables(id)) {
			// 交集原行不动，包括 ID、别名、注释、字段及关联。
			if (datasourceId.equals(old.getDatasourceId()) && names.remove(old.getTableName())) {
				continue;
			}
			if (tableMapper.deleteById(old.getId()) != 1) {
				throw new ServiceException("表不存在，请刷新列表后重试");
			}
		}
		for (String tableName : names) {
			AiDatasetTable row = new AiDatasetTable();
			row.sanitizeForInsert();
			row.setTenantId(dataset.getTenantId());
			row.setDatasetId(id);
			row.setDatasourceId(datasourceId);
			row.setTableName(tableName);
			if (tableMapper.insert(row) != 1) {
				throw new ServiceException("选表配置保存失败，请刷新后重试");
			}
		}
	}

	@Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
	public AiDatasetTable saveTable(Long id, Long datasetId, Long datasourceId, String tableName, String tableAlias,
								   String tableComment, String fieldsJson, String relationsJson) {
		moduleService.requireEnabled();
		String name = normalizeTableName(tableName);
		String alias = limit(tableAlias, 64, "别名请控制在 64 个字以内");
		String comment = limit(tableComment, 255, "说明请控制在 255 个字以内");
		if (datasourceId != null) {
			datasourceBizService.requireRaw(datasourceId);
		}
		AiDataset dataset = lockDataset(datasetId);
		AiDatasetTable row;
		if (id == null) {
			row = new AiDatasetTable();
			row.sanitizeForInsert();
		} else {
			row = tableMapper.selectOneById(id);
			if (row == null || !datasetId.equals(row.getDatasetId())) {
				throw new ServiceException("表不存在，请刷新列表后重试");
			}
			// 选择性更新忽略 null，查重时也必须使用实际保留的数据源。
			if (datasourceId == null) {
				datasourceId = row.getDatasourceId();
			}
			row.sanitizeForUpdate();
		}
		QueryWrapper same = QueryWrapper.create().eq("dataset_id", datasetId).eq("table_name", name);
		if (datasourceId == null) {
			same.isNull("datasource_id");
		} else {
			same.eq("datasource_id", datasourceId);
		}
		if (id != null) {
			same.ne("id", id);
		}
		if (tableMapper.selectCountByQuery(same) > 0) {
			throw new ServiceException("该数据源的表已经在问数中，请编辑原配置");
		}
		row.setTenantId(dataset.getTenantId());
		row.setDatasetId(datasetId);
		row.setDatasourceId(datasourceId);
		row.setTableName(name);
		row.setTableAlias(alias);
		row.setTableComment(comment);
		row.setFieldsJson(fieldsJson);
		row.setRelationsJson(relationsJson);
		if ((id == null ? tableMapper.insert(row) : tableMapper.update(row)) != 1) {
			throw new ServiceException("选表配置保存失败，请刷新后重试");
		}
		return row;
	}

	// 所有选表写入口按六方言统一锁同一父行（SQL Server 走 WITH (UPDLOCK, ROWLOCK)），
	// 等待结束后在 READ_COMMITTED 下由 mapper 重读并复核租户归属与有效状态。
	private AiDataset lockDataset(Long id) {
		if (id == null) {
			throw new ServiceException(AiConstants.MSG_DATASET_MISSING);
		}
		String tenant = TenantContext.current();
		if (tenant != null) {
			jdbc.query(RuntimeSql.lockRow(DbDialects.current(), "ai_dataset", "id",
				"id = ? AND tenant_id = ? AND is_deleted = 0"), rs -> {}, id, tenant);
		} else {
			jdbc.query(RuntimeSql.lockRow(DbDialects.current(), "ai_dataset", "id",
				"id = ? AND is_deleted = 0"), rs -> {}, id);
		}
		AiDataset dataset = datasetMapper.selectOneById(id);
		if (dataset == null) {
			throw new ServiceException(AiConstants.MSG_DATASET_MISSING);
		}
		return dataset;
	}

	private record TableKey(Long datasourceId, String name) {}

	// 调用方已持有父行锁。历史重复项可能各自带有扩展信息，不能静默删掉其中一条。
	private List<AiDatasetTable> checkedTables(Long datasetId) {
		List<AiDatasetTable> rows = tableMapper.selectListByQuery(
			QueryWrapper.create().eq("dataset_id", datasetId).orderBy("id", true));
		Set<TableKey> seen = new HashSet<>();
		for (AiDatasetTable row : rows) {
			if (!seen.add(new TableKey(row.getDatasourceId(), row.getTableName()))) {
				throw new ServiceException("存在重复选表，请先核对并合并配置");
			}
		}
		return rows;
	}

	public List<AiDatasetTable> tables(Long datasetId) {
		moduleService.requireEnabled();
		// 先校验父问数归属，防止跨租户按 datasetId 越权读取表结构
		require(datasetId);
		return tableMapper.selectListByQuery(QueryWrapper.create().eq("dataset_id", datasetId));
	}

	public AiTerminology saveTerm(Long id, Long datasetId, String name, String content, String synonyms, String remark) {
		moduleService.requireEnabled();
		if (datasetId != null) {
			require(datasetId);
		}
		String termName = requireText(name, "请填写术语", 64, "术语请控制在 64 个字以内");
		String body = content == null ? "" : content.trim();
		if (body.isEmpty()) {
			throw new ServiceException("请填写释义，说明这个词在问数里是什么意思");
		}
		if (body.length() > 2000) {
			throw new ServiceException("释义请控制在 2000 字以内");
		}
		String syn = limit(synonyms, 512, "同义词请控制在 512 个字以内");
		String note = limit(remark, 255, "备注请控制在 255 个字以内");
		AiTerminology row;
		if (id == null) {
			row = new AiTerminology();
			row.sanitizeForInsert();
			row.setTenantId(TenantContext.current());
		} else {
			row = terminologyMapper.selectOneById(id);
			if (row == null) {
				throw new ServiceException("术语不存在，请刷新列表后重试");
			}
			row.sanitizeForUpdate();
		}
		row.setName(termName);
		row.setContent(body);
		if (syn != null) {
			row.setSynonyms(syn);
		}
		row.setRemark(note);
		if (id == null) {
			terminologyMapper.insert(row);
		} else {
			terminologyMapper.update(row);
		}
		if (datasetId != null) {
			bindIfAbsent(datasetId, row.getId());
		}
		return row;
	}

	public List<AiTerminology> termsOf(Long datasetId) {
		moduleService.requireEnabled();
		require(datasetId);
		List<Long> ids = termLinkMapper.selectListByQuery(QueryWrapper.create().eq("dataset_id", datasetId))
			.stream().map(AiDatasetTerm::getTerminologyId).filter(Objects::nonNull).distinct().toList();
		if (ids.isEmpty()) {
			return List.of();
		}
		return terminologyMapper.selectListByQuery(QueryWrapper.create().in("id", ids).orderBy("id", false));
	}

	public String bindTerm(Long datasetId, Long terminologyId) {
		moduleService.requireEnabled();
		require(datasetId);
		AiTerminology term = terminologyMapper.selectOneById(terminologyId);
		if (term == null) {
			throw new ServiceException("术语不存在，请刷新列表后重试");
		}
		if (!bindIfAbsent(datasetId, terminologyId)) {
			throw new ServiceException(I18n.get("「{0}」已经在这份问数里。不用再绑一次", term.getName()));
		}
		return term.getName();
	}

	public String removeTerm(Long datasetId, Long terminologyId) {
		moduleService.requireEnabled();
		require(datasetId);
		AiTerminology term = terminologyMapper.selectOneById(terminologyId);
		if (term == null) {
			throw new ServiceException("术语不存在，请刷新列表后重试");
		}
		AiDatasetTerm link = termLinkMapper.selectOneByQuery(QueryWrapper.create()
			.eq("dataset_id", datasetId).eq("terminology_id", terminologyId));
		if (link == null) {
			throw new ServiceException("这条术语不在当前问数里。请刷新后再试");
		}
		termLinkMapper.deleteById(link.getId());
		long others = termLinkMapper.selectCountByQuery(QueryWrapper.create().eq("terminology_id", terminologyId));
		if (others == 0) {
			terminologyMapper.deleteById(terminologyId);
			return "已删除「" + term.getName() + "」。问数时不会再带上这条术语";
		}
		return "已从这份问数拿掉「" + term.getName() + "」。其他问数还在用它";
	}

	private boolean bindIfAbsent(Long datasetId, Long terminologyId) {
		long linked = termLinkMapper.selectCountByQuery(QueryWrapper.create()
			.eq("dataset_id", datasetId).eq("terminology_id", terminologyId));
		if (linked > 0) {
			return false;
		}
		AiDatasetTerm link = new AiDatasetTerm();
		link.sanitizeForInsert();
		link.setDatasetId(datasetId);
		link.setTerminologyId(terminologyId);
		termLinkMapper.insert(link);
		return true;
	}

	/** 运行前置校验：问数已停用时禁止查库与调用模型 */
	private AiDataset requireEnabledDataset(Long datasetId) {
		AiDataset ds = require(datasetId);
		if (!Integer.valueOf(1).equals(ds.getEnabled())) {
			throw new ServiceException("这个问数已停用。请先在问数管理里启用后再运行");
		}
		return ds;
	}

	public Map<String, Object> ask(Long datasetId, String question) {
		moduleService.requireEnabled();
		AiDataset ds = requireEnabledDataset(datasetId);
		if (question == null || question.isBlank()) {
			throw new ServiceException("请先填写问题。用来生成查询");
		}
		List<AiDatasetTable> tables = tables(datasetId);
		if (tables.isEmpty()) {
			throw new ServiceException("还没有配置数据表。请先点配置，选好表后再问");
		}
		AiDatasetTable first = tables.get(0);
		AiDatasource datasource = datasourceBizService.requireRaw(first.getDatasourceId());
		Set<String> allowed = resolveAllowedTables(datasource, tables);
		StringBuilder schema = new StringBuilder();
		for (AiDatasetTable t : tables) {
			schema.append("表 ").append(t.getTableName());
			if (t.getTableAlias() != null) {
				schema.append("(").append(t.getTableAlias()).append(")");
			}
			schema.append("\n").append(t.getFieldsJson() == null ? "" : t.getFieldsJson()).append("\n");
		}
		AiModel model = ds.getModelId() != null ? modelBizService.requireRaw(ds.getModelId())
			: modelBizService.requireDefaultChat();
		String sqlRaw = llmClient.chat(model, List.of(
			Map.of("role", "system", "content",
				"你是 NL2SQL 助手。只输出一条 PostgreSQL SELECT（可 WITH），不要 markdown。"
					+ "只能使用下列表，禁止其它表：\n" + String.join(", ", allowed) + "\n\n" + schema),
			Map.of("role", "user", "content", question == null ? "" : question)
		), 512);
		String sql = SqlReadOnlyChecker.check(stripSql(sqlRaw), allowed).sql();
		List<Map<String, Object>> rows = query(ds, datasource, sql);
		Map<String, Object> resp = new HashMap<>();
		resp.put("sql", sql);
		resp.put("rows", rows);
		return resp;
	}

	/** 数据集表 ∪ 数据源表白名单（若配置）取交集；无白名单则仅数据集表白名单 */
	private Set<String> resolveAllowedTables(AiDatasource datasource, List<AiDatasetTable> tables) {
		Set<String> fromDataset = new LinkedHashSet<>();
		for (AiDatasetTable t : tables) {
			if (t.getTableName() != null && !t.getTableName().isBlank()) {
				fromDataset.add(t.getTableName().trim().toLowerCase(Locale.ROOT));
			}
		}
		if (fromDataset.isEmpty()) {
			// 空集合在检查器里表示不限表，问数不能带着空集合去查
			throw new ServiceException("还没有配置数据表。请先点配置，选好表后再问");
		}
		String wl = datasource.getTableWhitelist();
		if (wl == null || wl.isBlank()) {
			return fromDataset;
		}
		Set<String> fromDs = new LinkedHashSet<>();
		for (String part : wl.split("[,;\\s]+")) {
			if (!part.isBlank()) {
				fromDs.add(part.trim().toLowerCase(Locale.ROOT));
			}
		}
		if (fromDs.isEmpty()) {
			return fromDataset;
		}
		Set<String> intersect = new LinkedHashSet<>();
		for (String t : fromDataset) {
			if (fromDs.contains(t)) {
				intersect.add(t);
			}
		}
		if (intersect.isEmpty()) {
			throw new ServiceException("数据集表不在数据源表白名单内");
		}
		return intersect;
	}

	/** 按数据集配置的行数上限和超时，执行一条已经过 SqlReadOnlyChecker 检查的查询 */
	private List<Map<String, Object>> query(AiDataset ds, AiDatasource datasource, String sql) {
		int maxRows = ds.getMaxRows() == null || ds.getMaxRows() <= 0 ? 1000 : ds.getMaxRows();
		int timeoutMs = ds.getTimeoutMs() == null ? 0 : ds.getTimeoutMs();
		return datasourceBizService.runQuery(datasource, sql, List.of(), maxRows, timeoutMs);
	}

	public Map<String, Object> analyze(Long datasetId, String question) {
		moduleService.requireEnabled();
		if (question == null || question.isBlank()) {
			throw new ServiceException("请先填写要分析的问题");
		}
		AiDataset ds = requireEnabledDataset(datasetId);
		AiModel model = ds.getModelId() != null ? modelBizService.requireRaw(ds.getModelId())
			: modelBizService.requireDefaultChat();
		try {
			String text = llmClient.chat(model, List.of(
				Map.of("role", "user", "content", "请分析以下业务问题并给出要点（不执行 SQL）：" + question)
			), 1024);
			return Map.of("analysis", text == null ? "" : text);
		} catch (Exception ignored) {
			throw new ServiceException("这次没有分析成功。请确认默认对话模型已激活，稍后再试");
		}
	}

	/**
	 * 模型建议：仅将问题交由模型生成文字建议，不查数据集行也不做趋势计算。
	 * 响应返回 suggestion 字段（与查库回答语义区分），接口路径保持 /predict 以兼容调用方。
	 */
	public Map<String, Object> predict(Long datasetId, String question) {
		moduleService.requireEnabled();
		if (question == null || question.isBlank()) {
			throw new ServiceException("请先填写要建议的问题");
		}
		AiDataset ds = requireEnabledDataset(datasetId);
		AiModel model = ds.getModelId() != null ? modelBizService.requireRaw(ds.getModelId())
			: modelBizService.requireDefaultChat();
		try {
			String text = llmClient.chat(model, List.of(
				Map.of("role", "user", "content", "请基于业务语境给出建议要点（不查数据、不做趋势计算）：" + question)
			), 1024);
			return Map.of("suggestion", text == null ? "" : text);
		} catch (Exception ignored) {
			throw new ServiceException("这次没有生成建议。请确认默认对话模型已激活，稍后再试");
		}
	}

	public List<String> suggest(Long datasetId) {
		moduleService.requireEnabled();
		AiDataset ds = require(datasetId);
		List<AiDatasetTable> tables = tables(datasetId);
		List<String> out = new ArrayList<>();
		out.add("一共有多少条记录？");
		if (!tables.isEmpty()) {
			String t = tables.get(0).getTableName();
			out.add("统计表 " + t + " 的行数");
			out.add("列出 " + t + " 最近 10 条数据");
		}
		if (ds.getName() != null) {
			out.add(ds.getName() + " 的核心指标有哪些？");
		}
		return out;
	}

	public Map<String, Object> rerunSql(Long datasetId, String sqlRaw) {
		moduleService.requireEnabled();
		AiDataset ds = requireEnabledDataset(datasetId);
		List<AiDatasetTable> tables = tables(datasetId);
		if (sqlRaw == null || sqlRaw.isBlank()) {
			throw new ServiceException("请先填写要重跑的查询");
		}
		if (tables.isEmpty()) {
			throw new ServiceException("还没有配置数据表。请先点配置，选好表后再重跑");
		}
		AiDatasource datasource = datasourceBizService.requireRaw(tables.get(0).getDatasourceId());
		Set<String> allowed = resolveAllowedTables(datasource, tables);
		String sql = SqlReadOnlyChecker.check(stripSql(sqlRaw), allowed).sql();
		List<Map<String, Object>> rows = query(ds, datasource, sql);
		return Map.of("sql", sql, "rows", rows, "message", "已重跑，共 " + rows.size() + " 行");
	}

	private String stripSql(String raw) {
		if (raw == null) {
			return "";
		}
		String s = raw.trim();
		if (s.startsWith("```")) {
			int nl = s.indexOf('\n');
			if (nl > 0) {
				s = s.substring(nl + 1);
			}
			int end = s.lastIndexOf("```");
			if (end > 0) {
				s = s.substring(0, end);
			}
		}
		return s.trim();
	}

	private void requireUnique(String name, Long id) {
		QueryWrapper query = QueryWrapper.create().eq("name", name);
		if (id != null) {
			query.ne("id", id);
		}
		if (datasetMapper.selectCountByQuery(query) > 0) {
			throw new ServiceException(I18n.get("已经有叫「{0}」的问数。请换一个名称，或打开原来那个", name));
		}
	}

	private static String normalizeTableName(String raw) {
		if (raw == null || raw.isBlank()) {
			throw new ServiceException("请填写表名");
		}
		String name = raw.trim();
		if (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
			throw new ServiceException("表名只能包含字母、数字和下划线。请重新选择");
		}
		return name;
	}

	private static String requireText(String raw, String empty, int max, String tooLong) {
		if (raw == null || raw.isBlank()) {
			throw new ServiceException(empty);
		}
		String text = raw.trim();
		if (text.length() > max) {
			throw new ServiceException(tooLong);
		}
		return text;
	}

	private static String limit(String raw, int max, String tooLong) {
		if (raw == null || raw.isBlank()) {
			return null;
		}
		String text = raw.trim();
		if (text.length() > max) {
			throw new ServiceException(tooLong);
		}
		return text;
	}

	private AiDataset require(Long id) {
		AiDataset d = datasetMapper.selectOneById(id);
		if (d == null) {
			throw new ServiceException(AiConstants.MSG_DATASET_MISSING);
		}
		return d;
	}
}
