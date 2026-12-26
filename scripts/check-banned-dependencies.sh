#!/usr/bin/env bash
# 依赖守卫负向探针：证明根 pom 的 maven-enforcer bannedDependencies 规则会拦下 MCP SDK 与放行清单以外的 Spring AI 包，
# 放行的四个基础包（模型接口、对话客户端，和它们带的两个公共包）能通过。
# 在 target/enforcer-probe/ 下生成几个继承根 pom 的探针工程，各自只加一个依赖，跑 validate：
#   - 对照组（无禁用依赖）必须通过，证明探针本身能构建；
#   - 放行的对话客户端（它会带进另外三个放行的包）必须通过；
#   - 清单以外的 Spring AI 包必须失败，且输出包含规则提示语：模型接入包、自动装配包、MCP Server starter；
#   - 直接依赖 io.modelcontextprotocol.sdk 失败；只引入 MCP SDK 的 json 子包也失败（组名通配）；
#   - 纯传递依赖：包装模块设 enforcer.skip 并依赖 mcp-json，使用方模块只依赖包装模块，使用方的构建必须失败。
# 探针工程生成在 target/ 下，不进仓库，也不在 NoEnforcerSkipGuardTest 扫描范围内。
# 额外的 Maven 参数原样传下去，例如：scripts/check-banned-dependencies.sh -s .empty-settings.xml -Dmaven.repo.local=$PWD/.m2repo
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PROBE_ROOT="$ROOT/target/enforcer-probe"
MVN="${MVN:-mvn}"
PARENT_GROUP="$(sed -n 's:^\t<groupId>\(.*\)</groupId>:\1:p' "$ROOT/pom.xml" | head -1)"
PARENT_ARTIFACT="$(sed -n 's:^\t<artifactId>\(.*\)</artifactId>:\1:p' "$ROOT/pom.xml" | head -1)"
PARENT_VERSION="$(sed -n 's:^\t<version>\(.*\)</version>:\1:p' "$ROOT/pom.xml" | head -1)"
MARKER="SPRING-AI-GUARD"
failures=0

probe() {
	local name="$1" expect="$2" deps="$3"
	shift 3
	local dir="$PROBE_ROOT/$name"
	rm -rf "$dir" && mkdir -p "$dir"
	cat > "$dir/pom.xml" <<POM
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
	<modelVersion>4.0.0</modelVersion>
	<parent>
		<groupId>$PARENT_GROUP</groupId>
		<artifactId>$PARENT_ARTIFACT</artifactId>
		<version>$PARENT_VERSION</version>
		<relativePath>../../../pom.xml</relativePath>
	</parent>
	<artifactId>enforcer-probe-$name</artifactId>
	<packaging>jar</packaging>
	<dependencies>$deps
	</dependencies>
</project>
POM
	local log="$dir/build.log"
	"$MVN" -B -ntp -f "$dir/pom.xml" "$@" validate > "$log" 2>&1
	local code=$?
	if [ "$expect" = pass ]; then
		if [ $code -eq 0 ]; then
			echo "OK   ${name}：通过"
		else
			echo "FAIL ${name}：应通过，实际退出码 ${code}"; tail -40 "$log"; failures=$((failures + 1))
		fi
	else
		if [ $code -ne 0 ] && grep -q "${PROBE_MARKER:-$MARKER}" "$log"; then
			echo "OK   ${name}：被拦下"; grep -E "banned|Found Banned|$MARKER" "$log" | grep -v "^\[INFO\]" | head -4 | sed 's/^/       /'
		else
			echo "FAIL ${name}：应被 bannedDependencies 拦下（退出码 ${code}）"; tail -40 "$log"; failures=$((failures + 1))
		fi
	fi
}

dep() { printf '\n\t\t<dependency><groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version>%s</dependency>' "$1" "$2" "$3" "${4:-}"; }

# 纯传递依赖探针。target/enforcer-probe/transitive/ 是一个小 reactor：
#   wrapper（packaging=pom，用 pom 属性关掉自己的 enforcer，依赖 mcp-json）→ 自身通过；
#   user（只依赖 wrapper，不直接声明任何禁用依赖）→ 必须因传递进来的 mcp-json 失败。
probe_transitive() {
	local dir="$PROBE_ROOT/transitive"
	rm -rf "$dir" && mkdir -p "$dir/wrapper" "$dir/user"
	local parent="<parent><groupId>$PARENT_GROUP</groupId><artifactId>$PARENT_ARTIFACT</artifactId><version>$PARENT_VERSION</version><relativePath>RELPATH</relativePath></parent>"
	cat > "$dir/pom.xml" <<POM
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
	<modelVersion>4.0.0</modelVersion>
	${parent//RELPATH/../../../pom.xml}
	<artifactId>enforcer-probe-transitive</artifactId>
	<name>enforcer-probe-transitive</name>
	<packaging>pom</packaging>
	<modules>
		<module>wrapper</module>
		<module>user</module>
	</modules>
</project>
POM
	# 包装模块 pom 里关掉 enforcer 的那个属性行是探针要模拟的「包装模块绕过」，只写进 target/ 下的临时工程；
	# NoEnforcerSkipGuardTest 对本文件只豁免这一行（整行精确匹配、恰好一次），别处再出现仍会失败。
	cat > "$dir/wrapper/pom.xml" <<POM
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
	<modelVersion>4.0.0</modelVersion>
	${parent//RELPATH/../../../../pom.xml}
	<artifactId>enforcer-probe-transitive-wrapper</artifactId>
	<name>enforcer-probe-transitive-wrapper</name>
	<packaging>pom</packaging>
	<properties>
		<enforcer.skip>true</enforcer.skip>
	</properties>
	<dependencies>$(dep io.modelcontextprotocol.sdk mcp-json 0.17.0)
	</dependencies>
</project>
POM
	cat > "$dir/user/pom.xml" <<POM
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
	<modelVersion>4.0.0</modelVersion>
	${parent//RELPATH/../../../../pom.xml}
	<artifactId>enforcer-probe-transitive-user</artifactId>
	<name>enforcer-probe-transitive-user</name>
	<packaging>jar</packaging>
	<dependencies>$(dep "$PARENT_GROUP" enforcer-probe-transitive-wrapper "$PARENT_VERSION" '<type>pom</type>')
	</dependencies>
</project>
POM
	local log="$dir/build.log"
	"$MVN" -B -ntp -f "$dir/pom.xml" "$@" validate > "$log" 2>&1
	local code=$?
	# reactor 汇总行按 <name> 显示（父 pom 的 name 会被继承，所以每个探针都显式写了 name）：包装模块 SUCCESS（它跳过了 enforcer），使用方模块 FAILURE（被传递依赖拦下）
	if [ $code -ne 0 ] && grep -q "$MARKER" "$log" \
		&& grep -Eq "enforcer-probe-transitive-wrapper .*SUCCESS" "$log" \
		&& grep -Eq "enforcer-probe-transitive-user .*FAILURE" "$log" \
		&& grep -q "io.modelcontextprotocol.sdk:mcp-json" "$log"; then
		echo "OK   transitive-via-wrapper：包装模块跳过 enforcer 仍通过，使用方模块因传递依赖 mcp-json 被拦下"
		grep -E "enforcer-probe-transitive-(wrapper|user) " "$log" | sed 's/^/       /'
	else
		echo "FAIL transitive-via-wrapper：使用方模块应因传递依赖被拦下（退出码 ${code}）"; tail -60 "$log"; failures=$((failures + 1))
	fi
}

shift_args=("$@")
probe control pass "" "${shift_args[@]}"
# Spring AI 的版本取根 pom 的 spring-ai.version（探针继承根 pom，这里原样写进去由 Maven 取值）
SPRING_AI='${spring-ai.version}'
NO_TRANSITIVE='<exclusions><exclusion><groupId>*</groupId><artifactId>*</artifactId></exclusion></exclusions>'
probe spring-ai-allowed pass "$(dep org.springframework.ai spring-ai-client-chat "$SPRING_AI")" "${shift_args[@]}"
probe spring-ai-openai fail "$(dep org.springframework.ai spring-ai-openai "$SPRING_AI" "$NO_TRANSITIVE")" "${shift_args[@]}"
probe spring-ai-autoconfigure fail "$(dep org.springframework.ai spring-ai-autoconfigure-model-chat-client "$SPRING_AI" "$NO_TRANSITIVE")" "${shift_args[@]}"
probe spring-ai-mcp-server-starter fail "$(dep org.springframework.ai spring-ai-starter-mcp-server-webmvc "$SPRING_AI")" "${shift_args[@]}"
probe mcp-sdk fail "$(dep io.modelcontextprotocol.sdk mcp 0.17.0)" "${shift_args[@]}"
probe mcp-json-only fail "$(dep io.modelcontextprotocol.sdk mcp-json 0.17.0)" "${shift_args[@]}"
probe_transitive "${shift_args[@]}"
# 冻结 starter 探针：两个 starter 直接引入都必须被 freeze 执行拦下（负向证据）
FREEZE_MARKER="FROZEN-STARTERS"
PROBE_MARKER="$FREEZE_MARKER" probe starter-xss-frozen fail "$(dep com.mugsun mugsun-starter-xss '${mugsun.version}')" "${shift_args[@]}"
PROBE_MARKER="$FREEZE_MARKER" probe starter-holidays-frozen fail "$(dep com.mugsun mugsun-starter-holidays '${mugsun.version}')" "${shift_args[@]}"
# Jackson 3 单管道探针：重新引入 spring-boot-jackson2 必须被 ban-jackson2-autoconfigure 拦下
PROBE_MARKER="JACKSON3-ONLY" probe spring-boot-jackson2-banned fail "$(dep org.springframework.boot spring-boot-jackson2 '4.1.3')" "${shift_args[@]}"

if [ $failures -ne 0 ]; then
	echo "bannedDependencies 规则验证失败：${failures} 项"
	exit 1
fi
echo "bannedDependencies 规则验证通过"
