# 易宸 ERP（yichen-erp）

> 面向中小企业的开源 ERP 系统 · 进销存 + 财务为核心
> 技术栈：Java 17 / Spring Boot 3 / Vue 3 / PostgreSQL
> 许可证：AGPL-3.0

## 名称寓意

宸，北极星之位、帝王居所，寓意企业管理的中枢与核心。

## 快速开始

### 1. 启动基础设施（PostgreSQL / Redis / MinIO）

```bash
docker compose up -d
```

### 2. 启动后端

需要 JDK 17+，在项目根目录执行：

```bash
mvn clean package -DskipTests
java -jar yichen-erp-admin/target/yichen-erp-admin-0.1.0-SNAPSHOT.jar
```

后端启动后：
- 接口文档：http://localhost:18080/doc.html
- 默认账号：`admin`（首次启动自动创建，初始密码 `admin123`，**首次登录后请立即修改**）

## 一键部署（Docker，生产/演示）

不想装 JDK/Node，或要交付给他人试用时，用 compose 一把起全栈（PostgreSQL 18 + Redis + 后端 + Nginx 前端）：

```bash
cp .env.example .env      # 改掉里面的密码与密钥（至少 POSTGRES_PASSWORD / YICHEN_ERP_JWT_SECRET）
./deploy.sh up             # 构建镜像 + 启动 + 等健康 + 打印地址
```

| 子命令 | 作用 |
|---|---|
| `./deploy.sh up` | 构建并启动，等 `/actuator/health` 为 UP 后打印访问地址 |
| `./deploy.sh down` | 停容器，保留数据卷 |
| `./deploy.sh ps` / `logs [svc]` | 看状态 / 跟日志 |
| `./deploy.sh reset-db` | 二次确认后删生产数据卷重建（Flyway 重新跑） |
| `./deploy.sh build` | 只构建镜像 |

- 访问入口：前端 http://127.0.0.1:8080（Nginx 反代 `/api` 到后端），接口文档 http://127.0.0.1:18080/doc.html
- 生产栈用独立 compose 项目名 `yichen-erp-prod`、独立数据卷 `pgdata-prod`，**与上面的开发容器（`yichen-postgres` 等）互不影响**
- 设计与踩坑：`docs/deploy-design.md`

## AI 开发指南

**给 AI 编程助手（Claude / WorkBuddy / Trae / Cursor / Copilot）**：请先完整阅读根目录的 [`AGENTS.md`](AGENTS.md)——它包含项目定位、技术栈、模块结构、代码规范、多租户约定、已知踩坑、当前进度与开发工作流。各工具的兼容入口：`CLAUDE.md`、`.cursorrules`、`.trae/rules/project_rules.md`、`.github/copilot-instructions.md`。

### 3. 启动前端

需要 Node.js 20+：

```bash
cd yichen-erp-ui
npm install
npm run dev
```

访问 http://localhost:5173

## 项目结构

```
yichen-erp/
├── pom.xml                       # 父 POM，统一依赖版本
├── yichen-erp-common/            # 通用：统一响应、异常、基类
├── yichen-erp-framework/         # 框架：安全、JWT、多租户、分页、全局异常
├── yichen-erp-system/            # 平台底座：用户、认证
├── yichen-erp-workflow/          # 工作流（Flowable，待接入）
├── yichen-erp-base/              # 基础资料（待实现）
├── yichen-erp-purchase/          # 采购（待实现）
├── yichen-erp-sales/             # 销售（待实现）
├── yichen-erp-inventory/         # 库存（待实现）
├── yichen-erp-finance/           # 财务（待实现）
├── yichen-erp-report/            # 报表（待实现）
├── yichen-erp-openapi/           # 开放 API（待实现）
├── yichen-erp-admin/             # 启动模块
├── yichen-erp-ui/                # 前端工程
├── docker-compose.yml            # 基础设施编排
└── docs/                         # 文档
```

## 当前进度

- [x] 多模块工程骨架
- [x] 统一响应 / 异常 / 审计字段基类
- [x] JWT 认证 + Spring Security
- [x] 多租户自动隔离（MyBatis-Plus）
- [x] Flyway 数据库迁移
- [x] 登录接口 + 用户管理
- [x] RBAC 角色权限（角色 CRUD / 权限树 / 用户角色绑定 / `/auth/me`）
- [x] 前端登录 + 主框架 + 工作台 + 角色管理页
- [x] 前端动态菜单（按权限码过滤）
- [x] 操作审计日志（`sys_oper_log` + 控制器层切面 + 查询页 `/system/oper-logs`）
- [x] 组织架构树（`/system/orgs`：防成环、删除保护、用户归属组织）
- [x] 基础资料（物料 / 客户 / 供应商 / 仓库）
- [x] 采购：采购申请（请购单，未转单可作废/草稿可删，可按物料默认供应商拆单转单）→ 采购订单（含行交期与逾期提醒）→ 采购入库（含超收校验、移动加权成本）
- [x] 销售：销售订单 → 销售出库（成本结转）
- [x] 库存：台账 / 盘点 / 调拨 / 日结快照与周转 / 安全库存预警
- [x] 财务：凭证自动记账 / 应收应付 / 核销 / 发票 / 科目余额
- [x] 经营分析报表 + CSV 导出
- [x] 开放平台（读增量 + 采购执行进度/在途回查 + 写：完工入库 / 领料出库 / 采购请购单推送，HMAC + 幂等键）
- [x] 审计日志 / 组织架构 / 用户管理 / 主题与密度偏好
- [ ] 工作流审批（Flowable，仅预留模块）
- [ ] 税务电子发票对接

## 开发规范

1. 金额一律 `BigDecimal` / `DECIMAL(18,4)`，禁用 `double`
2. 业务表继承 `BaseEntity`，自动带租户与审计字段
3. 表结构变更走 Flyway 迁移脚本，禁止手工改库
4. 提交遵循 Conventional Commits

详细规划见：`开源ERP系统详细规划方案.md`
