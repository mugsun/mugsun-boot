package com.mugsun.boot.ai.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.mugsun.boot.common.crypto.Sm4TypeHandler;
import com.mugsun.core.mybatis.base.BaseEntity;
import com.mybatisflex.annotation.Table;
import com.mybatisflex.annotation.Column;

@Table("ai_vector_store")
public class AiVectorStore extends BaseEntity {

	private String tenantId;
	private String name;
	private String storeType;
	private String host;
	private Integer port;
	private String databaseName;
	private String tableName;
	private String collection;
	private Integer dbIndex;
	private String username;
	@Column(typeHandler = Sm4TypeHandler.class)
	private String password;
	private Integer dimensions;
	private String metric;
	private String indexType;
	private Integer builtinFlag;
	private String remark;
	/** 页面提交的原始连接串，不落库。 */
	@Column(ignore = true)
	private String submittedUrl;

	public String getTenantId() {
		return tenantId;
	}

	public void setTenantId(String tenantId) {
		this.tenantId = tenantId;
	}

	public String getName() {
		return name;
	}

	public void setName(String name) {
		this.name = name;
	}

	public String getStoreType() {
		return storeType;
	}

	public void setStoreType(String storeType) {
		this.storeType = storeType;
	}

	public String getHost() {
		return host;
	}

	public void setHost(String host) {
		this.host = host;
	}

	public Integer getPort() {
		return port;
	}

	public void setPort(Integer port) {
		this.port = port;
	}

	public String getDatabaseName() {
		return databaseName;
	}

	public void setDatabaseName(String databaseName) {
		this.databaseName = databaseName;
	}

	public String getTableName() {
		return tableName;
	}

	public void setTableName(String tableName) {
		this.tableName = tableName;
	}

	public String getCollection() {
		return collection;
	}

	public void setCollection(String collection) {
		this.collection = collection;
	}

	public Integer getDbIndex() {
		return dbIndex;
	}

	public void setDbIndex(Integer dbIndex) {
		this.dbIndex = dbIndex;
	}

	public String getUsername() {
		return username;
	}

	public void setUsername(String username) {
		this.username = username;
	}

	public String getPassword() {
		return password;
	}

	public void setPassword(String password) {
		this.password = password;
	}

	public Integer getDimensions() {
		return dimensions;
	}

	public void setDimensions(Integer dimensions) {
		this.dimensions = dimensions;
	}

	public String getMetric() {
		return metric;
	}

	public void setMetric(String metric) {
		this.metric = metric;
	}

	public String getIndexType() {
		return indexType;
	}

	public void setIndexType(String indexType) {
		this.indexType = indexType;
	}

	public Integer getBuiltinFlag() {
		return builtinFlag;
	}

	public void setBuiltinFlag(Integer builtinFlag) {
		this.builtinFlag = builtinFlag;
	}

	public String getRemark() {
		return remark;
	}

	public void setRemark(String remark) {
		this.remark = remark;
	}

	/** 页面只填一个连接串，拆进 host / port / database。 */
	public String getUrl() {
		if (host == null || host.isBlank()) {
			return null;
		}
		if ("pgvector".equalsIgnoreCase(storeType)) {
			return "jdbc:postgresql://" + host + ":" + (port == null ? 5432 : port) + "/"
				+ (databaseName == null ? "" : databaseName);
		}
		return port == null ? host : host + ":" + port;
	}

	/** 供重复提交按名称、类型和地址归并，不带密码。 */
	@Override
	public String toString() {
		String note = remark == null ? "" : remark;
		String secret = password == null ? "" : password;
		String raw = submittedUrl == null ? "" : submittedUrl;
		return (name == null ? "" : name) + "|"
			+ (storeType == null ? "" : storeType) + "|"
			+ (host == null ? "" : host) + "|"
			+ (port == null ? "" : port) + "|"
			+ (databaseName == null ? "" : databaseName) + "|"
			+ (dimensions == null ? "" : dimensions) + "|"
			+ raw.length() + ":" + Integer.toHexString(raw.hashCode()) + "|"
			+ note.length() + ":" + Integer.toHexString(note.hashCode()) + "|"
			+ secret.length() + ":" + Integer.toHexString(secret.hashCode()) + "|"
			+ (getId() == null ? "" : getId());
	}

	@JsonIgnore
	public String getSubmittedUrl() {
		return submittedUrl;
	}

	public void setUrl(String url) {
		this.submittedUrl = url;
		if (url == null || url.isBlank()) {
			return;
		}
		String rest = url.trim();
		int scheme = rest.indexOf("://");
		if (rest.startsWith("jdbc:") && scheme >= 0) {
			rest = rest.substring(scheme + 3);
		}
		int slash = rest.indexOf('/');
		String hostPort = slash < 0 ? rest : rest.substring(0, slash);
		String db = slash < 0 ? null : rest.substring(slash + 1).split("\\?")[0];
		// 连接串里的 userinfo（user:pass@主机）要拆出来：账号进 username、口令进加密的 password 列，
		// 绝不能留在 host 明文列里等着被列表回显。此前只按最后一个冒号切端口，user:pass@host 会整段进 host
		int at = hostPort.lastIndexOf('@');
		if (at >= 0) {
			String userinfo = hostPort.substring(0, at);
			hostPort = hostPort.substring(at + 1);
			int userColon = userinfo.indexOf(':');
			String user = percentDecode(userColon < 0 ? userinfo : userinfo.substring(0, userColon));
			if ((username == null || username.isBlank()) && !user.isBlank()) {
				username = user;
			}
			if (userColon >= 0 && (password == null || password.isBlank())) {
				String pass = percentDecode(userinfo.substring(userColon + 1));
				if (!pass.isEmpty()) {
					password = pass;
				}
			}
			// 原始连接串改存脱敏后的重构串（服务层会拿它再解析一次）：scheme + 主机端口 + 路径，不带 userinfo
			int schemeEnd = url.indexOf("://");
			String prefix = schemeEnd >= 0 ? url.substring(0, schemeEnd + 3) : "";
			this.submittedUrl = prefix + hostPort + (slash >= 0 ? rest.substring(slash) : "");
		}
		int colon = hostPort.lastIndexOf(':');
		if (colon > 0) {
			this.host = hostPort.substring(0, colon);
			try {
				this.port = Integer.valueOf(hostPort.substring(colon + 1));
			} catch (NumberFormatException ignored) {
				this.host = hostPort;
			}
		} else {
			this.host = hostPort;
		}
		if (db != null && !db.isBlank()) {
			this.databaseName = db;
		}
	}

	/** 只解 %XX（userinfo 的规范编码），不把 + 当空格（口令里 + 是 +） */
	private static String percentDecode(String s) {
		StringBuilder out = new StringBuilder(s.length());
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '%' && i + 2 < s.length()) {
				try {
					out.append((char) Integer.parseInt(s.substring(i + 1, i + 3), 16));
					i += 2;
					continue;
				} catch (NumberFormatException ignored) {
					// 按原字符带出
				}
			}
			out.append(c);
		}
		return out.toString();
	}
}
