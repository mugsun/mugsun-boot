# syntax=docker/dockerfile:1@sha256:4edf897a3ffa55b89f906fc8cc78afdb3f1834cc9c7083565e611a8a7d5fe99e
# 一条命令起全套用的后端镜像（jarmode=tools 分层展开 + JDK 21 AppCDS）：构建上下文是 mugsun-boot 仓库根目录。
# mugsun-core 用 Maven Central 上的发布版（版本见根 pom 的 mugsun.version），和其他依赖一起下载，不用先在镜像里构建。
# 默认带 -Pfull,kingbase,dameng,mysql 构建（显式 -P 会关掉默认激活的 full，所以 full 要写上）：
# 镜像内置 PG / 人大金仓 / 达梦 / openGauss / MySQL 驱动，换库只改 JDBC_URL；Oracle 23 / SQL Server 2022
# 驱动体积较大默认不打入，需要时传 --build-arg MUGSUN_DB_PROFILES="full,kingbase,dameng,mysql,oracle,sqlserver"。
# 基础镜像固定 digest（多架构 index；升级时同步更新 tag 与 digest）
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320 AS build
ARG MUGSUN_DB_PROFILES="full,kingbase,dameng,mysql"
ARG MAVEN_MIRROR_URL=
WORKDIR /build
COPY pom.xml ./
COPY mugsun-boot-core/ mugsun-boot-core/
COPY mugsun-boot-gis/ mugsun-boot-gis/
COPY mugsun-boot-track/ mugsun-boot-track/
COPY mugsun-boot-ai/ mugsun-boot-ai/
COPY mugsun-boot-server/ mugsun-boot-server/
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

FROM eclipse-temurin:21-jre-jammy@sha256:f04fb34e053148344e83317976114ec3f37e4b830ec8bdab5a2fe3cecd7d010b
# 固定 uid/gid 10001：init 按它 chown 后端专用的密钥文件（0600）
RUN groupadd -r -g 10001 mugsun && useradd -r -u 10001 -g mugsun -d /app mugsun \
    && mkdir -p /app/logs /var/lib/mugsun/files \
    && chown -R mugsun:mugsun /app /var/lib/mugsun
COPY --from=build --chown=mugsun:mugsun /build/extracted/dependencies/ /app/
COPY --from=build --chown=mugsun:mugsun /build/extracted/spring-boot-loader/ /app/
COPY --from=build --chown=mugsun:mugsun /build/extracted/snapshot-dependencies/ /app/
COPY --from=build --chown=mugsun:mugsun /build/extracted/application/ /app/
USER mugsun
WORKDIR /app

# 构建期离线生成 JDK 21 AppCDS 共享类归档（零外网/库依赖、零敏感文件残留、干净 exit 0）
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

# 时区默认东八区，compose 里用 MUGSUN_TZ 覆盖（说明见 docker-compose.full.yml 开头）
ENV JAVA_CDS_OPTS="-Xshare:auto -XX:SharedArchiveFile=/app/app.jsa" \
    JAVA_OPTS="-XX:MaxRAMPercentage=75.0" \
    SPRING_PROFILES_ACTIVE=prod \
    TZ=Asia/Shanghai
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=30 \
    CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET /actuator/health/liveness HTTP/1.0\\r\\nHost: 127.0.0.1\\r\\n\\r\\n' >&3 && head -n 1 <&3 | grep -q ' 200 '"]
# 先读首启生成的后端专用密钥文件（只读挂载、0600 属 mugsun），再以 java 为 PID 1 启动
ENTRYPOINT ["sh", "-c", ". /secrets/boot.env && exec java $JAVA_CDS_OPTS $JAVA_OPTS -jar /app/app.jar"]
