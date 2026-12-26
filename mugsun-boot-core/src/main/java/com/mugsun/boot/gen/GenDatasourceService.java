package com.mugsun.boot.gen;

import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.datasource.JdbcUrlMasker;
import com.mugsun.boot.gen.entity.GenDatasource;
import com.mugsun.boot.gen.mapper.GenDatasourceMapper;
import com.mugsun.boot.security.JdbcUrlValidator;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;
import com.mugsun.boot.common.web.PageBounds;

/**
 * 代码生成数据源。口令只落库，列表不回传。连不上也保存，并用说明告诉下一步。
 */
@Service
public class GenDatasourceService {

	private static final Logger log = LoggerFactory.getLogger(GenDatasourceService.class);
	private static final Pattern URL = Pattern.compile("^jdbc:(postgresql|kingbase8|opengauss|mysql|dm|oracle):\\S{1,280}$");
	private static final Pattern USER = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_@.-]{0,63}$");
	private static final String CONNECTED = "数据源连接测试通过，可在代码生成中选用";
	private static final String UNREACHABLE = "数据源连接失败，请核对连接地址、库名及网络连通性后重新测试";
	private static final String REJECTED = "数据库认证失败，请核对用户名与密码后重新测试";
	private static final String UNKNOWN_DB = "目标数据库不存在，请核对连接地址中的库名后重新测试";

	private final GenDatasourceMapper datasourceMapper;
	private final GenService genService;

	public GenDatasourceService(GenDatasourceMapper datasourceMapper, GenService genService) {
		this.datasourceMapper = datasourceMapper;
		this.genService = genService;
	}

	public Page<GenDatasource> page(long pageNum, long pageSize, String name) {
		QueryWrapper query = QueryWrapper.create().orderBy("id", false);
		if (name != null && !name.isBlank()) {
			query.like("ds_name", PageBounds.escapeLike(name.trim()));
		}
		return datasourceMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize, 100), query);
	}

	public List<GenDatasource> listConnected() {
		return datasourceMapper.selectListByQuery(QueryWrapper.create()
			.eq("connect_status", 1)
			.orderBy("id", true));
	}

	public GenDatasource require(Long id) {
		if (id == null) {
			throw new ServiceException("请从列表中选择一套数据源后再操作");
		}
		GenDatasource row = datasourceMapper.selectOneById(id);
		if (row == null) {
			throw new ServiceException("数据源不存在，或属于其他租户，请刷新列表后重试");
		}
		return row;
	}

	public List<Map<String, Object>> tables(Long id) {
		GenDatasource row = require(id);
		if (!Integer.valueOf(1).equals(row.getConnectStatus())) {
			throw new ServiceException("该数据源尚未通过连通性测试，请先在「数据源」页面测试通过后再选择表");
		}
		try {
			return genService.tablesOf(row.getJdbcUrl(), row.getUsername(), row.getPassword());
		} catch (ServiceException ex) {
			throw ex;
		}
	}

	public Map<String, Object> save(Long id, String name, String url, String username, String password, String remark) {
		String dsName = requireText(name, "请填写数据源名称", 64, "数据源名称请控制在 64 字以内");
		String jdbcUrl = normalizeUrl(url);
		String user = normalizeUser(username);
		String note = remark == null ? "" : remark.trim();
		if (note.length() > 200) {
			throw new ServiceException("备注请控制在 200 字以内");
		}
		QueryWrapper dup = QueryWrapper.create().eq("ds_name", dsName);
		if (id != null) {
			dup.ne("id", id);
		}
		if (datasourceMapper.selectCountByQuery(dup) > 0) {
			throw new ServiceException("数据源名称已存在，请更换后重试");
		}
		GenDatasource row;
		if (id == null) {
			String secret = requireText(password, "请填写数据库口令。保存后不会再显示，修改时留空则沿用原来的口令（改了连接地址要重新填）", 128,
				"数据库口令请控制在 128 字以内");
			row = new GenDatasource();
			String tenant = TenantContext.current();
			row.setTenantId(tenant == null ? TenantConstants.DEFAULT_TENANT_ID : tenant);
			row.setDsName(dsName);
			row.setJdbcUrl(jdbcUrl);
			row.setUsername(user);
			row.setPassword(secret);
			row.setDriverClass(driverOf(jdbcUrl));
			row.setRemark(note);
			row.sanitizeForInsert();
			applyProbe(row);
			datasourceMapper.insert(row);
		} else {
			row = require(id);
			// 地址变了就不沿用库里的口令：否则把地址改成自己的服务器，下面的连通性检查会带着原来的口令连过去
			if ((password == null || password.isBlank()) && !jdbcUrl.equals(row.getJdbcUrl())
				&& row.getPassword() != null && !row.getPassword().isBlank()) {
				throw new ServiceException("连接地址改了，请同时重新填写数据库口令。保存过的口令只用于原来的地址，不会带到新地址");
			}
			if (password != null && !password.isBlank()) {
				if (password.trim().length() > 128) {
					throw new ServiceException("数据库口令请控制在 128 字以内");
				}
				row.setPassword(password.trim());
			}
			row.setDsName(dsName);
			row.setJdbcUrl(jdbcUrl);
			row.setUsername(user);
			row.setDriverClass(driverOf(jdbcUrl));
			row.setRemark(note);
			row.sanitizeForUpdate();
			applyProbe(row);
			datasourceMapper.update(row);
		}
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("id", row.getId());
		body.put("connected", Integer.valueOf(1).equals(row.getConnectStatus()));
		body.put("message", I18n.translate(row.getConnectMsg()));
		return body;
	}

	@Transactional(rollbackFor = Exception.class)
	public List<GenDatasource> remove(List<Long> ids) {
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请先勾选要删除的数据源");
		}
		PageBounds.requireBatchLimit(ids);
		List<GenDatasource> rows = new ArrayList<>();
		for (Long id : ids) {
			GenDatasource row = datasourceMapper.selectOneById(id);
			if (row == null) {
				throw new ServiceException("数据源不存在，或属于其他租户，请刷新列表后重试");
			}
			rows.add(row);
		}
		for (GenDatasource row : rows) {
			datasourceMapper.deleteById(row.getId());
		}
		return rows;
	}

	public Map<String, Object> test(Long id) {
		GenDatasource row = require(id);
		applyProbe(row);
		row.sanitizeForUpdate();
		datasourceMapper.update(row);
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("connected", Integer.valueOf(1).equals(row.getConnectStatus()));
		body.put("message", I18n.translate(row.getConnectMsg()));
		return body;
	}

	public static Map<String, Object> view(GenDatasource row) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("id", row.getId());
		map.put("dsName", row.getDsName());
		map.put("jdbcUrl", JdbcUrlMasker.mask(row.getJdbcUrl()));
		map.put("username", row.getUsername());
		map.put("driverClass", row.getDriverClass());
		map.put("remark", row.getRemark());
		map.put("passwordSet", row.getPassword() != null && !row.getPassword().isBlank());
		map.put("connectStatus", row.getConnectStatus());
		map.put("connectMsg", I18n.translate(row.getConnectMsg()));
		map.put("connectTime", row.getConnectTime());
		map.put("createTime", row.getCreateTime());
		return map;
	}

	public static Map<String, Object> option(GenDatasource row) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("id", row.getId());
		map.put("dsName", row.getDsName());
		return map;
	}

	private void applyProbe(GenDatasource row) {
		String message = probe(row.getJdbcUrl(), row.getUsername(), row.getPassword());
		row.setConnectTime(LocalDateTime.now());
		if (CONNECTED.equals(message)) {
			row.setConnectStatus(1);
			row.setConnectMsg(message);
		} else {
			row.setConnectStatus(0);
			row.setConnectMsg(message);
		}
	}

	private String probe(String url, String username, String password) {
		String safeUrl = JdbcUrlValidator.validate(sanitizeJdbcUrl(url));
		try (Connection connection = DriverManager.getConnection(safeUrl, connectionProperties(username, password))) {
			if (connection.isValid(2)) {
				return CONNECTED;
			}
			return UNREACHABLE;
		} catch (SQLException ex) {
			log.warn("gen datasource probe failed state={}", ex.getSQLState());
			return hint(ex);
		}
	}

	/** 每次建连独立传超时属性，避免并发修改全局静态 DriverManager.setLoginTimeout */
	static Properties connectionProperties(String username, String password) {
		Properties props = new Properties();
		if (username != null) {
			props.setProperty("user", username);
		}
		if (password != null) {
			props.setProperty("password", password);
		}
		props.setProperty("connectTimeout", "3");
		props.setProperty("loginTimeout", "3");
		props.setProperty("socketTimeout", "5");
		return props;
	}

	static String hint(SQLException ex) {
		String state = ex.getSQLState() == null ? "" : ex.getSQLState();
		if ("28P01".equals(state) || "28000".equals(state)) {
			return REJECTED;
		}
		if ("3D000".equals(state)) {
			return UNKNOWN_DB;
		}
		return UNREACHABLE;
	}

	/** 建连参数白名单：以外的参数一律剥掉（黑名单式拦截漏过 socketFactory/loggerFile/sslfactory/queryInterceptors 等同类参数，建连时可借驱动参数写文件或加载类） */
	private static final java.util.Set<String> ALLOWED_JDBC_PARAMS = java.util.Set.of(
		"sslmode", "connecttimeout", "sockettimeout", "currentschema", "application_name",
		"logintimeout", "usessl", "requiressl", "servertimezone", "characterencoding", "useunicode", "ssl");

	/** 剥掉 JDBC 地址查询串（含 ? 与 ; 分隔属性）里的非白名单参数，同时剥离或拒绝内嵌 user:pass@ 凭据 */
	public static String sanitizeJdbcUrl(String url) {
		if (url == null) {
			return null;
		}
		int q = url.indexOf('?');
		int semi = url.indexOf(';');
		int cut = (q >= 0 && semi >= 0) ? Math.min(q, semi) : Math.max(q, semi);
		String base = cut < 0 ? url : url.substring(0, cut);
		// 拒绝内嵌 userinfo（//user:pass@ 或 oracle user/pass@），账号与口令须走独立字段
		int slash = base.indexOf("//");
		if (slash >= 0) {
			String after = base.substring(slash + 2);
			int pathStart = after.indexOf('/');
			String authority = pathStart >= 0 ? after.substring(0, pathStart) : after;
			if (authority.contains("@")) {
				throw new ServiceException("连接地址里不要内嵌用户名或口令，请在下方独立填写");
			}
		} else if (base.startsWith("jdbc:oracle:") && base.contains("/") && base.contains("@")
			&& base.indexOf('/') < base.indexOf('@')) {
			throw new ServiceException("连接地址里不要内嵌用户名或口令，请在下方独立填写");
		}
		if (cut < 0 || cut == url.length() - 1) {
			return base;
		}
		char sep = url.charAt(cut);
		StringBuilder kept = new StringBuilder();
		for (String pair : url.substring(cut + 1).split("[&;]")) {
			if (pair.isEmpty()) {
				continue;
			}
			String key = pair;
			int eq = pair.indexOf('=');
			if (eq >= 0) {
				key = pair.substring(0, eq);
			}
			if (ALLOWED_JDBC_PARAMS.contains(key.trim().toLowerCase(java.util.Locale.ROOT))) {
				if (!kept.isEmpty()) {
					kept.append(sep == ';' ? ';' : '&');
				}
				kept.append(pair);
			}
		}
		return kept.isEmpty() ? base : base + sep + kept;
	}

	private static String normalizeUrl(String raw) {
		String url = requireText(raw, "请填写连接地址，例如 jdbc:postgresql://主机:端口/库名", 300,
			"连接地址请控制在 300 字以内");
		if (!URL.matcher(url).matches()) {
			throw new ServiceException("连接地址需要以 jdbc:postgresql、jdbc:kingbase8、jdbc:opengauss、jdbc:mysql、jdbc:dm 或 jdbc:oracle 开头，且不能包含空格");
		}
		return JdbcUrlValidator.validate(sanitizeJdbcUrl(url));
	}

	private static String normalizeUser(String raw) {
		String user = requireText(raw, "请填写数据库用户名", 64, "数据库用户名请控制在 64 字以内");
		if (!USER.matcher(user).matches()) {
			throw new ServiceException("数据库用户名请使用字母或数字开头，只能包含字母、数字、下划线、点和连字符");
		}
		return user;
	}

	private static String driverOf(String url) {
		if (url.startsWith("jdbc:postgresql:")) {
			return "org.postgresql.Driver";
		}
		if (url.startsWith("jdbc:kingbase8:")) {
			return "com.kingbase8.Driver";
		}
		if (url.startsWith("jdbc:mysql:")) {
			return "com.mysql.cj.jdbc.Driver";
		}
		if (url.startsWith("jdbc:dm:")) {
			return "dm.jdbc.driver.DmDriver";
		}
		if (url.startsWith("jdbc:oracle:")) {
			return "oracle.jdbc.OracleDriver";
		}
		return "";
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
}
