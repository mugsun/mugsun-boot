package com.mugsun.boot.datascope;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.datascope.spi.DataScopeLookupPort;
import com.mugsun.boot.datascope.spi.UserDataScope;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * 数据权限切面：在标注 {@link DataScope} 的方法上，<b>先</b>（旁路、不受任何外层数据权限影响）解析当前用户全部角色的
 * 数据范围与关联部门/子树/自定义SQL，存入 {@link DataScopeContext} 并激活；方法内的受控表查询由
 * {@link MugsunDataScopeDialect} 自动注入 OR 并集条件，无需手工 apply。方法结束恢复外层上下文（可嵌套）。
 */
@Aspect
@Component
public class DataScopeAspect {

	private final DataScopeLookupPort lookupPort;

	public DataScopeAspect(DataScopeLookupPort lookupPort) {
		this.lookupPort = lookupPort;
	}

	@Around("within(com.mugsun..*) && @annotation(com.mugsun.boot.datascope.DataScope)")
	public Object around(ProceedingJoinPoint joinPoint) throws Throwable {
		DataScopeContext.Ctx prev = DataScopeContext.current();
		// 解析走旁路：不被外层激活或本身受控表误伤
		DataScopeContext.Ctx ctx = DataScopeContext.without(this::resolve);
		DataScopeContext.activate(ctx);
		try {
			return joinPoint.proceed();
		} finally {
			if (prev != null) {
				DataScopeContext.activate(prev);
			} else {
				DataScopeContext.clear();
			}
		}
	}

	/** 预解析当前用户全部角色数据范围（fail-closed：未登录/无角色 → 空范围，方言处拒绝返全量） */
	private DataScopeContext.Ctx resolve() {
		if (!StpUtil.isLogin()) {
			return new DataScopeContext.Ctx(null, null, Set.of(), List.of(), List.of(), List.of());
		}
		Long userId = StpUtil.getLoginIdAsLong();
		UserDataScope scope = lookupPort.resolveUserScope(userId);
		if (scope == null) {
			return new DataScopeContext.Ctx(userId, null, Set.of(), List.of(), List.of(), List.of());
		}
		return new DataScopeContext.Ctx(
			scope.userId() != null ? scope.userId() : userId,
			scope.deptId(),
			scope.scopes() == null ? Set.of() : scope.scopes(),
			scope.customDeptIds() == null ? List.of() : scope.customDeptIds(),
			scope.subtreeDeptIds() == null ? List.of() : scope.subtreeDeptIds(),
			scope.customSqls() == null ? List.of() : scope.customSqls()
		);
	}
}
