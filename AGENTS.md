# AGENTS.md — 易宸 ERP AI 开发指南

> 本文件面向 AI 编程助手（Claude/WorkBuddy/Trae/Cursor/Copilot 等）。
> 请在开始任何开发工作前**完整阅读本文件**，遵守其中的规范与约定。

## 1. 项目是什么

**易宸 ERP（yichen-erp）**：面向中小企业的开源通用型 ERP，以「进销存 + 财务」为核心。
- 中文名：易宸（宸 = 北极星/中枢，寓意企业管理的核心枢纽）
- 仓库名：`yichen-erp`，Java 包名前缀：`com.yichen`
- 详细规划文档见仓库外工作区：`开源ERP系统详细规划方案.md`（若无则按本文件与 README 推进）

### 核心原则（不可妥协）
1. **模块化单体，不做微服务**——模块间通过 Maven 依赖协作，将来有需要再拆。
2. **多租户隔离**——所有业务表带 `tenant_id`，由 MyBatis-Plus 租户拦截器自动拼接条件，业务代码**不要**手写 tenant_id 条件。
3. **金额一律 `BigDecimal` / `DECIMAL(18,4)`，绝对禁止 `double`/`float`**。
4. **表结构变更只走 Flyway**（`yichen-erp-admin/src/main/resources/db/migration/`），禁止手动改库。
5. **所有业务实体继承 `BaseEntity`**（id 雪花、tenant_id、version 乐观锁、审计字段、deleted 逻辑删除）。

## 2. 技术栈

| 层 | 技术 | 版本 |
|----|------|------|
| 后端 | Spring Boot + Spring Security + JWT(jjwt) | 3.2.5 |
| ORM | MyBatis-Plus | 3.5.5（不要升级到 3.5.17+，见踩坑） |
| 工作流 | Flowable（规划中，未引入） | - |
| 数据库 | PostgreSQL | 18（alpine） |
| 缓存 | Redis | 7 |
| 文件存储 | MinIO（compose 已配置，镜像未拉取） | - |
| 迁移 | Flyway | - |
| 接口文档 | knife4j（`http://localhost:18080/doc.html`） | - |
| 前端 | Vue 3 + TypeScript + Element Plus + Pinia + Vite | - |

## 3. 工程结构

```
yichen-erp/
├── pom.xml                    # 父 POM（依赖管理、编译参数）
├── yichen-erp-common/         # Result/ErrorCode/BusinessException/BaseEntity
├── yichen-erp-framework/      # JWT、Security 配置、MyBatis-Plus 配置、多租户、全局异常
├── yichen-erp-system/         # 平台底座：认证、用户、角色权限、组织
├── yichen-erp-workflow/       # 工作流（空壳，预留）
├── yichen-erp-base/           # 基础资料：物料/客户/供应商（下一阶段）
├── yichen-erp-purchase/       # 采购
├── yichen-erp-sales/          # 销售
├── yichen-erp-inventory/      # 库存
├── yichen-erp-finance/        # 财务（凭证、应收应付）
├── yichen-erp-report/         # 报表
├── yichen-erp-openapi/        # 开放 API
├── yichen-erp-admin/          # 启动模块：启动类、application.yml、Flyway、DataInitializer
└── yichen-erp-ui/             # 前端
```

**依赖方向**：admin → 业务模块 → framework → common。业务模块之间**不互相依赖**，跨模块调用等有真实需求时通过接口/事件解决。

## 4. 代码规范

### 后端
- 包结构（每个业务模块统一）：`entity / mapper / service / service.impl / controller / dto`
- Controller 只做参数校验与编排，业务逻辑在 Service；异常一律抛 `BusinessException(ErrorCode, "消息")`
- 统一响应：`Result<T>` = `{code, message, data, traceId}`，成功 code=0
- 错误码分段：**10000-19999 通用**（10001 参数、10002 未登录、10003 无权限、10004 不存在、10005 系统错误）、**20000-29999 平台**（20001 用户不存在、20002 密码错误）、**30000-39999 业务**（30001 库存不足、30002 单据状态、30003 凭证不平衡）、40000+ 集成
- 数据库命名：`snake_case`；表名前缀按模块：`sys_` / `base_` / `pur_` / `sal_` / `inv_` / `fin_`
- 每张业务表必有：`id BIGINT PRIMARY KEY`（雪花）、`tenant_id`、`version`、审计字段、`deleted BOOLEAN`

### 前端
- 页面放 `src/views/<模块>/`，API 封装放 `src/api/`，统一走 `request.ts`（自动带 token、统一错误提示）
- 路由与侧边菜单：菜单项的 `meta.permission` 填权限码，渲染时与 `/auth/me` 返回的 `permissionCodes` 求交集

### 多租户细节
- 租户拦截器忽略清单在 `TenantLineHandlerImpl.IGNORE_TABLES`：目前 `sys_tenant`、`sys_permission`、`sys_user_role`、`sys_role_permission`
- **新增全局表（不带 tenant_id）必须加入忽略清单**，否则 SQL 会报"column tenant_id not exist"
- 启动期/跨租户操作用 `InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build())`，用完必须 `clearIgnoreStrategy()`

## 5. 如何运行

```bash
# 1. 基础设施（需要 Docker Desktop 已启动）
docker compose up -d postgres redis    # MinIO 可选

# 2. 后端（端口 18080 —— 专用端口段，避免与本机其他项目冲突）
mvn spring-boot:run -pl yichen-erp-admin
# 接口文档：http://localhost:18080/doc.html

# 3. 前端（端口 5173）
cd yichen-erp-ui && npm install && npm run dev

# 4. 测试
mvn test    # H2 内存库，无需 Docker
```

**端口规划（本机有多个项目共存，全部只绑 127.0.0.1）**：
| 服务 | 端口 |
|------|------|
| PostgreSQL | 15432（容器内 5432） |
| Redis | 16379（容器内 6379） |
| MinIO | 19000 API / 19001 控制台（镜像未拉取） |
| 后端 | 18080 |
| 前端 | 5173 |

- Flyway 启动时自动执行迁移；测试环境用 `yichen-erp-admin/src/test/resources/schema.sql`（H2 兼容模式，**加表后需同步更新此文件**）
- 测试账号：由 `DataInitializer` 启动时自动创建（用户名 admin），初始密码见 README；另有仓库管理员演示账号
- 默认角色：`sys_role.id=1` ADMIN（内置，代码禁止删除），权限码见 V2 迁移脚本

## 6. 已知踩坑（重要，避免重复踩）

1. **本机 Java 25 编译**：Lombok 必须用 1.18.38+（父 POM dependencyManagement 已覆盖，勿降级）
2. **父 POM 未继承 spring-boot-starter-parent**，所以 compiler 插件显式开启了 `-parameters`（缺了它 `@RequestParam` 直接 500）——改编译配置时不要删
3. **MyBatis-Plus 3.5.5**：`DbType` 枚举是 `POSTGRE_SQL`（不是 POSTGRESQL）；没有 `@InterceptorIgnore` 注解，跨租户用 `InterceptorIgnoreHelper`
4. **PG 18 官方镜像**数据卷挂载点是 `/var/lib/postgresql`（不是 `.../data`）；跨大版本升级不能复用旧数据卷
5. **401 JSON 响应**必须设 `setCharacterEncoding("UTF-8")` + `APPLICATION_JSON_VALUE`，否则中文乱码
6. **密码安全**：创建用户密码必填 + BCrypt 加密；任何查询返回前把 password 置 null；更新接口禁止覆盖密码字段；**任何文档/代码不得提交明文密码**
7. **Docker Hub 直连可能超时**：本机已配置镜像源（daemon.json），MinIO 镜像需指定版本从 dockerproxy 拉
8. **前端所有接口路径必须带 `/v1` 前缀**：后端统一映射 `/api/v1/**`；system 模块前端 `role.ts` 曾漏写 `/v1`（写成 `/system/roles`），Spring 找不到映射抛 `NoResourceFoundException`，被全局异常处理成 `code=10005 系统内部错误`（日志特征：`No static resource api/system/...`）。新增 API 封装务必核对后端 `@RequestMapping` 完整路径
9. **request 拦截器已解包 `body.data`，页面不要再解一层**：`request.ts` 响应拦截器 `return body.data`，所以 `await listXxx()` 拿到的直接是数据本体。RoleList.vue 曾写 `const {data}=await listRoles(); data.data.records` 导致 `Cannot read properties of undefined (reading 'data')`——正确写法 `const data=await listRoles(); data.records`
10. **Vue ref 作为对象属性要取 `.value`**：`BaseList.vue` 曾写 `api.list({ pageNum, ... })`（`pageNum` 是 ref），序列化成 `pageNum=[object Object]` 触发后端 10005。正确写法 `{ pageNum: pageNum.value, ... }`
11. **UI 回归要用真实浏览器逐页点**：纯 curl 测接口发现不了前端传参/解包 bug。本机可用 Playwright-core + 系统 Edge（`/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge`，headless + `--no-sandbox`），登录后逐路由 `goto`，拦截响应解析 `code≠0` + 监听 `pageerror`/`console.error` + 检查 `.el-message--error` 组件；检测错误关键词"500"会误报（金额/ID含 500），应以接口 code 和错误组件为准
12. **Element Plus 换肤靠覆盖 CSS 变量，不要逐页改组件**：在 theme.css 里覆盖 `--el-color-primary` 及其 light-3/5/7/8/9、dark-2 全套梯度（还有 success/warning/danger/info、--el-bg-color、--el-text-color-*、--el-border-color-*、--el-border-radius-*、--el-font-family），原生组件自动换肤。引入顺序必须是 `element-plus/dist/index.css` → tokens.css → theme.css，否则覆盖不生效。页面只引用语义令牌，禁止写死色值，否则换肤时漏改
13. **`<component :is="'写法字符串'">` 会静默失败**：项目没有全局注册 Element Plus 图标（未 `app.component` 循环注册），所以 `:is="'Fold'"` 这种字符串写法渲染不出图标（顶栏折叠按钮曾因此变成空白按钮，看起来像没有功能）。必须 `import { Fold } from '@element-plus/icons-vue'` 后直接 `<Fold />`
14. **scoped 样式里覆盖 el-menu 折叠态要写 `.side-menu.el-menu--collapse :deep(...)`**：`el-menu` 同时带 `side-menu` 和 `el-menu--collapse` 两个类，写成 `.side-menu :deep(.el-menu--collapse .el-menu-item)` 是后代选择器，永远匹配不到

## 7. 当前进度（2026-12-15）

**已完成：**
- 平台底座：认证（JWT 携带权限码）、用户 CRUD、多租户拦截、全局异常/响应、Flyway V1
- RBAC：角色/权限/关联表（V2）、角色 CRUD、权限树、用户分配角色、`/auth/me` 返回权限码；前端动态菜单；**接口级权限校验（@EnableMethodSecurity + @PreAuthorize，权限不足返回 10003）**
- 基础资料（V3）：物料/客户/供应商 + 仓库（V5），均支持关键字搜索 + updatedTimeAfter 增量同步（MES 对接）
- **采购订单（V4）：头行结构、状态机 DRAFT→SUBMITTED→APPROVED/REJECTED→CLOSED、单据号 PO+yyyyMMdd+3位流水、驳回回草稿；前端采购订单页**
- **库存 MVP（V5/V6）：base_warehouse、inv_stock 台账、inv_transaction 流水；InventoryService 增加/减少库存（事务+乐观锁+移动加权成本+流水留痕）；手动库存调整；前端库存台账页（含流水抽屉）+ 仓库管理页**
- **采购入库（V5）：purchase_receive 头行、从 APPROVED 订单生成（部分/多次入库）、审核时加库存+回写订单行 received_qty、创建与审核双重超收校验；单据号 RK 前缀；前端入库单页**
- **销售订单（V7）：sales_order 头行、状态机与采购对称、SO 单据号、客户校验；前端销售订单页（明细默认带出售价）**
- **销售出库（V7）：sales_delivery 头行、从 APPROVED 订单生成、审核时调 InventoryService.decrease 扣库存（不足 30001 且事务回滚）+回写 delivered_qty、双重超发校验；SD 单据号；前端出库单页**
- **库存进阶（V8-V10）：安全库存预警（inv_stock.safety_qty + `/stocks/warning`）、盘点单（inv_check 头行，账面快照→实盘差异→审核调账，CK 单据号）、调拨单（inv_transfer 头行，审核时双仓变动+源仓成本结转，TF 单据号）；前端盘点/调拨页 + 台账预警标红**
- **财务凭证（V11）：fin_account 预置 5 科目（1405/2202/1122/6001/6401）、fin_voucher(_line) 凭证头行；采购入库审核自动记「借 库存商品 / 贷 应付账款」，销售出库审核自动记「借 应收账款 / 贷 主营业务收入」+「借 主营业务成本 / 贷 库存商品」（成本取 SALE_OUT 流水）；借贷不平衡抛 30003 使审核事务回滚；biz_type+biz_id 唯一防重复记账；PZ 单据号、冲销 VOID、科目余额表；前端凭证页/余额表页**
- **应收应付（V12）：fin_receivable(_payable) 在销售出库/采购入库审核时按金额自动生成（YS/YF 单据号、biz_type+biz_id 幂等）；支持部分/全额核销（OPEN→PARTIAL→SETTLED，超额报 10001），fin_settlement 核销流水（HX 单据号）；经营利润报表（收入 6001 − 成本 6401，毛利率）；前端应收/应付/利润表页面**
- **发票管理（V13）：fin_invoice 支持销项（关联应收，XF 单号）/进项（关联应付，JX 单号）业务登记；DRAFT→ISSUED→VOID，支持部分开票、税局号码类型内唯一、累计开票额度校验、作废释放额度；应收/应付新增 invoiced_amount 并同步回写，乐观锁防并发超额；前端发票页 + 应收应付已开票列。仅业务登记，不对接税局，也不重复生成出入库已完成的收入/成本凭证**
- **开放平台（V14）：sys_open_app 应用凭据（AppSecret AES-GCM 加密、仅创建/重置返回一次）；独立安全链 + HMAC-SHA256 签名（X-App-Key/X-Timestamp/X-Nonce/X-Signature，±5 分钟、Redis nonce 10 分钟防重放）；scope 控制基础资料/库存/采购/销售只读增量接口；管理端应用启停与重置密钥；前端开放平台页；对接文档 `docs/openapi-integration.md`**
- **经营分析（V15）：report 模块从空壳启用，聚合应收应付账龄（截止日分 5 桶）、采购价格月度趋势（加权均价）、库存周转（出库成本/当前库存金额与周转天数）；前端三标签页（SVG 折线图，无新增图表依赖）；口径文档 `docs/analysis-report.md`**
- **开放平台写接口（V16）：新增 `inventory:write` scope + `POST /inventory/inbound`(MI)/`outbound`(MO)；请求体带 `idempotencyKey`（已被 bodyHash 覆盖进签名），sys_open_idempotency 唯一键(app_key,idem_key) 保证只处理一次；幂等记录与 InventoryService 增减库存在同一事务（不足 30001 整单回滚、可同键重试）；命中 SUCCESS 返回缓存不重复变动，同键不同内容 40001、并发 40002；对接文档 `docs/openapi-integration.md` 增写接口章节**
- **库存日结快照 + 标准周转（V18）**：周转率分母从"当前库存金额"升级为"期间平均库存金额"
  - `inv_stock_daily`（物料+跨仓+日期 唯一键）存日终结存数量/金额；`StockDailyService.capture(date, materialId)` 在 InventoryService 的 increase/decrease/adjustQty 调用方事务内捕获当天结存（同一天覆盖为最新），失败静默不影响库存业务
  - 历史回补 `backfill(from, to)`：按 `inv_transaction` 时间顺序累加 quantity（出库为负）与带符号 cost_amount，只写有变动的日期 + 区间期初（from 日），幂等不覆盖精确值；快照表不继承 BaseEntity（统计表无单据/版本/软删语义）
  - 报表 `averageStockValue` 对区间内每天**前向填充**（取不晚于该日的最近快照），再按天求均值；无快照物料回退当前库存近似，`snapshotBased=false` 前端标「近似」。DTO 增 `avgStockValue/totalAvgStockValue/snapshotMaterialCount/backfilled`；响应里长整型被 JacksonConfig 序列化成字符串，测试断言要 `Number()`
  - 租户上下文在报表/库存请求路径中天然存在，故**不引入 @Scheduled**——定时任务无请求上下文会把 TenantContext=null 的快照写到 tenant_id=0，反而污染数据；历史靠查询时回补
  - 验收：后端 3 项快照测试（捕获刷新/回补幂等/前向填充）+ 集成测试全过；浏览器 10 项（指标卡/近似标签/费率口径/区间查询）+ 全量回归通过
- **驳回回草稿接口（采购/销售对称）**：REJECTED 单据原来只能靠 `update`（要完整表单）回 DRAFT，delete 又只允许 DRAFT，测试数据卡死；补 `POST /api/v1/{purchase|sales}/orders/{id}/reopen`（权限 `*:order:submit`），仅 REJECTED→DRAFT，前端在驳回态显示「回草稿」按钮（复用 doAction + `order-action:${row.id}` 锁）
  - **清空审核痕迹必须用 `LambdaUpdateWrapper` 显式 `.set(..., null)`**：MyBatis-Plus `updateById` 默认 NOT_NULL 策略会忽略 null，`setAuditorId(null)/setAuditTime(null)` 根本写不进库；先用 transition 的 updateById 改状态（保留乐观锁），再单独 UpdateWrapper 清空两列
  - 验收：后端 4 项集成测试（采购/销售各：REJECTED 回退清痕迹后可删 + 非法状态拒绝）+ 全部 13 项通过；浏览器 16 项（按钮显隐/审核痕迹清空/双击只发一次/非法状态拒绝）通过；遗留 2 张 REJECTED 测试单据已用新接口清理
- **用户管理页（sys:user）**：V2 早有 `sys:user` 菜单种子，但只有示例 CRUD 且前端无页；补全为可用管理页
  - 后端 `SysUserController` 全部方法加 `@PreAuthorize("hasAuthority('sys:user')")`；角色管理接口同步补权限（`/roles/all`、`assign-user`、`user/{id}/roleIds` 允许 `sys:role` 或 `sys:user`，其余 `sys:role`；权限树 `sys:role|sys:user`）
  - `SysUserServiceImpl`：分页 `keyword` 匹配用户名/姓名/手机号 + `status` 精确筛选；返回 `UserView`（无 password，角色名批量查询）；新建/编辑事务内通过 `SysPermissionService.assignUserRoles` 全量覆盖角色，先校验角色 ID 在当前租户存在；`sys_org` 仍无前端页
  - 密码规则收敛到 `util/PasswordPolicy.requireStrong`（8-64 位+字母数字），改密 / 新建 / 管理员重置共用；重置密码走独立 `PUT /system/users/{id}/password`，只更新 password 列不碰偏好
  - 保护：内置 `admin` 不可停用/删除/移除超管角色；不可停用/删除当前登录账号（operatorId 从 SecurityContext 取）；停用账号登录返回新错误码 `USER_DISABLED(20005)`，且在校验密码通过后再判状态避免枚举
  - 前端：`api/user.ts`、`views/system/UserList.vue`（筛选/新建/编辑角色多选/重置密码/启停/删除，统一 actionLock 锁与 catch 吞 reject）、路由与侧栏菜单；`store/user.ts` 持久化 `userId`（供判断「当前账号」置灰按钮）
  - 测试坑：测试 schema 需补 `sys_permission`/`sys_role_permission` 种子（sys:manage/sys:user/sys:role 绑角色 1），否则 admin 的 JWT 无权限码导致 403/10003；MockMvc 读中文响应必须 `getContentAsString(StandardCharsets.UTF_8)`；`UserView` 无 password 字段时 `data.get("password")` 为 Java null 需先判空
  - 验收：后端 15 项测试全过（新增 `UserManagementIntegrationTest` 2 项覆盖全生命周期 + 保护/权限/停用登录/防枚举）；浏览器 22 项（菜单/新建弱密码拦截/筛选/编辑/重置密码新旧生效/停用登录 20005/删除防重/无 JS 错误）全过；回归 regress 18 + money 9 + password 13 + submit-lock 37 + stock-snapshot 10 + reopen 16 全过；`vue-tsc` + build 通过
- **工作台骨架屏**：去掉根节点 `v-loading` 整页遮罩，改为按真实布局占位
  - 问候条/快捷入口是静态内容不参与加载；4 张统计卡保留卡框与图标，数值/标题/说明/趋势徽标换成 `.dash-skel` 骨架条；经营概览 6 行 + 毛利率条用骨架行占位；最近订单复用 `TableSkeleton`（挂在表格 `#empty` 插槽，5 行 × 4 列，窄屏 3 列），空态 `el-empty` 加 `!loading` 防止加载中闪现
  - **骨架高度对齐真实卡片**：统计卡骨架值与真实高度实测差 10.6px（字体行高大于骨架条），微调 `skel-value 32px / skel-label 15px / skel-desc margin-top 11px` 后 177 vs 177.6（差 0.6px）
  - 骨架渐变沿用 `ink-400` 38% 混 `bg-muted`（暗色主题自动可见），`prefers-reduced-motion` 关闭动画
  - 验收：浏览器 `dashboard-skel.mjs` 13 项（加载中 4 卡骨架/概览 6 行/表格 5 行/无遮罩/不闪空态/问候条常显/数据回来恢复/高度不跳动/暗色渐变/无 JS 异常）全过；regress 18 + money 9 + password 13 + submit-lock 37 + stock-snapshot 10 + reopen 16 + user-manage 22 全过；`vue-tsc` + build 通过
- **表单校验样式统一**：全局只在 `theme.css` 处理，三条表单（新建/编辑用户、重置密码、修改密码）自动生效
  - 新增 `--form-error` 令牌（浅色 = `--el-color-danger` #c0392b，暗色单独提亮 #f08b7e）——不动全局 `--el-color-danger`，避免暗色下 danger 按钮白字对比度被拉低
  - `.el-form-item__error` 由 Element 默认的绝对定位改为静态占位（`flex: 0 0 100%` + 12px/1.45 行高 + 4px 上内边距）：长文案折行自然撑高，不再压住下一项；错误间距随 `--d-form-mb` 密度令牌变化（标准 16 / 紧凑 12 / 宽松 22）
  - 错误描边选择器必须带 `.el-form-item__content`（`.el-form-item.is-error .el-form-item__content .el-input__wrapper` 等）才能压过 Element 自带错误规则（后者权重 0,4,0）；聚焦时保留 1px 警示描边并叠加 3px 16% 警示环；textarea / select / input-number 同步
  - 对比度：浅色 5.44:1，暗色由原 #c0392b 的 2.99:1 提升到 6.73:1
  - 测试坑：主题切换时输入框 `box-shadow` 有 0.2s 过渡，暗色断言需等 ≥600ms；隐藏的旧弹窗仍在 DOM 内，`document.querySelector` 会取到旧节点，测量必须限定在当前弹窗作用域；校验错误离场带过渡动画，断言消失需等 `detached`
  - 验收：浏览器 `form-validation.mjs` 18 项（浅/暗色文案与描边、静态占位与留白、长文案折行不重叠、聚焦警示环、修正恢复、紧凑密度 12px、修改密码弹窗一致、无 JS 异常）连续 3 次全过；回归 regress 18 + money 9 + password 13 + submit-lock 37 + stock-snapshot 10 + reopen 16 + user-manage 22 + dashboard-skel 13 全过；`vue-tsc` + build 通过
- 端到端接口测试：`scripts/e2e-test.sh`（采购+库存 35 项）、`scripts/sales-e2e-test.sh`（销售线 24 项）、`scripts/inventory-e2e-test.sh`（库存进阶 34 项）、`scripts/finance-e2e-test.sh`（财务凭证 33 项）、`scripts/arap-e2e-test.sh`（应收应付 31 项）、`scripts/invoice-e2e-test.sh`（发票管理 41 项）、`scripts/openapi-e2e-test.sh`（开放平台 41 项）、`scripts/analysis-e2e-test.sh`（经营分析 34 项）、`scripts/openapi-write-e2e-test.sh`（开放平台写接口 29 项）全通过；凭据运行时从 Login.vue / 环境变量提取，避免明文
- 基础设施：docker-compose（PG 15432 / Redis 16379 / 后端 18080）、CI、knife4j、H2 冒烟/集成测试
- **界面美化阶段一+二（沉稳墨绿方案）**：新增 `styles/tokens.css`（墨绿色阶/中性灰/语义色/间距/圆角/阴影/动效令牌）+ `styles/theme.css`（覆盖 Element Plus CSS 变量实现全局换肤 + 全局基础样式/工具类），main.ts 引入；重写 Layout/Index.vue（墨绿侧栏+品牌区+折叠+顶栏用户区）、Login.vue（左品牌墙右表单+响应式）、Dashboard.vue（问候条+数据卡+概览进度条+快捷入口）、public/favicon.svg + index.html 引用；后续阶段三=列表/单据/报表逐页重排，阶段四=动效/空态/响应式打磨。浏览器逐页实测：API 业务错误 0 / JS 错误 0 / 错误提示 0
- **多主题 + 亚克力按钮**：tokens.css 扩展为 8 套主题（`[data-theme]` 覆盖：forest/indigo/teal/amber/violet/wine/cyan/dark，dark 含中性色反转）；新增 `store/theme.ts`（THEME_OPTIONS + apply 写 data-theme + localStorage 持久化，main.ts mount 前 init 防闪烁）；theme.css 把 `--el-color-primary-*` 改为引用 brand 色阶变量（换主题自动跟随）+ 新增亚克力按钮三层质感（primary 内高光+柔影+亮边、default 浅底细边、danger 实色保警示），质感令牌 `--btn-*` 在 tokens.css。Layout 顶栏加调色板图标 + el-popover 主题色卡网格（全局样式 `.theme-popper`）。语义色 success/warning/danger/info 不随主题变（保持警示含义）。浏览器 8 主题实测：8/8 通过、零 JS 错误、暗色文字对比度正常
- **暗色主题关键坑**：暗色下 `--ink-*` 色阶必须保持"文字语义"（数值越大越亮），不能简单反转成深色，否则页面里直接用 `--ink-900/700` 作文字的地方会变成深字配深底而看不见；`--bg-*` 才设深色。Dashboard 等页的数据卡图标色原来写死 hex，必须改成 `var(--brand-*)`/`var(--color-*)` 令牌，否则暗色下是白块
- **操作列按钮改轻量胶囊（不是实色）**：表格操作列一行 2-6 个 `link` 按钮，全做实色会变"色块墙"、撑高行高。方案：`.el-table .el-button.is-link` 统一加 `height:26px;padding:0 9px;border-radius:6px` + `color-mix(in srgb,currentColor 9%,transparent)` 浅底 + 22% 半透明细边，hover 改用 16%/34% 并 `translateY(-1px)`。用 `currentColor` 派生 → 自动跟随 primary/danger/success/warning/info 语义色与主题，无需逐类写规则；仅限 `.el-table` 内，不影响表单/卡片文字链接。暗色需补 `--el-color-info/warning` 提亮（#6ea8dc/#e0a94a）保证胶囊对比
- **侧栏菜单信息架构 + 四态体系（阶段一）**：菜单加 `group` 字段（overview/biz/sys），`groupedMenus` 按 `MENU_GROUPS` 顺序渲染、空组自动省略；分组标题 11px 字距 .09em opacity .5，折叠态换成 1px 分隔线。四态规范：默认 `--text-sidebar` + 图标 .72 透明；hover 白 5.5% 底 + 文字/图标全亮；父级展开/含激活子项 白 4% 底 + 白字（不铺实色）；当前项 `color-mix(in srgb,var(--brand-500) 20%,transparent)` 浅胶囊 + 左侧 3px 竖条 + 白字。行高 40/子项 36 紧凑；子项 `padding-left:48px` 对齐父级文字起点（实测父级文字 left=56、图标中心=34），`.el-menu--inline::before` 画 34px 处竖向引导线。深色底自定义 6px 滚动条（静止 8% 白，hover 18%）
- **侧栏细节（阶段二）：徽标 / 品牌区 / 底部工具条**：
  - 品牌区：`radial-gradient` 左上极淡光晕 + 品牌色下边框细线（`::after`，left 18px→right 40% 渐隐）；logo 改 `linear-gradient(150deg)` 三段 + 内高光 + 内圈 1px 白边（玻璃切边感），圆角 10px；品牌名 15.5px/字距 .5px（1px 在大字号上偏散），副标题 8.5px/字距 1.5px/opacity .42
  - 菜单徽标：`badges` 记录 `path -> { n, tone }`，数据在 layout `onMounted` 并行拉取（采购/销售取 pageSize=200 前端按 status 数 DRAFT+SUBMITTED，财务取未核销应收 total，库存取 `stocks/warning` total），整段 try/catch 静默失败——徽标是锦上添花，绝不能因为某个接口超时挡住导航。**语义只由底色承载，数字统一白字**（`color-mix` 34%/42% 语义色做底）：早期用"同色系文字"在 amber/wine 主题暖色侧栏上与底色撞色直接糊掉。展开态数字胶囊 17×16px/10.5px/`font-variant-numeric: tabular-nums`，>99 显示 `99+`；折叠态退化为 6px 圆点（`box-shadow: 0 0 0 2px var(--bg-sidebar)` 切边），中性项用半透明白而非 `--brand-400`（品牌绿会让人误读成"在线"）
  - 徽标让位箭头：`el-sub-menu__title` 的箭头是 `absolute right: 20px`，故标题 `padding-right: 40px !important`（34px 时数字贴箭头太挤）；折叠态 `padding: 0 !important` 权重更高可覆盖
  - 底部工具条 44px：左"服务运行正常"（呼吸光晕 dot，3s opacity 1↔.5）+ 右 `v0.1.0`（10px/opacity .3），折叠态只留居中圆点
  - 演示数据：原库所有单据都是 APPROVED/POSTED、`safety_qty` 全 0，所以徽标与工作台"待审批/预警"卡片一直显示 0。用真实业务接口造数（新建采购/销售草稿 → submit ；`PUT stocks/safety` 把安全线设为现有量+5 触发预警），不要直接 SQL 改状态
- **侧栏阶段三：菜单搜索 + 窄屏抽屉**：
  - 搜索：菜单节点加 `keywords`（拼音首字母，如 cg/yszk），`norm` 去空格小写后匹配 title/path/keywords；父级命中→显示其全部子项，子项命中→只显示命中子项，空组自动省略。命中父菜单用 `watch(search)` + `menuRef.open(path)` 自动展开（直接改 `:default-openeds` 不会随输入更新）；空态 `.menu-empty` 用 `flex:1` 占满剩余空间垂直居中，同时给 el-menu 加 `.is-empty-search { flex:0 0 0 }` 否则它把空态挤到最底部。折叠态用 `.search-collapsed` 图标按钮，点击先展开侧栏再 `nextTick` 聚焦 input；Esc 清空
  - 窄屏抽屉：`NARROW_AT=1100`，resize 监听只在跨越阈值时重置状态；drawer 用 `position:fixed !important` + `transform:translateX(-100%)`（el-aside 的 inline width 必须用 `width:232px !important` 覆盖），遮罩 z-index 2000、抽屉 2001。header 折叠按钮在窄屏变汉堡（`Menu` 图标），brand 区加关闭按钮。**关闭要双保险**：`watch(route.path)` 只覆盖路由变化，点当前页菜单时路由不变，必须再挂 `@select="closeDrawerIfNarrow"` 才能关掉抽屉
  - 浏览器验证：搜索拼音/中文/空态/清空/折叠入口 + 窄屏隐藏/打开/遮罩关闭/跳转关闭/恢复宽屏共 17 项断言全过；8 主题回归 8/8，零 JS 错误
- **业务页统一外壳（列表/单据/报表 阶段三）**：不逐页重写，改「布局层页头 + 路由 meta + 全局 CSS」三处即可覆盖 21 个页面
  - 页头放 `layout/Index.vue` 的 `el-main` 顶部，读 `route.meta.title / desc / hideHeader`；eyebrow 由 path 首段映射（base→基础资料…），右侧显示日期。工作台自带问候条，用 `meta.hideHeader` 跳过，否则出现两个标题
  - 全局壳写 `theme.css`：根卡片同时匹配 `.el-main > .el-card` 和 `.el-main > div > .el-card`（开放平台用 div 包了两张卡，只写前者会漏）；toolbar 用 `gap:10px` + `> * { margin: 0 !important }` 抹掉各页历史 inline `margin-right`，再用 `[style*="margin-left: auto"]` 把主按钮推回右侧、`.count { margin-right: auto }` 处理"共 N 个"这类行；表头 `bg-muted`/12.5px/600、`td padding 9px`、行 hover 用 `color-mix(brand 4%, surface)` 品牌微染；报表指标卡走 `.metrics .el-card` / `.el-card.metric` 渐变底 + 21px 数字
  - **坑：页面 scoped `.toolbar { display:flex; margin-bottom:12px }` 会盖住全局同名规则**（scoped 带 `[data-v]` 权重更高，且后注入）。做法是批量删掉 17 个文件里的单行 `.toolbar {...}` / `.pager {...}`，样式全部收敛到 theme.css；不删就得在全局加 `!important`
  - 顺带清掉 theme.css 里重复出现两遍的 `.el-popper.is-light` 块
  - 验收：21 页页头一致性与无横向溢出 21/21、全菜单回归 21/21（0 业务错误/0 页面错误）、8 主题 8/8、build 通过、0 JS 错误
- **单据弹窗与详情抽屉（阶段四）**：单据录入是全站操作最密集的地方，统一外壳写在 `theme.css`，页面只加语义类名
  - 弹窗：Element Plus 2.14 的 `.el-dialog` 自带 `padding: var(--el-dialog-padding-primary)`，整块被内边距包住，做不了"页眉通栏"效果。解法是把该变量置 0 + `padding: 0`，再让 header/body/footer 各自设 padding，页眉与页脚才有通栏分隔线。页眉 `padding-right: 52px` 给关闭按钮让位，否则长标题会钻到 × 下面
  - 抽屉：EP 默认 `.el-drawer__header` 有 `margin-bottom: 32px` 且底部无边框，必须覆写 `margin: 0` 才能和页身贴合
  - 分节：`.doc-section__title` 用 3px 品牌竖条 + 12.5px/600 灰字 + 可选的 `.count` 计数，替代裸 `<h4>`；明细表的行号列（`type="index"`）让"这是第几行"可见
  - 明细表可编辑态：输入框默认透明无边框，`tr:hover` 才出 1px 描边、聚焦换品牌色环。数据表里塞满输入框时，这样比"每个格子都有框"干净得多
  - 明细行内的删除按钮**不能沿用全局操作列胶囊**（每行一颗红胶囊太吵），用 `.doc-items .el-table .el-button.is-link` 提高权重退回纯文字，仅 hover 有 10% 当前色底
  - 合计条 `.doc-total`：虚线分隔 + 右对齐 + 19px 品牌色金额 + `tabular-nums`，录入时数字不会左右跳
  - 描述列表：EP 的 `.el-descriptions__body .el-descriptions__table.is-bordered .el-descriptions__cell` 权重较高，只写 `.el-descriptions__label` 改不动字号，必须补齐父级选择器
  - 验收：采购/销售订单新建弹窗 11 项 + 详情抽屉 6 项、入库/出库/凭证/盘点/调拨 5 页回归、暗色弹窗对比度检查，全部 PASS；21 菜单回归 21/21、8 主题 8/8、build 通过、0 JS 错误
- **动效与状态（阶段四）**：
  - 页面切换：`<router-view v-slot>` + `<transition name="page" mode="out-in" :key="route.path">`，进入 0.2s 淡入上浮 6px、离开 0.12s 只淡出；`prefers-reduced-motion` 下关掉。过渡类必须写在 `theme.css`（全局），页面 scoped 样式作用不到 transition 类
  - **滚动复位要自己做**：内容滚动容器是 `el-main`，不是 window，vue-router 的 `scrollBehavior` 管不到；在 layout 里 `watch(route.path)` + `nextTick` 把 `mainRef.value.$el.scrollTop = 0`（el-main 的 ref 是组件实例，得取 `$el`）
  - 加载遮罩：`background: color-mix(bg-surface 74%, transparent)` + `backdrop-filter: blur(1.5px)`，修掉暗色主题下一块白雾；spinner 描边走 brand-500
  - 空态：全站列表页的空态其实是 `el-table` 自带的"暂无数据"，不是 `el-empty`（只有工作台/报表用 el-empty）。给 `.el-table__empty-text` 加 `flex-column` + `::before` 的 42px 托盘图标（`mask` + `background: var(--ink-300)` 才能随主题变色，直接 background-image 写死颜色在暗色下不对），`min-height: 168px`
  - 主内容滚动条改 10px 细条，静止 22% 灰、hover 42%，用 `background-clip: content-box` 做内缩
  - 验收：过渡类挂载、切页滚动复位（600→0）、空态图标/字号、暗色遮罩配色、按压反馈规则共 7 项断言；21 菜单回归 21/21、8 主题 8/8、build 通过、0 JS 错误
- **窄屏响应式（≤1100 / ≤900 / ≤640 三档）**：
  - 工作台用 Element 的响应式栅格 `:xs/:sm/:md` 而不是自己写媒体查询：统计卡 `12/12/6`、订单与概览 `24/24/15|9`。注意 `md` 断点是 ≥992，所以 768–991 区间列会堆叠，但 el-col 堆叠后**没有纵向间距**，必须补 `@media (max-width: 991px) { .el-col + .el-col .panel { margin-top: 14px } }`
  - 手机端最近订单表放不下四列，用 `matchMedia('(max-width: 640px)')` 驱动 `narrow`，`v-if` 关掉日期列并把 `size` 降为 small；不要用 CSS 隐藏单元格，el-table 是 fixed 布局，隐藏 td 会留下 colgroup 空列
  - 顶栏精简：隐藏 `crumb-root`/`crumb-sep`（只留当前页名）、环境徽标、分隔线、用户名，header 64→56px；页头隐藏右侧日期
  - 弹窗与抽屉宽度来自 inline style（`width: 880px` / `size="600px"`），窄屏必须 `width: calc(100vw - 24px) !important` / `width: 100% !important` 才压得住；页脚两个按钮 `flex: 1` 等分
  - **固定操作列在手机上是灾难**：300px 的 `fixed="right"` 会盖住 390px 屏的 4/5，只剩单号可见。做法是 `@media (max-width:640px) .el-table-fixed-column--right { position: static !important }` 让它随表滚动，一行全局 CSS 修好 14 个列表页
  - 弹窗里的 `el-col :span="12"` 在 366px 宽下每列只剩 90px（下拉框显示"选…"），窄屏统一 `flex: 0 0 100%` 让它整行堆叠
  - 登录页品牌墙 <900px 隐藏后只剩裸表单，补了一个 34px 品牌标记 + 名称的 `.mobile-brand` 行，别让窄屏失去品牌感
  - 验收：390/768 两档 7 页审计无横向溢出，手机端侧栏抽屉开合与跳转收起、弹窗贴边、抽屉整屏、分页居中、表单单列共 14 项断言全过；宽屏 21 菜单 21/21、8 主题 8/8、单据弹窗 21 项、build 通过、0 JS 错误
- **偏好面板（配色 + 密度 + 圆角）**：
  - 三项正交，各自一个 html 属性：`data-theme` / `data-density` / `data-radius`，分别持久化到 `erp-theme` / `erp-density` / `erp-radius`，`store/theme.ts` 的 `init()` 一次写全
  - 密度不写媒体查询、不给每页加类名，走 **`--d-*` 令牌**（`--d-card-py/-px/-pb`、`--d-th-py`、`--d-td-py`、`--d-cell-px`、`--d-toolbar-gap/-mb`、`--d-form-mb`、`--d-dialog-py/-px`、`--d-menu-h/-submenu-h`），`:root` 是标准档，`html[data-density="compact|loose"]` 覆盖。theme.css 里原本写死的 `padding: 18px 20px 20px` 全部改成引用令牌，否则动了 store 页面没反应
  - **`standard` 不复写属性块**：让 `data-density="standard"` 直接落回 `:root` 默认值，避免三份数值互相漂移（改标准值只改一处）
  - 圆角只缩放 `--radius-sm/md/lg/xl` 四个刻度（sharp 3/6/9/12、标准 6/10/14/20、round 10/14/20/26），`--radius-pill` 不动
  - 选择器写成 `html[data-radius="sharp"]`（0,1,1）而不是 `[data-radius=...]`（0,1,0）：后者与 `:root` 同权重，只靠源码顺序取胜，容易被后续插入的块破坏
  - 侧栏菜单行高也接令牌（40/36 → 紧凑 34/32、宽松 44/40），否则紧凑模式下侧栏明显比内容区松；改行高不影响子项引导线，因为它用 `top/bottom` 定位而非算高度
  - 分段控件的预览是纯 CSS：密度用三条 2px 横线 + gap 1.5/3.5/5.5 表达行距，圆角用 15px 描边方块 + radius 1/3.5/6；不要用图标库，尺度过小会糊成一团
  - 面板宽度 300px（4 列色卡 × 8 套），手机端实测 left 34 / right 334 / vw 390 不越界
  - 验收：偏好面板 13 项（默认值、面板结构、三档密度实测行高 49→41→57、卡片内边距 20→14、圆角 14→9/20、刷新保持、恢复默认、暗色+紧凑叠加）+ 侧栏行高 4 项 + 手机面板 1 项全过；21 菜单 21/21、8 主题 8/8、单据弹窗 21 项、窄屏 11 项、build 通过、0 JS 错误
- **偏好上云（账号级）**：
  - `sys_user` 加 `pref_theme / pref_density / pref_radius` 三列（V17 迁移，带 DEFAULT 与 COMMENT），`SysUser` 实体加同名字段（`map-underscore-to-camel-case` 已开，无需 @TableField）
  - `GET /auth/me` 增 `prefs` 对象；`PUT /auth/preferences` 三项都可只传其一（null = 不改），靠 MyBatis-Plus 默认 NOT_NULL 策略只更新非空列，**不会覆盖 password**；取值走服务端白名单，脏值返回 10001 而不是写库
  - 前端优先级：**账号 > 本机缓存**。`init()` 先用 localStorage 避免闪烁，`/auth/me` 回来后用 `applyAccount()` 覆盖；`applyAccount` 用 `suppressPush` 抑制回写，否则会和防抖推送形成自激
  - 变更回写 400ms 防抖 + **动态 import `@/api/auth`**：`request.ts → router → layout → store/theme` 是一条真实存在的模块环，静态 import 会让 store 在 router 初始化前被求值
  - 未登录（登录页）不发请求；回写失败静默——本地已生效，不该弹错
  - 测试注意：账号偏好变成**跨测试共享状态**，`themes2/prefs/pref-sidebar` 三个脚本开头都要调 `resetPrefs()` 重置为 forest/standard/standard，否则第二次运行起点是上一次跑完的暗黑+紧凑
  - 验收：新设备登录自动套用账号偏好、面板改动防抖成 1 个请求、写回后端、换上下文（模拟另一台机器）仍生效、清本地缓存后刷新从服务端恢复、未登录不发请求，8 项断言全过；SQL 核对 `password` 长度 60 未被覆盖；21 菜单 21/21、8 主题 8/8、偏好 13 项、单据弹窗 21 项、窄屏 11 项、build 通过
- **列表页骨架屏**：
  - 挂在 `el-table` 的 **`#empty` 插槽**里，而不是另起遮罩：无数据且在加载时插槽才渲染，有数据时 Element 不渲染该插槽，天然不会和 `v-loading` 打架
  - 组件 `components/TableSkeleton.vue`，纯 CSS shimmer（`background-position` 动画，不用 JS 计时器），`prefers-reduced-motion` 下停止；在 `main.ts` 全局注册，省掉 16 个列表页的重复 import
  - **骨架行高必须等于真实行高**：`calc(var(--d-td-py) * 2 + 31px)`（标准 49 / 紧凑 41）。先写成 +20px 时实测 38px，数据回来表格整体往下跳一截，是肉眼可见的抖动
  - 骨架态要让位给遮罩：`.el-table:has(.tbl-skel) .el-loading-mask { background: transparent; backdrop-filter: none }` + `spinner { display: none }`。否则 74% 半透明遮罩把骨架压成一片灰，还叠着一个多余的转圈；遮罩保留透明是为了继续拦点击
  - 空态与骨架互斥：`.el-table__empty-text:has(.tbl-skel)::before { display: none }`，否则托盘图标会跟骨架叠在一起
  - 批量插入避坑：脚本按 `<el-table[^>]*v-loading="loading"` 定位主表，但找「起始标签」时不能用 `<el-table` 前缀匹配，否则会命中 `<el-table-column`，算错缩进（本次先错了一次，用 `^\s*<el-table(?=[\s>])` 修正）
  - 暗色下骨架条改用 `color-mix(in srgb, var(--ink-400) 38%, var(--bg-muted))`：`ink-300` 在暗色主题是深灰，混出来几乎看不见
  - 验收：骨架 7 行 × 6 列 = 42 条、行高 49px 与真实行一致、紧凑下 41px、铺满空态块、无托盘图标叠层、数据回来即消失、空表仍显示托盘图标与文案，9 项断言全过；21 菜单 21/21、8 主题 8/8、偏好 13 项、单据弹窗 20 项 + 凭证抽屉 3 项、窄屏 11 项、build 通过、0 JS 错误
- **提交态收口（写操作防重）**：
  - 新增 `src/utils/actionLock.ts`，模块级 `locks` 记录 `动作:行ID`，`rowLocked(action, fn)` 包装以行对象为首参的异步处理函数（透传 doAction 的 API 函数与成功文案），`runLocked(key, fn)` 给非行操作加锁；`isBusy(key)` 供模板绑定
  - **锁必须覆盖 confirm → 请求 → 列表刷新整段**：行操作是 `el-button link`，连点时第二次点击会在 confirm 关闭后继续进入处理函数；只在请求处加锁不够。模板 `:loading="isBusy('xxx:' + row.id)"` 给出视觉反馈，函数入口再判一次锁——`dispatchEvent` 能绕过 disabled，靠按钮不够
  - 覆盖页面：基础资料/盘点/调拨/出入库/订单/凭证冲销/发票作废/应用重置与启停/角色删除/订单状态流转；各自保存到 `saving` 的入口补 `if (saving.value) return`，登录同理
  - 保存后统一 `await load(pageNum.value)`：盘点/调拨/入库/出库原来写死 `load(1)`，在第 N 页编辑保存后会跳回第一页
  - 验收：21 菜单 21/21（0 业务错误/0 JS 错误）、表单保存/订单提交/删除各双击只发 1 次请求且按钮显示 loading、8 主题 8/8、密度三档行高 41/49/57、圆角、骨架、单据弹窗分节合计、窄屏 390px 无溢出 + 固定列静态，`vue-tsc` + build 通过
  - 测试坑：`page.route` 延迟 handler 未全部结算时 `browser.close()` 可能挂住，脚本最后直接 `process.exit()`；密度行高要在采购订单页测（49/41/57），BaseList 行内容更高（65/57/73）是历史内容撑高，不是密度令牌失效
- **数字与金额显示规范**：
  - 新增 `src/utils/format.ts`：`money/qty/price` 统一用 `Intl.NumberFormat('zh-CN')` + `minimumFractionDigits === maximumFractionDigits` 产出千分位和固定小数；`Number.isFinite` 兜底 null/NaN。`main.ts` 全局挂 `$money/$qty/$price`，`env.d.ts` 里补 `ComponentCustomProperties` 声明，模板直接用，不用 20 个页面逐个 import
  - 金额与两位小数量走 `$money`，成本单价等四位精度走 `$price`；各页 local `money()/num()` 改为 import 工具函数。表格数字列补 `align="right"`，`.el-table .cell` 与指标卡已有 `tabular-nums`，新增 `.dashboard .stat-value/.ov-row b` 只补等宽字体，**不要**并进 `.metrics .value` 规则（那条会覆盖字号/颜色）
  - 批量替换坑：`\bremaining\.toFixed(2)` 会命中 `item.remaining.toFixed(2)`，把 `item.` 留下来变成 `item.$money(remaining)`（TS 直接报错）。改动态表达式要先确认完整前缀，修完用 `grep -rn '\.\$money'` 复查
  - 单据详情里的「单价」本来就是两位小数（订单口径），四位小数只用于库存成本价列；别拿订单抽屉去断言四位
  - 验收：金额 `¥ 1,088.00`、合计条同口径、右对齐、无裸数字、成本价 `¥ 10.8824`、数量两位小数、21 菜单 21/21 + 9 项金额断言 + 37 项防重回归 + 18 项主题/密度/骨架/窄屏回归、`vue-tsc` + build 通过、0 JS 错误
- **密码闭环（BCrypt 纠正 + 改密/防枚举）**：
  - **BCrypt 早已接入，之前记的「明文密码遗留」是误判**：`PasswordConfig` 全局 `BCryptPasswordEncoder` bean，`AuthController.login` 用 `matches()`，`DataInitializer` 用 `encode()` 建 admin，`SysUserController.create` 用 `encode()`、`update` 置 password=null 走独立改密。集成测试日志实测库里是 `$2a$10$...` 60 位哈希
  - 真正缺口：`SysUserController.update` 注释说"密码走独立修改接口"但该接口不存在。补 `PUT /auth/password`（`ChangePasswordRequest`：oldPassword/newPassword，@Size 8-64 + controller 校验字母+数字复杂度）：校验原密码 → 新旧不同（BCrypt matches 明文）→ 强度 → `encode()` 后 MyBatis-Plus NOT_NULL 只更新密码列（不覆盖偏好）。新增错误码 WEAK_PASSWORD 20003 / SAME_PASSWORD 20004
  - **登录防枚举**：`user == null` 原来抛 20001「用户不存在」，与密码错误的 20002 有差异可被枚举；统一改为抛 20002，PASSWORD_ERROR 文案改「用户名或密码错误」。`ErrorCode.USER_NOT_FOUND` 保留给 `/me` 等已登录场景
  - 前端：顶栏下拉原来有「个人设置」command=profile 但 `onCommand` 无分支（点了没反应），改成「修改密码」弹窗（原密码/新密码/确认，前端强度与一致性校验 + `runLocked` 防重）。**调用处必须 catch**：request 拦截器已弹错误提示并 `Promise.reject(body)`，不 catch 会产生未处理的 rejection（浏览器 pageerror，reject 的 body 对象打印成 "Object"）
  - 验收：后端 6 项集成测试（登录成功/错密/改密全流程/原密码错/弱密码/新旧相同/长度不足/防枚举）全过；浏览器 13 项（弹窗/各校验分支/双击只发 1 次/新密码可登录/偏好未覆盖/还原）全过；回归 18+9+37 项、`vue-tsc` + build 通过、0 JS 错误
  - 测试坑：浏览器脚本里 `fetch` 用绝对跨端口 URL（`http://127.0.0.1:18080`）会被 CORS 拦成 "Failed to fetch"，必须用相对路径 `/api/v1/...` 走 Vite 代理；改密测试**必须在 finally 还原密码为 admin123**，否则污染后续所有用 admin123 登录的回归脚本

**关键坑（新增）：**
- **Long ID 必须 JSON 序列化为字符串**（JacksonConfig）：雪花 ID 超 JS MAX_SAFE_INTEGER，前端精度丢失导致 ID 传错
- **单据实体字段与 DDL 必须逐列核对**：V5 漏了 inv_transaction.trans_time 导致入库审核 500（已 V6 补列）
- **超收/超卖校验要在创建与审核两处都做**：两张草稿同时排队时先审先得，防止累计超收
- **所有继承 BaseEntity 的实体，DDL 必须有对应列**：V8 漏了 inv_check/transfer 头表的 version（V9 补）和明细表的 status（V10 补），导致创建/审核 500；建表后逐列对照 BaseEntity：id/tenant_id/doc_no/status/version/created_by/created_time/updated_by/updated_time/deleted/remark
- **开票不要重复生成收入/成本凭证**：V13 发票只更新 invoiced_amount，收入与成本已在销售出库审核时记账；若未来接入税务接口，应额外设计销项税/进项税凭证，不能重复挂 6001/6401
- **开放平台是两条独立 SecurityFilterChain**：`/api/v1/open/**` 走 @Order(1) 的 HMAC 链，其余走 @Order(2) JWT 链；主链也要 permitAll 该路径，否则签名过滤器永远不会执行
- **sys_open_app 是全局表，必须加入租户忽略清单**：签名认证阶段尚未有租户上下文，只能先按 app_key 跨租户查应用，再显式设置 `TenantContext`；管理端所有查询必须手动校验 tenant_id
- **签名 PATH 含 `/api/v1`，且时间戳是毫秒**：客户端易把 BASE_URL 与 PATH 重复拼接或误用秒级时间戳；联调先用 `/ping` 排查
- **AppSecret 不可哈希存储**：HMAC 校验需要原文，因此使用 AES-GCM 加密落库；生产必须设置 `YICHEN_OPENAPI_MASTER_SECRET`，更换主密钥后需重置全部应用密钥
- **库存周转已不是近似口径（V18 起）**：新增 `inv_stock_daily` 日结快照，周转率分母用期间平均库存（前向填充按天求均值）；仅区间内无快照的物料回退期末库存近似并标「近似」。快照是统计表，捕获/回补失败静默，绝不能影响库存业务；定时任务因无租户上下文被刻意排除
- **幂等键放请求体不放 header**：写接口把 `idempotencyKey` 放进 body，使其天然被 `SHA256(BODY)` 纳入签名防篡改；签名过滤器把 bodyHash 通过 request attribute 透传给 service 作为幂等指纹。幂等（业务语义，长期）与 nonce（传输层，10 分钟）职责分离
- **写接口幂等记录必须和业务同事务**：库存不足时整单回滚，幂等记录一并回滚，客户端可用同键同内容重试；否则会留下 PROCESSING 死锁记录
- **测试脚本单号断言不要写死 `00` 前缀流水**：`^XX[0-9]{8}-00[0-9]+$` 在流水到 010 后必然失配，统一用 `-[0-9]{3,}$`

**待办清单（体验 / 工程加固，2026-12-15）：**
- [x] 用户管理页（sys:user）—— 权限 / 筛选 / 角色分配 / 重置密码 / 启停保护（提交 `8d0226d`）
- [x] 工作台骨架屏 —— 去掉整页遮罩，按真实布局占位（提交 `cde924f`）
- [x] 表单校验样式统一 —— `theme.css` 静态占位 + 警示色分主题（提交 `e1f2b4f`）
- [ ] 列表导出 CSV：新增 `utils/export.ts`（UTF-8 BOM / 表头 / 金额数字格式）+ 常用列表页导出按钮（小到中）
- [ ] 分页与筛选同步：`page-sizes=[10,20,50,100]`，筛选条件与页码同步到 URL query，刷新 / 后退可还原（小到中）
- [ ] 核心业务集成测试：采购订单状态机 / 库存增减 / 凭证借贷平衡（中）
- [ ] 操作审计日志：`sys_oper_log` 表 + 切面记录写操作 + 查询页（大）
- [ ] 组织架构页（sys:org）：V1 已有 `sys_org` 表且用户带 `orgId`、V2 有 `sys:org` 权限种子，但缺后端 CRUD 与前端页（中）

> 约定：完成一项就把对应 `[ ]` 改为 `[x]` 并补提交号 / 验收摘要；新增页面或接口同步补测试与「当前进度」条目。

**下一步（按顺序）：**
1. 税务集成（电子发票平台对接与税费凭证，需确认服务商接口）
2. MES 二期扩展：工单完工回传增加质检状态、BOM 倒冲领料（复用写接口 + 新单据类型）
3. 快照按仓库/批次维度细化（当前只按物料跨仓汇总）；大表场景考虑日报汇总表替代查询时回补

**MVP 验收标准**：跑通「销售下单 → 采购入库 → 开票 → 自动记账 → 出报表」。

## 8. AI 开发工作流约定

1. 改完代码**必须验证**：后端 `mvn -q clean package`（含测试），前端 `npm run build`
2. 涉及新表：Flyway 新增 `V<N>__<描述>.sql` + 同步更新测试 schema.sql
3. 新增接口用 curl 做真实回归（服务可用 H2 外挂方式启动，见下）；不要只依赖 MockMvc
4. 单据类新表：头表带 `doc_no`（编号规则 `<前缀><yyyyMMdd><4位序号>`）、状态机字段 + 审核接口
5. 提交信息格式：`<模块>: <做了什么>`（如 `base: 物料管理 CRUD`）

### H2 外挂启动方式（无 Docker 时做接口测试）
```bash
java -Dloader.path=~/.m2/repository/com/h2database/h2/2.3.232/h2-2.3.232.jar \
  -cp yichen-erp-admin/target/yichen-erp-admin-0.1.0-SNAPSHOT.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  --spring.datasource.url="jdbc:h2:mem:demo;MODE=PostgreSQL;DB_CLOSE_DELAY=-1" \
  --spring.datasource.driver-class-name=org.h2.Driver --spring.datasource.username=sa --spring.datasource.password= \
  --spring.flyway.enabled=false --spring.sql.init.mode=always \
  --spring.sql.init.schema-locations="file:$PWD/yichen-erp-admin/src/test/resources/schema.sql"
```
