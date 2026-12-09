# syntax=docker/dockerfile:1
#
# 星枢 MCP Gateway 镜像
#
# 需要 BuildKit（Docker 23+ 默认开启；旧版本先 export DOCKER_BUILDKIT=1）
#
# 构建：
#   docker build -t xingshu/mcp-gateway:1.0.0 .
#
# 运行：
#   docker run -d --name mcp-gateway -p 18080:18080 \
#     -e NACOS_SERVER_ADDR=192.168.1.10:8848 \
#     -e NACOS_USERNAME=nacos -e NACOS_PASSWORD=nacos \
#     -e MCP_GATEWAY_INTERNAL_TOKEN=change-me \
#     xingshu/mcp-gateway:1.0.0

ARG MAVEN_IMAGE=maven:3.9-eclipse-temurin-17
ARG JRE_IMAGE=eclipse-temurin:17-jre-jammy

# ---------- 构建阶段 ----------
FROM ${MAVEN_IMAGE} AS build

WORKDIR /build

# 依赖统一走阿里云镜像（docker/maven-settings.xml）。
# 注意必须放在 /root/.m2 之外：下面的 cache mount 会把该目录整个盖住，放里面等于没生效。
COPY docker/maven-settings.xml /root/maven-settings.xml

# 构建期 JVM 上限：构建容器不限内存，mvn 默认按宿主机内存的 25% 定堆，会挤占小规格云主机。
# 实测全量构建峰值约 550 MB，640m 留有余量；G1 不主动还内存，所以必须显式封顶。
ENV MAVEN_OPTS="-Xmx640m -XX:MaxMetaspaceSize=384m"

# 不再跑 dependency:go-offline：它让 Maven 多走一遍完整解析（多一个 JVM 周期），
# Spring AI 的部分依赖解析失败还会被 || true 吞掉变成空的缓存层，依赖实际仍由下面的 package 拉取。
COPY pom.xml ./

COPY src ./src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -s /root/maven-settings.xml -Dmaven.test.skip=true package \
 && find target -maxdepth 1 -name '*.jar' ! -name '*.original' -exec mv {} /build/app.jar \;

# ---------- 运行阶段 ----------
FROM ${JRE_IMAGE}

# TZ 与项目内 serverTimezone 保持一致；LANG 保证中文错误信息不乱码
ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    SERVER_PORT=18080 \
    JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+UseG1GC -Dfile.encoding=UTF-8"

RUN apt-get update \
 && apt-get install -y --no-install-recommends curl tzdata \
 && rm -rf /var/lib/apt/lists/* \
 && groupadd --gid 10001 app \
 && useradd --uid 10001 --gid app --create-home --home-dir /app --shell /usr/sbin/nologin app

WORKDIR /app

COPY --from=build --chown=app:app /build/app.jar /app/app.jar

# 非 root 运行
USER app

EXPOSE 18080

# /mcp/health 是网关的公开健康端点（McpHealthController）
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
    CMD curl -fsS "http://127.0.0.1:${SERVER_PORT}/mcp/health" || exit 1

# exec 让 java 成为 PID 1，确保 docker stop 的 SIGTERM 能触达优雅关闭
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
