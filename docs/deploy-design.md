# M13-C 一键部署设计（ERP 侧）

## 1. 现状与目标

现状（查证过，不是猜的）：

- `docker-compose.yml` 只有 `postgres` / `redis` / `minio` 三个依赖服务，**没有应用容器**；
- 无 `Dockerfile`（后端 jar、前端 dist 都没进过镜像）；
- `scripts/*.sh` 是 9 个 e2e 测试脚本，要求服务已手工跑起来，不是部署脚本；
- `application.yml` 里库地址/密码/JWT 密钥全是硬编码，容器里没法改；
- CI 触发分支写的是 `main, develop`，实际分支 `master` → 从未触发。

目标：一条命令从源码到可访问（后端 + 前端 + 库），配置全部来自 `.env`，不依赖本机已装 JDK/Node。

## 2. 方案

### 2.1 镜像分层（后端 `Dockerfile`）

```
maven:3.9-eclipse-temurin-17   → 编译（生产 target 17，本机 JDK 25 与本镜像无关）
  ├─ COPY docker/maven-settings.xml（阿里云镜像）+ .dockerignore 瘦身上下文
  ├─ COPY 全部源码 + mvn -DskipTests package（BuildKit 缓存 /root/.m2）
eclipse-temurin:17-jre         → 运行时，非 root（uid 10001），JAVA_OPTS 由环境变量给
```

- **构建阶段必须 `-DskipTests`**：M13-A 之后测试要 Testcontainers 起 PG，构建容器里没有 Docker socket，跑测试必挂。
- **不做 `dependency:go-offline`**：多模块互相引用 SNAPSHOT，go-offline 会去远端找 `yichen-erp-common:0.1.0-SNAPSHOT` 并长时间重试（实测卡住 10 分钟不动），日志还被 `-q` 吞掉。改用「一次拷全源码直接 `package`」+ `--mount=type=cache,target=/root/.m2`，依赖在 BuildKit 卷里跨构建复用，第二次改代码只要几十秒。
- **容器里没有宿主 `~/.m2/settings.xml`**：把阿里云镜像写进 `docker/maven-settings.xml` 再 COPY 进去，否则直连中央仓库在国内会长时间卡在下载。
- `.dockerignore` 排除 `.git`、`**/target`、`node_modules`、`docs/`、`*.md`、`.env`，上下文从 235MB 降到源码量级。
- 运行时镜像选 `eclipse-temurin:17-jre`（Ubuntu jammy，本机已有），健康检查用 bash 的 `/dev/tcp` 探端口，不额外装 curl。

### 2.2 前端（`yichen-erp-ui/Dockerfile` + `nginx.conf`）

```
node:22-alpine  → npm ci + npm run build（dist）
nginx:alpine    → 托管 dist，/api/ 反代到 app:18080，history 路由回退 index.html
```

`npm ci` 前先 `npm config set registry https://registry.npmmirror.com`（容器里读不到宿主 npm 配置）。

前端已经是 `/api` 相对路径（`vite.config.ts` 开发期代理到 18080），生产由 Nginx 顶掉代理层，**前端代码零改动**。

### 2.3 compose 叠加（不破坏现有开发流）

保留 `docker-compose.yml`（开发依赖，端口仍绑 127.0.0.1），新增 `docker-compose.prod.yml` 作为叠加层：

```bash
docker compose -f docker-compose.yml -f docker-compose.prod.yml --env-file .env up -d --build
```

- 叠加层补 `app`（后端）与 `web`（前端 Nginx）两个服务；
- **生产用独立数据卷** `pgdata-prod` / `redisdata-prod`，不碰开发库（`pgdata`）里的演示数据；
- `depends_on: condition: service_healthy` 保证 Flyway 起来时库已就绪。

**踩到的三个坑（都已修）**：

1. **`ports` / `volumes` 默认是追加合并，不是替换**。叠加层写 `127.0.0.1:25432:5432` 后，合并结果同时有 `15432` 和 `25432`；卷也是 `pgdata` 与 `pgdata-prod` 并存。必须写 `ports: !override` / `volumes: !override`（Compose ≥ 2.24，本机 5.8.1 支持）。
2. **同名服务会覆盖开发容器**：`container_name` 在叠加层里不改，`up` 会把 `yichen-postgres` / `yichen-redis` 当成同一服务的配置变更直接重建（开发库容器当场消失，数据卷里数据还在但容器没了）。叠加层统一改名 `yichen-erp-postgres-prod` / `yichen-erp-redis-prod`。
3. **compose 项目名要分开**：`deploy.sh` 里显式 `-p yichen-erp-prod`，与开发栈（项目名 `yichen-erp`）彻底隔离，`down`/`reset-db` 不会波及开发容器。
4. 顺带把 `minio` 放进 `profiles: ["minio"]`，生产不拉起（附件存储代码未启用）。

### 2.4 配置外置

`application.yml` 改为 `${ENV:默认值}` 形式（默认值＝现在的本地开发值，所以本地 `mvn spring-boot:run` 行为不变）：

| 环境变量 | 说明 |
|---|---|
| `YICHEN_ERP_DB_URL` / `_USER` / `_PASSWORD` | 数据源 |
| `YICHEN_ERP_REDIS_HOST` / `_PORT` | Redis |
| `YICHEN_ERP_JWT_SECRET` | JWT 签名密钥（≥32 字符） |
| `YICHEN_OPENAPI_MASTER_SECRET` | 开放平台 AppSecret 的 AES 主密钥 |

`.env.example` 提供模板（`deploy.sh` 里 `-p yichen-erp-prod`）；`deploy.sh` 发现没有 `.env` 就从模板复制并**直接退出**，提示先改密钥——不许用默认密钥上生产。

### 2.5 `deploy.sh`

| 子命令 | 作用 |
|---|---|
| `build` | 构建两个镜像（不启动） |
| `up` | 构建并以守护态启动，等健康后打印访问地址 |
| `down` | 停掉应用容器（保留数据卷） |
| `logs [svc]` | 跟随日志 |
| `ps` | 看容器与健康状态 |
| `reset-db` | **二次确认**后删生产数据卷重建（Flyway 重新跑） |

### 2.6 CI

触发分支改成 `master`（与真实分支一致）；后端 job 仍 `-DskipTests`（CI 里没有 Docker-in-Docker 起 Testcontainers 的成本考量，测试靠本地 `mvn test`）。

## 3. 验收标准

1. `./deploy.sh build` 两个镜像构建成功；
2. `./deploy.sh up` 后 `curl 127.0.0.1:18080/actuator/health` = `UP`，`curl 127.0.0.1:8080/` 返回前端 HTML；
3. 通过 Nginx 走一遍真实登录：`POST 127.0.0.1:8080/api/v1/auth/login` 拿到 token（证明 `/api` 反代通）；
4. `./deploy.sh down` 后应用容器消失，数据卷保留；再 `up` 数据还在（Flyway 不重复迁移）；
5. 全程不碰开发容器 `yichen-postgres` / `yc-redis`。

## 4. 风险

- **首次构建要下依赖**：maven 依赖 + npm 包，本机网络下 3~6 分钟；之后靠 cache mount 复用。
- **内存**：本机已跑 18 个容器，再起 4 个（app/web/pg/redis）需留意；`deploy.sh up` 前后会打印 `docker stats` 快照提示。
- **密钥**：`.env` 不提交仓库（已加入 `.gitignore`），示例值仅占位。

## 5. 后续可做（M13-D 候选，暂缓）

**ERP + MES 合并部署（一套 compose 起两系统）** —— 2026-12-16 讨论后决定暂缓，等有「交给别人安装」的真实需求再做。

- 触发条件：要把 ERP+MES 打包交付给客户/他人安装，或换机器复现整套联动。
- 最小形态（三件事，约半天）：
  1. 两仓 compose 声明共享 external network（`yichen-net`），MES 的 `YICHEN_MES_ERP_BASE_URL` 改指 `http://yichen-erp-app:18080`，不再走 `host.docker.internal`；
  2. 顶层 `deploy-all.sh`：起 ERP → 等健康 → 调 ERP 接口建开放平台应用拿 `app_key/app_secret` → 生成 MES 的 `.env` → 起 MES；
  3. ERP 加「演示应用种子」（`sys_open_app` 预置一条 MES 应用，scopes 齐全），免去每次手点页面。
- 暂缓理由：真正的联调成本在开放平台应用注册与领料仓 ID 配置，纯编排只能省两条命令；且共享 network 会让两个 compose 项目的启动顺序、网络名、容器名互相牵扯，为演示收益换来长期约束。
- 现状仍可用：MES 生产栈已 `extra_hosts: host.docker.internal`，`.env` 填 `YICHEN_MES_ERP_ENABLED=true` + key/secret 即可连宿主上的 ERP。

