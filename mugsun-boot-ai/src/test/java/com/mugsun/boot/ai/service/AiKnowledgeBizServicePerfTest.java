package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.entity.AiKnowledge;
import com.mugsun.boot.ai.entity.AiKnowledgeAsset;
import com.mugsun.boot.ai.mapper.AiKnowledgeAssetMapper;
import com.mugsun.boot.ai.mapper.AiKnowledgeMapper;
import com.mugsun.boot.ai.mapper.AiKnowledgeSegmentMapper;
import com.mugsun.boot.ai.support.AiDocumentTextExtractor;
import com.mugsun.boot.ai.support.AiKbProperties;
import com.mugsun.boot.ai.support.AiKbVectorStore;
import com.mugsun.boot.ai.support.AiLlmClient;
import com.mugsun.boot.ai.support.AiOutboundProperties;
import com.mugsun.boot.ai.support.OutboundWebClientFactory;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.row.Row;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AiKnowledgeBizService DBA 性能根治 TDD 单测：
 * 1. {@link AiKnowledgeBizService#page} 用两次 GROUP BY 批量聚合消灭循环内 2N 次 COUNT(*)；
 * 2. {@link AiKnowledgeBizService#assets(Long)} 列表投影剥离 {@code content_text} 大字段。
 */
class AiKnowledgeBizServicePerfTest {

	private AiKnowledgeBizService newService(AiKnowledgeMapper kbMapper,
											 AiKnowledgeAssetMapper assetMapper,
											 AiKnowledgeSegmentMapper segMapper) {
		return new AiKnowledgeBizService(
			mock(AiModuleService.class),
			kbMapper, assetMapper, segMapper,
			mock(AiModelBizService.class),
			mock(AiLlmClient.class),
			mock(AiKbVectorStore.class),
			mock(WebClient.Builder.class),
			mock(AiOutboundProperties.class),
			mock(OutboundWebClientFactory.class),
			mock(AiDocumentTextExtractor.class),
			mock(AiKbProperties.class)
		);
	}

	@Test
	@DisplayName("page() 用两次 GROUP BY 批量聚合填充 docCount/segmentCount，0 次循环内 selectCountByQuery")
	void pageUsesBatchGroupByInsteadOf2NCountQueries() {
		AiKnowledgeMapper kbMapper = mock(AiKnowledgeMapper.class);
		AiKnowledgeAssetMapper assetMapper = mock(AiKnowledgeAssetMapper.class);
		AiKnowledgeSegmentMapper segMapper = mock(AiKnowledgeSegmentMapper.class);

		AiKnowledge kb1 = new AiKnowledge();
		kb1.setId(101L);
		AiKnowledge kb2 = new AiKnowledge();
		kb2.setId(102L);
		AiKnowledge kb3 = new AiKnowledge();
		kb3.setId(103L);
		when(kbMapper.paginate(anyLong(), anyLong(), any(QueryWrapper.class)))
			.thenReturn(new Page<>(List.of(kb1, kb2, kb3), 1, 10, 3));

		Row a1 = new Row();
		a1.set("knowledge_id", 101L);
		a1.set("cnt", 4L);
		Row a2 = new Row();
		a2.set("knowledge_id", 102L);
		a2.set("cnt", 7L);
		when(assetMapper.selectRowsByQuery(any(QueryWrapper.class))).thenReturn(List.of(a1, a2));

		Row s1 = new Row();
		s1.set("knowledge_id", 101L);
		s1.set("cnt", 42L);
		when(segMapper.selectRowsByQuery(any(QueryWrapper.class))).thenReturn(List.of(s1));

		AiKnowledgeBizService service = newService(kbMapper, assetMapper, segMapper);
		Page<AiKnowledge> page = service.page(1, 10, null);

		verify(assetMapper, never()).selectCountByQuery(any());
		verify(segMapper, never()).selectCountByQuery(any());
		ArgumentCaptor<QueryWrapper> assetQ = ArgumentCaptor.forClass(QueryWrapper.class);
		ArgumentCaptor<QueryWrapper> segQ = ArgumentCaptor.forClass(QueryWrapper.class);
		verify(assetMapper, times(1)).selectRowsByQuery(assetQ.capture());
		verify(segMapper, times(1)).selectRowsByQuery(segQ.capture());
		assertThat(assetQ.getValue().toSQL().toUpperCase()).contains("GROUP BY").contains("KNOWLEDGE_ID");
		assertThat(segQ.getValue().toSQL().toUpperCase()).contains("GROUP BY").contains("KNOWLEDGE_ID");

		assertThat(page.getRecords().get(0).getDocCount()).isEqualTo(4);
		assertThat(page.getRecords().get(0).getSegmentCount()).isEqualTo(42);
		assertThat(page.getRecords().get(1).getDocCount()).isEqualTo(7);
		assertThat(page.getRecords().get(1).getSegmentCount()).isEqualTo(0);
		assertThat(page.getRecords().get(2).getDocCount()).isEqualTo(0);
		assertThat(page.getRecords().get(2).getSegmentCount()).isEqualTo(0);
	}

	@Test
	@DisplayName("assets() 列表查询显式列投影，排除 content_text 大字段")
	void assetsListExcludesContentTextLargeColumn() {
		AiKnowledgeMapper kbMapper = mock(AiKnowledgeMapper.class);
		AiKnowledgeAssetMapper assetMapper = mock(AiKnowledgeAssetMapper.class);
		AiKnowledgeSegmentMapper segMapper = mock(AiKnowledgeSegmentMapper.class);

		AiKnowledge kb = new AiKnowledge();
		kb.setId(201L);
		when(kbMapper.selectOneById(201L)).thenReturn(kb);
		when(assetMapper.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(new AiKnowledgeAsset()));

		AiKnowledgeBizService service = newService(kbMapper, assetMapper, segMapper);
		service.assets(201L);

		ArgumentCaptor<QueryWrapper> captor = ArgumentCaptor.forClass(QueryWrapper.class);
		verify(assetMapper).selectListByQuery(captor.capture());
		String sql = captor.getValue().toSQL().toLowerCase();
		assertThat(sql).contains("file_name").doesNotContain("select *").doesNotContain("content_text");
	}
}
