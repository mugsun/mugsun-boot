package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.entity.AiQuota;
import com.mugsun.boot.ai.entity.AiVectorStore;
import com.mugsun.boot.ai.mapper.AiQuotaMapper;
import com.mugsun.boot.ai.mapper.AiVectorStoreMapper;
import com.mugsun.boot.ai.support.AiIds;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

class AiVectorStoreAndQuotaFixTest {

	@Test
	void builtinPgvectorTestsPrimaryDataSourceWhenNoCredentialsConfigured() throws Exception {
		AiModuleService moduleService = Mockito.mock(AiModuleService.class);
		AiVectorStoreMapper mapper = Mockito.mock(AiVectorStoreMapper.class);
		DataSource dataSource = Mockito.mock(DataSource.class);
		Connection conn = Mockito.mock(Connection.class);
		Mockito.when(dataSource.getConnection()).thenReturn(conn);
		Mockito.when(conn.isValid(3)).thenReturn(true);

		AiVectorStore builtin = new AiVectorStore();
		builtin.setId(1L);
		builtin.setStoreType("pgvector");
		builtin.setHost("localhost");
		builtin.setPort(5432);
		builtin.setDatabaseName("mugsun");
		builtin.setBuiltinFlag(AiConstants.FLAG_YES);
		Mockito.when(mapper.selectOneById(1L)).thenReturn(builtin);

		AiVectorStoreBizService service = new AiVectorStoreBizService(moduleService, mapper, dataSource);
		Map<String, Object> result = service.test(1L);

		assertEquals(Boolean.TRUE, result.get("ok"));
		Mockito.verify(dataSource).getConnection();
		Mockito.verify(conn).isValid(3);
		Mockito.verify(conn).close();
	}

	@Test
	void removeRejectsOver200IdsAndEscapeLikeEscapesWildcards() {
		AiVectorStoreBizService service = new AiVectorStoreBizService(
			Mockito.mock(AiModuleService.class), Mockito.mock(AiVectorStoreMapper.class));
		List<Long> ids = LongStream.rangeClosed(1, 201).boxed().toList();
		ServiceException ex = assertThrows(ServiceException.class, () -> service.remove(ids));
		assertTrue(ex.getMessage().contains("200"));
		assertEquals("a\\%b\\_c\\\\d", AiIds.escapeLike("a%b_c\\d"));
	}

	@Test
	void quotaPersistsWarnRatioAndNormalizesWarnOnly() {
		AiModuleService moduleService = Mockito.mock(AiModuleService.class);
		AiQuotaMapper mapper = Mockito.mock(AiQuotaMapper.class);
		AiQuotaBizService service = new AiQuotaBizService(moduleService, mapper,
			Mockito.mock(com.mugsun.boot.ai.mapper.AiQuotaReservationMapper.class));

		AiQuota createBody = new AiQuota();
		createBody.setTokenLimit(50000L);
		createBody.setWarnPercent(85);
		createBody.setOverAction("warn_only");
		AiQuota created = service.submit(createBody);
		assertEquals(85, created.getWarnRatio());
		assertEquals("warn", created.getOverAction());

		AiQuota existing = new AiQuota();
		existing.setId(9L);
		existing.setUsedTokens(7L);
		existing.setUsedAmount(java.math.BigDecimal.ONE);
		existing.setWarnRatio(80);
		existing.setOverAction("reject");
		Mockito.when(mapper.selectOneById(9L)).thenReturn(existing);

		AiQuota updateBody = new AiQuota();
		updateBody.setId(9L);
		updateBody.setTokenLimit(60000L);
		updateBody.setWarnPercent(92);
		updateBody.setOverAction("warn_only");
		service.submit(updateBody);

		ArgumentCaptor<AiQuota> captor = ArgumentCaptor.forClass(AiQuota.class);
		Mockito.verify(mapper).update(captor.capture());
		org.junit.jupiter.api.Assertions.assertNull(captor.getValue().getUsedTokens());
		org.junit.jupiter.api.Assertions.assertNull(captor.getValue().getUsedAmount());
		assertEquals(92, captor.getValue().getWarnRatio());
		assertEquals("warn", captor.getValue().getOverAction());

		AiQuota invalid = new AiQuota();
		invalid.setWarnPercent(101);
		assertThrows(ServiceException.class, () -> service.submit(invalid));
	}
}
