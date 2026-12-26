package #(servicePkg);

import com.mugsun.boot.common.web.PageBounds;
import #(entityPkg).#(entityName);
import #(entityPkg).#(childEntityName);
import #(mapperPkg).#(mapperName);
import #(mapperPkg).#(childMapperName);
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * #(functionName)主子表级联服务。
 *
 * @author #(author)
 */
@Service
public class #(entityName)Service {

	private final #(mapperName) #(mapperVar);
	private final #(childMapperName) #(childMapperVar);

	public #(entityName)Service(#(mapperName) #(mapperVar), #(childMapperName) #(childMapperVar)) {
		this.#(mapperVar) = #(mapperVar);
		this.#(childMapperVar) = #(childMapperVar);
	}

	/** 详情：主表 + 子表列表 */
	public #(entityName) detail(Long id) {
		#(entityName) #(entityVar) = #(mapperVar).selectOneById(id);
		if (#(entityVar) != null) {
			#(entityVar).set#(subListCap)(#(childMapperVar).selectListByQuery(
				QueryWrapper.create().eq("#(subJoinColumn)", id)));
		}
		return #(entityVar);
	}

	/** 级联保存：存主表 → 子表按归属校验与 id 差异处理（防跨主表改子行，不再「删旧插新」累积软删行） */
	@Transactional(rollbackFor = Exception.class)
	public void save(#(entityName) #(entityVar)) {
		if (#(entityVar).getId() == null) {
			#(entityVar).sanitizeForInsert();
			#(mapperVar).insertSelective(#(entityVar));
		} else {
			#(entityVar).sanitizeForUpdate();
			#(mapperVar).update(#(entityVar));
		}
		Long mainId = #(entityVar).getId();
		java.util.Set<Long> ownedChildIds = #(childMapperVar).selectListByQuery(
			QueryWrapper.create().select("id").eq("#(subJoinColumn)", mainId))
			.stream().map(#(childEntityName)::getId).collect(java.util.stream.Collectors.toSet());
		List<#(childEntityName)> subList = #(entityVar).get#(subListCap)() == null
			? java.util.List.of() : #(entityVar).get#(subListCap)();
		java.util.Set<Long> keepIds = new java.util.HashSet<>();
		for (#(childEntityName) sub : subList) {
			sub.set#(subJoinCap)(mainId);
			if (sub.getId() == null) {
				sub.sanitizeForInsert();
				#(childMapperVar).insertSelective(sub);
			} else {
				if (!ownedChildIds.contains(sub.getId())) {
					throw new ServiceException("子表记录不属于当前主表，请刷新后重试");
				}
				sub.sanitizeForUpdate();
				#(childMapperVar).update(sub);
			}
			// 新插行由 insertSelective 回填雪花 id，与存量行一并纳入保留集，防被下方移除条件误删
			keepIds.add(sub.getId());
		}
		// 被移除的子行逻辑删（is_deleted=1，与平台逻辑删除口径一致）
		QueryWrapper removeQuery = QueryWrapper.create().eq("#(subJoinColumn)", mainId);
		if (!keepIds.isEmpty()) {
			removeQuery.notIn("id", keepIds);
		}
		#(childMapperVar).deleteByQuery(removeQuery);
	}

	/** 级联删除：删子表 → 删主表 */
	@Transactional(rollbackFor = Exception.class)
	public void remove(List<Long> ids) {
		if (ids != null && !ids.isEmpty()) {
			PageBounds.requireBatchLimit(ids);
			#(childMapperVar).deleteByQuery(QueryWrapper.create().in("#(subJoinColumn)", ids));
			#(mapperVar).deleteBatchByIds(ids);
		}
	}
}
