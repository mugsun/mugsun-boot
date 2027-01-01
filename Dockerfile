# syntax=docker/dockerfile:1@sha256:4edf897a3ffa55b89f906fc8cc78afdb3f1834cc9c7083565e611a8a7d5fe99e
# ============================================================
# Mugsun 后端一体化镜像（多阶段构建：jarmode=tools 分层展开 + JDK 25 AppCDS）
#
# 构建上下文是本仓库的上一级目录，本仓库的目录名要是 mugsun-boot。在本仓库执行：
#   docker build -f Dockerfile -t mugsun/boot:latest ..
# 这个约定不能改：mugsun-pc 的 docker/compose.pc.yml 就是拿上一级目录当上下文来构建本镜像的，
# 它的 CI 还固定着本仓库的一个旧提交，两边要用同一种上下文。要改得先改那边。
# mugsun-core 用 Maven Central 上的发布版（版本见根 pom 的 mugsun.version），不用把 core 仓库放在旁边。
# 日常开发先起基础设施：在本仓库执行 `docker compose up -d`（Postgres + Redis）。
# 应用本体默认在宿主机 `mvn spring-boot:run` / `java -jar`，以便加载 config/application-local.yml。
# ============================================================

# ---------- 阶段 1：源码构建与分层展开 ----------
# 基础镜像固定 digest（多架构 index；升级时同步更新 tag 与 digest）；构建阶段在宿主机架构原生编译平台无关 JAR
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-25@sha256:93b8a14ea2f412782e4e842651273b4d903e35cc496284f178fbbe2d67d00976 AS build
WORKDIR /build

# mugsun-core 2.0.0 由 Maven Central / 本地 .m2 缓存直接解析，无需同级 mugsun-core/ 源码上下文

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
    rm -f /tmp/mugsun-settings.xml; \
    cp /build/mugsun-boot-server/target/mugsun-boot.jar /tmp/app.jar; \
    java -Djarmode=tools -jar /tmp/app.jar extract --layers --destination /build/extracted; \
    rm -f /tmp/app.jar

# ---------- 阶段 2：精简运行时（非 root + 分层缓存 + JDK 25 AppCDS） ----------
FROM eclipse-temurin:25-jre-noble@sha256:e1f573688f5faf6da5726c0edc3a52bfd8b160f512532ba3aa5a37a79d5c9ffb

LABEL org.opencontainers.image.title="mugsun-boot" \
      org.opencontainers.image.description="Mugsun 快速开发平台后端" \
      org.opencontainers.image.source="https://github.com/mugsun/mugsun-boot" \
      org.opencontainers.image.licenses="MIT"

# 固定 uid/gid 10001：与 deploy/k8s/helm/mugsun-boot/values.yaml 安全上下文保持一致
RUN groupadd -r -g 10001 mugsun && useradd -r -u 10001 -g mugsun -d /app mugsun \
    && mkdir -p /app/logs /var/lib/mugsun/files \
    && chown -R mugsun:mugsun /app /var/lib/mugsun

# 按变更频率由低到高复制展开层：三方 lib/ 跨版本稳定复用缓存，应用代码变更仅重建最顶层
COPY --from=build --chown=mugsun:mugsun /build/extracted/dependencies/ /app/
COPY --from=build --chown=mugsun:mugsun /build/extracted/spring-boot-loader/ /app/
COPY --from=build --chown=mugsun:mugsun /build/extracted/snapshot-dependencies/ /app/
COPY --from=build --chown=mugsun:mugsun /build/extracted/application/ /app/

USER mugsun
WORKDIR /app

# 构建期离线生成 JDK 25 AppCDS 共享类归档（不连库/不连 Redis/无外网依赖，固定 <=32G 压缩指针堆兼容任意容器内存，
# 训练期临时随机密钥与日志随同层彻底删除，零敏感残留、干净 exit 0）
RUN set -e; \
    mkdir -p /tmp/cds-home /tmp/cds-logs /tmp/cds-tmp; \
    CDS_TMP_SM4="$(od -An -tx1 -N16 /dev/urandom | tr -d ' \n')"; \
    java -Xms256m -Xmx512m \
         -XX:ArchiveClassesAtExit=/app/app.jsa \
         -Dspring.context.exit=onRefresh \
         -Djava.io.tmpdir=/tmp/cds-tmp \
         -Duser.home=/tmp/cds-home \
         -Dlogging.file.path=/tmp/cds-logs \
         -jar /app/app.jar \
         --spring.profiles.active=dev \
         --spring.main.lazy-initialization=true \
         --liteflow.enable=false \
         --server.port=0 \
         --mugsun.home=/tmp/cds-home \
         --mugsun.crypto.sm4-key="${CDS_TMP_SM4}" \
         --mugsun.crypto.sm4-self-check=false \
         --spring.flyway.enabled=false \
         --mugsun.captcha.store=memory \
         --mugsun.websocket.sender-type=local \
         --mugsun.serial-number.provider=db \
         --mybatis-flex.datasource.primary.url=jdbc:postgresql://127.0.0.1:1/mugsun \
         --mybatis-flex.datasource.primary.connection-timeout=500 \
         --mybatis-flex.datasource.primary.initialization-fail-timeout=-1 \
         --spring.data.redis.host=127.0.0.1 \
         --spring.data.redis.port=1 \
         --spring.data.redis.database=3 \
         --jetcache.remote.default.uri=redis://127.0.0.1:1/3 \
         --powerjob.worker.enabled=false; \
    test -s /app/app.jsa; \
    rm -rf /tmp/cds-home /tmp/cds-logs /tmp/cds-tmp /app/logs/*

# JAVA_CDS_OPTS 与 JAVA_OPTS 分离：外部覆盖 JAVA_OPTS 时仍自动受益于 AppCDS，且绝不吞外部 JAVA_OPTS
# 时区默认东八区：库里的时间列不带时区，按 JVM 的时区写入、页面原样显示，留在 UTC 时页面上的时间会比本地慢 8 小时。
# 部署在别的时区用 -e TZ=<IANA 名称> 覆盖（docker-compose.full.yml 里对应 MUGSUN_TZ）
ENV JAVA_CDS_OPTS="-Xshare:auto -XX:SharedArchiveFile=/app/app.jsa" \
    JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -Djava.security.egd=file:/dev/./urandom" \
    SPRING_PROFILES_ACTIVE=prod \
    TZ=Asia/Shanghai

EXPOSE 8080

HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=30 \
    CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET /actuator/health/liveness HTTP/1.0\\r\\nHost: 127.0.0.1\\r\\n\\r\\n' >&3 && head -n 1 <&3 | grep -q ' 200 '"]

# exec 保证 java 为 PID 1，SIGTERM 直达，配合 server.shutdown=graceful 优雅停机
ENTRYPOINT ["sh", "-c", "exec java $JAVA_CDS_OPTS $JAVA_OPTS -jar /app/app.jar"]
