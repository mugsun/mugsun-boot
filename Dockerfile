# syntax=docker/dockerfile:1@sha256:4edf897a3ffa55b89f906fc8cc78afdb3f1834cc9c7083565e611a8a7d5fe99e
# ============================================================
# Mugsun 后端一体化镜像（多阶段构建）
#
# 构建上下文是本仓库的上一级目录，本仓库的目录名要是 mugsun-boot。在本仓库执行：
#   docker build -f Dockerfile -t mugsun/boot:latest ..
# 这个约定不能改：mugsun-pc 的 docker/compose.pc.yml 就是拿上一级目录当上下文来构建本镜像的，
# 它的 CI 还固定着本仓库的一个旧提交，两边要用同一种上下文。要改得先改那边。
# mugsun-core 用 Maven Central 上的发布版（版本见根 pom 的 mugsun.version），不用把 core 仓库放在旁边。
# 日常开发先起基础设施：在本仓库执行 `docker compose up -d`（Postgres + Redis）。
# 应用本体默认在宿主机 `mvn spring-boot:run` / `java -jar`，以便加载 config/application-local.yml。
# ============================================================

# ---------- 阶段 1：源码构建 ----------
# 基础镜像固定 digest（多架构 index；升级时同步更新 tag 与 digest）；构建阶段在宿主机架构原生编译平台无关 JAR
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320 AS build
WORKDIR /build

# mugsun-core 1.0.0 由 Maven Central / 本地 .m2 缓存直接解析，无需同级 mugsun-core/ 源码上下文

# 默认带 -Pfull,kingbase,dameng,mysql 构建（显式 -P 会关掉默认激活的 full，所以 full 要写上）：
# 镜像内置 PG / 人大金仓 / 达梦 / openGauss / MySQL JDBC 驱动；Oracle 23 与 SQL Server 2022 驱动体积较大，
# 为控制基础镜像大小默认不打入，需要时传 --build-arg MUGSUN_DB_PROFILES="full,kingbase,dameng,mysql,oracle,sqlserver"。
ARG MUGSUN_DB_PROFILES="full,kingbase,dameng,mysql"
# 只拷构建要用的根 pom 和五个模块（和 docker/full/boot.Dockerfile 一样），.git、文档、脚本不进构建层
ARG MAVEN_MIRROR_URL=
COPY mugsun-boot/pom.xml ./
COPY mugsun-boot/mugsun-boot-core/ mugsun-boot-core/
COPY mugsun-boot/mugsun-boot-gis/ mugsun-boot-gis/
COPY mugsun-boot/mugsun-boot-track/ mugsun-boot-track/
COPY mugsun-boot/mugsun-boot-ai/ mugsun-boot-ai/
COPY mugsun-boot/mugsun-boot-server/ mugsun-boot-server/
RUN --mount=type=cache,target=/root/.m2 \
    set -e; \
    MVN_SETTINGS=""; \
    if [ -n "${MAVEN_MIRROR_URL}" ]; then \
        printf '<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0"><mirrors><mirror><id>cn-mirror</id><mirrorOf>central</mirrorOf><url>%s</url></mirror></mirrors></settings>\n' "${MAVEN_MIRROR_URL}" > /tmp/mugsun-settings.xml; \
        MVN_SETTINGS="-s /tmp/mugsun-settings.xml"; \
    fi; \
    mvn -B -q ${MVN_SETTINGS} -P"${MUGSUN_DB_PROFILES}" -pl mugsun-boot-server -am package -DskipTests; \
    rm -f /tmp/mugsun-settings.xml

# ---------- 阶段 2：精简运行时（非 root） ----------
FROM eclipse-temurin:21-jre-jammy@sha256:f04fb34e053148344e83317976114ec3f37e4b830ec8bdab5a2fe3cecd7d010b

LABEL org.opencontainers.image.title="mugsun-boot" \
      org.opencontainers.image.description="Mugsun 快速开发平台后端" \
      org.opencontainers.image.source="https://github.com/mugsun/mugsun-boot" \
      org.opencontainers.image.licenses="MIT"

# 固定 uid/gid 10001：与 deploy/k8s/helm/mugsun-boot/values.yaml 安全上下文保持一致
RUN groupadd -r -g 10001 mugsun && useradd -r -u 10001 -g mugsun -d /app mugsun \
    && mkdir -p /app/logs /var/lib/mugsun/files \
    && chown -R mugsun:mugsun /app /var/lib/mugsun

COPY --from=build --chown=mugsun:mugsun /build/mugsun-boot-server/target/mugsun-boot.jar /app/app.jar

USER mugsun
WORKDIR /app

# 容器内内存按 cgroup 配额自适应；JAVA_OPTS 可在 compose / k8s 覆盖追加
# 时区默认东八区：库里的时间列不带时区，按 JVM 的时区写入、页面原样显示，留在 UTC 时页面上的时间会比本地慢 8 小时。
# 部署在别的时区用 -e TZ=<IANA 名称> 覆盖（docker-compose.full.yml 里对应 MUGSUN_TZ）
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -Djava.security.egd=file:/dev/./urandom" \
    SPRING_PROFILES_ACTIVE=prod \
    TZ=Asia/Shanghai

EXPOSE 8080

HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=30 \
    CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET /actuator/health/liveness HTTP/1.0\\r\\nHost: 127.0.0.1\\r\\n\\r\\n' >&3 && head -n 1 <&3 | grep -q ' 200 '"]

# exec 保证 java 为 PID 1，SIGTERM 直达，配合 server.shutdown=graceful 优雅停机
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
