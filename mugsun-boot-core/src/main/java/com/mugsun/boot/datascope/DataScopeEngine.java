package com.mugsun.boot.datascope;

import com.mugsun.boot.common.constant.DataScopeConstants;
import com.mybatisflex.core.query.QueryCondition;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.query.RawQueryCondition;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 数据权限引擎：对受控表按当前用户<b>全部角色数据范围求 OR 并集</b>注入 QueryWrapper。
 * 由 {@link MugsunDataScopeDialect} 在 SQL 生成期调用（纯拼条件、不查库）。
 * <p>fail-closed：生效于受控表但解析不出任何范围条件时注入 {@code 1 = 0}（拒绝，绝不返全量）。
 * 任一角色为「全部」范围则不注入（不限）。
 */
@Component
public class DataScopeEngine {

	private final Map<Integer, DataPermissionRule> rules;

	public DataScopeEngine(List<DataPermissionRule> ruleList) {
		this.rules = ruleList.stream().collect(Collectors.toMap(DataPermissionRule::scope, r -> r));
	}

	/** 对查询的某张表按数据权限注入条件（仅受控表 + 生效状态才处理） */
	public void apply(QueryWrapper query, String tableName) {
		if (!DataScopeContext.isActive()) {
			return;
		}
		if (!DataScopeRuleIndex.isLoaded()) {
			// 规则快照还没加载成功（启动期系统服务不可达）：受控表清单本身也还没注册，
			// 按未就绪拒绝而不是当作不受控表放行（架构第 6 项）
			query.and(new RawQueryCondition("1 = 0"));
			return;
		}
		DataScopeRuleIndex.Hit hit = DataScopeRuleIndex.find(tableName);
		DataScopeTables.Columns cols = DataScopeTables.columns(tableName, hit);
		if (cols == null) {
			return;
		}
		DataScopeContext.Ctx ctx = DataScopeContext.current();
		if (ctx == null || ctx.scopes() == null || ctx.scopes().isEmpty()) {
			// 受控表 + 生效 + 无任何范围 → fail-closed
			query.and(new RawQueryCondition("1 = 0"));
			return;
		}
		ctx = narrow(ctx, hit);
		if (ctx.scopes().contains(DataScopeConstants.ALL)) {
			// 任一角色「全部」→ OR 并集即全部，不注入
			return;
		}
		QueryCondition combined = null;
		for (Integer scope : ctx.scopes()) {
			DataPermissionRule rule = rules.get(scope);
			if (rule == null) {
				continue;
			}
			QueryCondition cond = rule.build(ctx, cols);
			if (cond == null) {
				continue;
			}
			// QueryCondition.or 自动加 Brackets 分组，qw.and(chain) 生成 AND (c1 OR c2 ...)，OR 优先级安全
			combined = (combined == null) ? cond : combined.or(cond);
		}
		if (combined == null) {
			query.and(new RawQueryCondition("1 = 0"));
		} else {
			query.and(combined);
		}
	}

	/**
	 * 启用中的规则比角色更严时，只保留规则范围，避免角色上的「全部」把受控表重新放开。
	 * 规则不比角色更严时保持角色范围，不会把可见数据放大。
	 */
	private static DataScopeContext.Ctx narrow(DataScopeContext.Ctx ctx, DataScopeRuleIndex.Hit hit) {
		Set<Integer> narrowed = narrow(ctx.scopes(), hit == null ? DataScopeConstants.ALL : hit.scopeType());
		if (narrowed.equals(ctx.scopes())) {
			return ctx;
		}
		return new DataScopeContext.Ctx(ctx.userId(), ctx.deptId(), narrowed,
			ctx.customDeptIds(), ctx.subtreeDeptIds(), ctx.customSqls());
	}

	/** 与权限透视共用，空集仍拒绝访问，不能借表规则取得新权限。 */
	public static Set<Integer> narrow(Set<Integer> scopes, int configuredScope) {
		int ceiling = DataScopeRuleIndex.rank(configuredScope);
		return scopes.stream().anyMatch(scope -> DataScopeRuleIndex.rank(scope) < ceiling)
			? Set.of(configuredScope) : scopes;
	}
}
