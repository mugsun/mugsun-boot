package com.mugsun.boot.datascope;

import com.mugsun.boot.common.constant.DataScopeConstants;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 数据权限规则未加载态（架构第 6 项）：规则索引还没成功加载过时，引擎拒绝放行
 * （注入 1 = 0），即便当前用户范围是「全部」——天花板规则还没装进来，不能当作不受控。
 * 真的加载过（哪怕启用规则为空）后恢复原语义：全部范围不注入。
 */
class DataScopeEngineLoadedTest {

	private final DataScopeEngine engine = new DataScopeEngine(List.of());

	@AfterEach
	void restore() {
		DataScopeContext.clear();
		// 回到已加载基线，避免未加载态污染同 JVM 其它用例
		DataScopeRuleIndex.replace(List.of());
	}

	private static void setLoaded(boolean loaded) throws Exception {
		Field f = DataScopeRuleIndex.class.getDeclaredField("loaded");
		f.setAccessible(true);
		f.setBoolean(null, loaded);
	}

	private String sqlAfterApply() {
		QueryWrapper query = new QueryWrapper().select().from("sys_user");
		engine.apply(query, "sys_user");
		return query.toSQL().replace("`", "").replace("\"", "");
	}

	@Test
	void deniesEverythingWhileRulesNotLoadedEvenForAllScope() throws Exception {
		setLoaded(false);
		DataScopeContext.activate(new DataScopeContext.Ctx(
			1L, 2L, Set.of(DataScopeConstants.ALL), List.of(), List.of(), List.of()));
		assertThat(sqlAfterApply()).contains("1 = 0");
	}

	@Test
	void loadedEmptyRulesKeepAllScopeUnrestricted() throws Exception {
		DataScopeRuleIndex.replace(List.of());
		DataScopeContext.activate(new DataScopeContext.Ctx(
			1L, 2L, Set.of(DataScopeConstants.ALL), List.of(), List.of(), List.of()));
		assertThat(sqlAfterApply()).doesNotContain("1 = 0");
	}
}
