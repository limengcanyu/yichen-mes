# syntax=docker/dockerfile:1
# 易宸 MES 后端镜像：多阶段构建（maven 编译 → JRE 运行）
# 注意：构建阶段必须 -DskipTests —— 测试跑 Testcontainers 起 PG，构建容器里没有 Docker。
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src

# Maven 走阿里云镜像（容器里没有本机 ~/.m2/settings.xml）
COPY docker/maven-settings.xml /root/.m2/settings.xml

# 1) 拷后端源码编译（含根 POM）；前端（yichen-mes-ui）不参与后端镜像。
#    不做 dependency:go-offline —— 多模块项目里它要解析互相引用的 SNAPSHOT 会长时间重试；
#    依赖下次构建从 /root/.m2 的 BuildKit cache 里直接复用。
COPY pom.xml ./
COPY yichen-mes-common yichen-mes-common
COPY yichen-mes-framework yichen-mes-framework
COPY yichen-mes-system yichen-mes-system
COPY yichen-mes-base yichen-mes-base
COPY yichen-mes-execution yichen-mes-execution
COPY yichen-mes-quality yichen-mes-quality
COPY yichen-mes-trace yichen-mes-trace
COPY yichen-mes-collector yichen-mes-collector
COPY yichen-mes-report yichen-mes-report
COPY yichen-mes-openapi yichen-mes-openapi
COPY yichen-mes-admin yichen-mes-admin
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -DskipTests package

FROM eclipse-temurin:17-jre

RUN groupadd -g 10001 app && useradd -u 10001 -g app -m -s /usr/sbin/nologin app

WORKDIR /app
COPY --from=build --chown=app:app /src/yichen-mes-admin/target/yichen-mes-admin-0.1.0-SNAPSHOT.jar /app/app.jar

USER app
EXPOSE 18081

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -Duser.timezone=Asia/Shanghai -Dfile.encoding=UTF-8"

HEALTHCHECK --interval=15s --timeout=3s --start-period=60s --retries=5 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/18081' || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
