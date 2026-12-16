# syntax=docker/dockerfile:1
# 易宸 ERP 后端镜像：多阶段构建（maven 编译 → 精简 JRE 运行）
# 注意：构建阶段必须 -DskipTests —— 测试跑 Testcontainers 起 PG，构建容器里没有 Docker。
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src

# Maven 走阿里云镜像（容器里没有本机 ~/.m2/settings.xml）
COPY docker/maven-settings.xml /root/.m2/settings.xml

# 1) 拷后端源码编译（含根 POM）；前端（yichen-erp-ui）不参与后端镜像。
#    不做 dependency:go-offline —— 多模块项目里它要解析互相引用的 SNAPSHOT 会长时间重试；
#    依赖下次构建从 /root/.m2 的 BuildKit cache 里直接复用，一样不用重下。
COPY pom.xml ./
COPY yichen-erp-common yichen-erp-common
COPY yichen-erp-framework yichen-erp-framework
COPY yichen-erp-system yichen-erp-system
COPY yichen-erp-workflow yichen-erp-workflow
COPY yichen-erp-base yichen-erp-base
COPY yichen-erp-purchase yichen-erp-purchase
COPY yichen-erp-sales yichen-erp-sales
COPY yichen-erp-inventory yichen-erp-inventory
COPY yichen-erp-finance yichen-erp-finance
COPY yichen-erp-report yichen-erp-report
COPY yichen-erp-openapi yichen-erp-openapi
COPY yichen-erp-admin yichen-erp-admin
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -DskipTests package

FROM eclipse-temurin:17-jre

# 非 root 运行
RUN groupadd -g 10001 app && useradd -u 10001 -g app -m -s /usr/sbin/nologin app

WORKDIR /app
COPY --from=build --chown=app:app /src/yichen-erp-admin/target/yichen-erp-admin-0.1.0-SNAPSHOT.jar /app/app.jar

USER app
EXPOSE 18080

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -Duser.timezone=Asia/Shanghai -Dfile.encoding=UTF-8"

# 用 bash 的 /dev/tcp 探端口，不额外装 curl/wget
HEALTHCHECK --interval=15s --timeout=3s --start-period=60s --retries=5 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/18080' || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
