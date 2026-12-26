package com.mugsun.boot.online;

import com.mugsun.boot.gen.entity.GenTable;
import com.mugsun.boot.gen.mapper.GenColumnMapper;
import com.mugsun.boot.gen.mapper.GenTableMapper;
import com.mugsun.core.tool.exception.ForbiddenException;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * 在线表单运行时保护表与无 tenant_id 共享表 fail-closed 单元测试。
 */
class OnlineServiceGuardTest {

	@Test
	void gisAndGenConfigTablesAreRejectedByOnlineRuntime() {
		GenTableMapper tableMapper = Mockito.mock(GenTableMapper.class);
		GenColumnMapper columnMapper = Mockito.mock(GenColumnMapper.class);
		DataSource dataSource = Mockito.mock(DataSource.class);
		OnlineService service = new OnlineService(tableMapper, columnMapper, dataSource);

		GenTable gis = new GenTable();
		gis.setId(1L);
		gis.setTableName("gis_map_provider");
		when(tableMapper.selectOneById(1L)).thenReturn(gis);
		assertThatThrownBy(() -> service.meta(1L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("平台系统表不能当作在线表单");

		GenTable genConfig = new GenTable();
		genConfig.setId(2L);
		genConfig.setTableName("gen_config");
		when(tableMapper.selectOneById(2L)).thenReturn(genConfig);
		assertThatThrownBy(() -> service.meta(2L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("元数据表不能当作在线表单");
	}

	@Test
	void nonTenantTableIsForbiddenForNonPlatformSuperAdmin() throws Exception {
		GenTableMapper tableMapper = Mockito.mock(GenTableMapper.class);
		GenColumnMapper columnMapper = Mockito.mock(GenColumnMapper.class);
		DataSource dataSource = Mockito.mock(DataSource.class);
		Connection conn = Mockito.mock(Connection.class);
		DatabaseMetaData meta = Mockito.mock(DatabaseMetaData.class);
		ResultSet rs = Mockito.mock(ResultSet.class);

		GenTable demo = new GenTable();
		demo.setId(3L);
		demo.setTableName("gen_category");
		when(tableMapper.selectOneById(3L)).thenReturn(demo);
		when(columnMapper.selectListByQuery(any())).thenReturn(List.of());
		when(dataSource.getConnection()).thenReturn(conn);
		when(conn.getMetaData()).thenReturn(meta);
		when(meta.getColumns(any(), any(), eq("gen_category"), any())).thenReturn(rs);
		when(rs.next()).thenReturn(true, true, false);
		when(rs.getString("COLUMN_NAME")).thenReturn("id", "name");

		OnlineService service = new OnlineService(tableMapper, columnMapper, dataSource);
		// 未持有平台超管身份（Sa-Token 无上下文时 TenantContext.isPlatformSuperAdmin() 为 false）
		assertThatThrownBy(() -> service.page(3L, 1, 10, Map.of()))
			.isInstanceOf(ForbiddenException.class)
			.hasMessageContaining("无租户隔离列的共享表");
	}
}
