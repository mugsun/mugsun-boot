package com.mugsun.boot.common.crypto;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * SM4-GCM 认证加密 TypeHandler：入库强制采用带随机 12B IV 与 128-bit 认证标签的 SM4-GCM 密文
 * （{@code gcm:...}），彻底消除 SM4-ECB 确定性密文模式泄漏；查询侧透明解密 SM4-GCM、历史 SM4-ECB 及历史明文。
 */
@MappedTypes(String.class)
public class Sm4GcmTypeHandler extends BaseTypeHandler<String> {

	@Override
	public void setNonNullParameter(PreparedStatement ps, int i, String parameter, JdbcType jdbcType) throws SQLException {
		ps.setString(i, Sm4Util.encryptGcm(parameter));
	}

	@Override
	public String getNullableResult(ResultSet rs, String columnName) throws SQLException {
		return Sm4Util.decrypt(rs.getString(columnName));
	}

	@Override
	public String getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
		return Sm4Util.decrypt(rs.getString(columnIndex));
	}

	@Override
	public String getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
		return Sm4Util.decrypt(cs.getString(columnIndex));
	}
}
