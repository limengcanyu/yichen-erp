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
   **唯一例外**：Flowable 引擎自己的 47 张表（`act_` 39 张 + `flw_` 8 张）由引擎 `database-schema-update=true` 自建自升级，不进 Flyway（理由见 `docs/approval-workflow-design.md` §4.3）。除这两个前缀外，任何新表一律写迁移脚本。
5. **设计对标主流**：对象、术语、单据语义对齐 SAP / Oracle / 用友 / 金蝶 / Odoo（映射表见姊妹项目 `yichen-mes/docs/benchmark-alignment.md`），只对齐中小企业的核心流程，不追功能广度与配置化；
6. **所有业务实体继承 `BaseEntity`**（id 雪花、tenant_id、version 乐观锁、审计字段、deleted 逻辑删除）。

## 2. 技术栈

| 层 | 技术 | 版本 |
|----|------|------|
| 后端 | Spring Boot + Spring Security + JWT(jjwt) | 3.2.5 |
| ORM | MyBatis-Plus | 3.5.5（不要升级到 3.5.17+，见踩坑） |
| 工作流 | Flowable（引擎执行 + 自建规则层；M30 引擎/8 类单据接入/前端已交付） | 7.0.0 |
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
├── yichen-erp-workflow/       # 工作流：Flowable 执行引擎 + 审批规则/实例桥接（M30 引擎、单据接入、前端全交付）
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
- 错误码分段：**10000-19999 通用**（10001 参数、10002 未登录、10003 无权限、10004 不存在、10005 系统错误）、**20000-29999 平台**（20001 用户不存在、20002 密码错误）、**30000-39999 业务**（30001 库存不足、30002 单据状态、30003 凭证不平衡、30004 会计期间已关账）、40000+ 集成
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

# 4. 测试（跑真实 PostgreSQL 18，需要 Docker Desktop 已启动）
mvn test    # Testcontainers 起库 + Flyway 建表，跑完自动销毁
```

**端口规划（本机有多个项目共存，全部只绑 127.0.0.1）**：
| 服务 | 端口 |
|------|------|
| PostgreSQL | 15432（容器内 5432） |
| Redis | 16379（容器内 6379） |
| MinIO | 19000 API / 19001 控制台（镜像未拉取） |
| 后端 | 18080 |
| 前端 | 5173 |

- **一键部署（Docker 全栈）**：`cp .env.example .env` 改密码密钥 → `./deploy.sh up`（构建后端+前端镜像、起 PG18/Redis/Nginx、等健康、打印地址）；前端 8080、后端 18080。生产栈用 compose 项目名 `yichen-erp-prod` + 数据卷 `pgdata-prod`，与开发容器互不影响；子命令 `down/reset-db/ps/logs/build`。设计见 `docs/deploy-design.md`
- Flyway 启动时自动执行迁移；**测试也跑同一套 Flyway 迁移**（Testcontainers 起 `postgres:18-alpine`），没有第二份测试 DDL——加表只需写一个 `V<N>__*.sql`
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
15. **`sys_org` 必须补 `doc_no`**：实体继承 `BaseEntity` 后 MyBatis-Plus 的默认查询会 SELECT 全部映射列，V1 的 `sys_org` 没有 `doc_no` 直接 500（`Unknown column`）。V20 已补列，与 V2 给 `sys_role` 补 `doc_no` 同因——**新建继承 BaseEntity 的实体前，先对一遍 DDL 列**
16. **`updateById` 会跳过 null，清空字段要显式 set**：组织页把子节点改成根节点（`parentId=null`）时 `updateById` 静默不生效，必须再补一次 `lambdaUpdate().set(列, null)`；备注同理
17. **逻辑删除会让「当天单号最大值」回退，下一张单直接撞唯一索引**：`BaseMapper` 查询带 `deleted = false`，删掉当天最后一张 `PR` 后 `max(doc_no)` 又指回上一条，而 `uk_pur_requisition_doc_no` 不区分 `deleted`，insert 直接 `DuplicateKeyException`（M11-D 加「驳回单可删」后第一次踩到）。单号生成必须走自定义 `@Select`（如 `PurchaseRequisitionMapper.selectMaxDocNoIncludeDeleted`）把已删行算进去；其它按 max 生成的单据（PO/MI/MO…）同样有此隐患，改到哪张查哪张
18. **作废（关闭）与删除是两个层次，别混着放开**：`close` 放开到 `SUBMITTED/APPROVED/CONVERTED`，`delete` 只放开到 `DRAFT/REJECTED`——已提交的单据必须在台账里留痕，否则审计追不到。状态守卫的报错文案要按状态分开写（草稿请直接删除 / 已关闭请勿重复），统一一句「不允许关闭」会让用户没法处理
19. **开放平台 GET 的 query 值在签名串里要 URL 编码（逗号 → `%2C`）**：`OpenApiSignatureFilter.canonicalQuery` 对 key/value 做 `URLEncoder.encode` 后按 key 排序。手工脚本调 `docNos=A,B` 若传裸逗号，服务端按 `docNos=A%2CB` 算签名，必然 401「签名不匹配」——先怀疑编码，别急着换密钥。MES 客户端 `ErpOpenApiClient.canonicalQuery` 已自动编码
20. **`mybatis-plus.log-impl` 不能用 `StdOutImpl`**（M30 起已改 `Slf4jImpl`）：`StdOutImpl` 绕过日志框架直接打 stdout，任何走 MyBatis 的东西都会被看见——Flowable 的 async executor 每 10 秒轮询 `ACT_RU_JOB`，直接把启动日志刷成几万行。开发期要看 SQL 用 `--logging.level.com.yichen.<模块>.mapper=DEBUG`，不要改回 `StdOutImpl`
21. **Flowable 7 的表不止 `ACT_*`，还有 8 张 `flw_*`（event registry），且它们是 Liquibase 建的**：changelog 表叫 `flw_ev_databasechangelog`。集成测试基类清表时若只排除 `act_` 前缀，会清掉 changelog 却留下 `flw_event_deployment` 等实体表，第二个 Spring 上下文重放 changeset 报 `relation "flw_event_deployment" already exists`，**表现为几十个测试类集体 error**。排除规则：`act_ / flw_ / databasechangelog` 三前缀
22. **Flowable 的流程定义必须按租户部署**：`repositoryService.createDeployment().tenantId(String.valueOf(tenantId))`，少了它 `startProcessInstanceByKeyAndTenantId(key, bizKey, tenantId)` 直接报 `Process definition with key ... and tenantId ... was not found`（spike 第一轮 3 例挂 2 例就是这个）
23. **审批链不需要 async executor**：`flowable.async-executor-activate=false`。只有 `userTask` 的流程开了它纯属每 10 秒空转查一次 `ACT_RU_JOB`；将来要用边界定时器/异步 service task 再打开
24. **唯一索引只能挡「索引键完全相同」，挡不住「业务上的区间重叠」**：M30 审批规则索引是 `(tenant_id, biz_type, source, min_amount, COALESCE(max_amount, 999999999999.9999), priority)`。实测：两条完全相同的 `[0, NULL)` 会被拒；但 `[0, NULL)` 和 `[5000, NULL)` **都能插进去**（`min_amount` 不同 → 键不同），而它们对一笔 8000 元的单会同时命中。凡是「区间/范围」类配置（价格阶梯、金额门槛、折扣区间），唯一索引只作并发兜底，**重叠必须应用层校验**：`max(a.min, b.min) < min(a.max, b.max)`，NULL 当 +∞
25. **`sys_approval_link` 的「一单只能有一个在途流程」靠部分唯一索引，不能靠先查后插**：`(tenant_id, biz_type, biz_id) WHERE status='RUNNING' AND deleted=FALSE`。Flowable 只知道流程实例，不知道「哪个业务单已经开始审批」，`businessKey` 上的查询在并发下两个请求会同时通过检查
26. **本机 Java 25 上 Mockito 的 inline mock 会连 Spring 上下文一起弄挂**：`@MockBean ApprovalCallbackRegistry` 直接报 `Mockito cannot mock this class ... Could not modify all classes [class java.lang.Object, ...]`，17 个用例全部 error 且看不出根因（外层只有 `ApplicationContext failure threshold exceeded`）。要记记录型依赖时用 `@TestConfiguration` + 一个真实现记录类，别跟 Mockito 较劲
27. **`sys_role` 不在租户忽略清单里**：`sys_user_role` / `sys_role_permission` 在，`sys_role` 不在，所以 `SysRoleMapper.selectById` 会被拼上 `tenant_id = ?`。测试里造角色必须写 `tenant_id=1`（V2 种子的 ADMIN 就是 1），写 0 会让「角色存在但查不到」，表现为规则保存时报「第 N 步的角色不存在」
28. **测试里不能用真机的雪花 id**：`@SpringBootTest` 跑的是 Testcontainers 空库，admin 用户 id 每次建库都不同、业务角色（WAREHOUSE 等）根本不存在。要用 `SELECT id FROM sys_user WHERE username='admin'` 现查，角色自己造（幂等 `INSERT ... WHERE NOT EXISTS`）；`sys_role` 在 KEEP 清单里，跨用例不会清
29. **「引擎 → 回调注册表 → 回调 → 业务 Service → 引擎」是天然构造环，只能懒解析**：M30 步骤 4 把注册表写成构造注入 `List<ApprovalCallback>`，一启动就 `BeanCurrentlyInCreationException`（13 例全挂、报错链 7 层长、最底层是 `approvalEngineImpl`）。改成注入 `ObjectProvider<ApprovalCallback>`，把 `orderedStream()` 推迟到第一次 `require()`（审批走到最后一步），启动期一律不碰回调。**这类「回调/扩展点注册表」在 Spring 里默认就该懒解析**，否则只要有一个扩展实现依赖回来就炸
30. **测试里的假回调必须换一个只存在于测试的 bizType**：真实 8 类单据都注册了 `ApprovalCallback` 后，`ApprovalEngineTest` 继续用 `PURCHASE_ORDER` 会「审批回调重复注册」启动失败。改用 `TEST_APPROVAL`，权限码取 `ApprovalSupport.auditPermission` 的 `unmapped:TEST_APPROVAL`（任何角色都拿不到 = 未知类型谁也审不了，语义正好）
31. **`approve` 的适用范围按「单据形状」分两档，测试造数必须分清**：PR/PO/SO 的 `markApproved` 只接受 `SUBMITTED`（必须 `submit` 再 `approve`）；入库/出库/盘点/调拨/状态转移的 `markApproved` 额外接受 `DRAFT`（老链路一跳）。写成「对 DRAFT 单直接 approve」会得到「单据状态为 DRAFT，不允许流转到 APPROVED」，看起来像接入把状态机改坏了，其实是用例不符合单据形状。另外出库/入库这类「首次点审核＝发起」的单据，**发起人不能再当审批人**（C7 会拦成 10003），测试里发起用提交人账号、审批用另一账号
32. **删角色的测试不能借「本类共用角色」**：`sys_role` 在测试基类 KEEP 清单里（跨类不清），`@BeforeEach` 的按 code 幂等插入遇到「已逻辑删除的行」会跳过插入、也不会把 `deleted` 改回来。所以「删角色」的用例必须自己造一个**专用临时角色**（独立 code），否则跑完后本类其他用例的审批人会变成「角色已删」。同理：任何「删除/停用共享主数据」的测试都先问一句「别的用例还依赖它吗」
33. **浏览器回归点 `el-select` 的选项，必须挑「可见的那个下拉」**：Element Plus 的下拉是渲染到 body 下的 popper，页面上会同时挂着多个 `.el-select-dropdown`（之前打开过的、别的字段的），按 `.el-select-dropdown__item` 全局取第一项会点到别的字段——表现为「字段看着已选、保存却报没选」（M30 前端回归就卡在「每一级都要选择审批角色」）。用 `getBoundingClientRect().height > 0` 过滤可见下拉再取项；另外 `el-message-box` 的校验提示在 `.el-message-box__errormsg`，不在 `.el-message`

34. **「处置 / 结案」类动作会把当时的账面数定格进凭证，之后相关的反做动作就必须拦住**：M39 报废凭证把「当时的累计折旧 475」记进 1602，事后反计提该期会把卡片累计折旧改小、与已出的处置凭证对不上。`FixedAssetService.rollbackDepreciation` 因此先查该期折旧行对应的资产是否已 `DISPOSED`，有就抛 `30002` 并点名资产编号。**这类守卫必须放在「删除任何行之前」**——测试断言折旧行仍在、凭证仍未被逻辑删除。凡「先记账后允许反做」的设计都先问一句「反做会不会让已出的另一张凭证失真」
35. **凭证每条分录必须有且仅有一个正数金额，金额为 0 的分录会被 `FinanceService.post` 拒掉**：M39 报废一台从未计提的资产时累计折旧为 0，第一版拼了一条「借 1602 0.00」→ 报「每条分录的借方或贷方必须有且仅有一个正数金额」（16 个用例只挂这 1 个）。凡「按余额拼分录」的地方（报废、清理、冲销、结转）都要 `signum() > 0` 才加行
36. **「总额 ÷ 期数」的摊销，最后一期必须取剩余而不是 `min(月额, 剩余)`**：原值 1000 / 残值 100 / 7 期，月额 128.5714，提满 7 期只有 899.9998，0.0002 永远挂在账上。判据用「已提月数 + 1 >= 使用月数」直接取 `remaining`。折旧、摊销、分期确认都有这个尾差，`FixedAssetTest.lastPeriodAbsorbsRemainder` 锁死
37. **`update(entity, wrapper)` 不触发 `MetaObjectHandler`**：`assetMapper.update(null, new LambdaUpdateWrapper<FinAsset>()...)` 能一次 set 全字段（可空字段传 null 就是真清空，正好绕开坑 16），但 `updated_time` / `updated_by` 不会自动填，必须在 wrapper 里显式 `.set(FinAsset::getUpdatedTime, LocalDateTime.now())`
38. **弹窗列宽是定值就要算总和**：M39 折旧弹窗 760px 装 7 列（合计 840px）时最后一列「凭证号」被挤出可视区，截图上看像少了一列；拉到 880px 后 `PZ20261221-036` 仍折行，最后把期间/金额列各收窄 6~10px、凭证号给到 152px 才一行放下。`min-width` 不会自动压缩定值列，别指望它
39. **成本重估的 `trans_type` 是 `COST_ADJ` 不是 `ADJUSTED`**：`InvCostAdjustService:127` 写入的是 `COST_ADJ`，而测试早年沿用 `ADJUSTED`、报表名称表也只登记了 `ADJUSTED`——真机明细账会把重估行显示成原始码。凡按 `trans_type` 分支的地方（中文名、记账范围白名单）都要认 **`COST_ADJ`**；测试里手写 `ADJUSTED` 会造出「生产永远不会产生的类型」，让白名单静默漏算。同批还有 `MES_OUT`（实际值，原来登记的是 `MES_ISSUE`）、`TRANSFER_IN/OUT`、六个状态转移 `*_TO_*`
40. **「已记账业务」与「未记账业务」必须分开对账**：只有采购入库、销售出库、成本重估三处进 1405；**M41 前 MES 完工入库/领料出库、M42 前盘点盈亏与手工库存修正只改库存不改总账**（M41 后生产两类记账、M42 后盘点/修正记账，**只剩调拨与状态转移未记账**——它们成对 ±金额、合计恒 0）。直接拿「1405 余额 − 流水回放」当对账差，正规账套会长期显示「不平几千」（真机是 −4,837，其中 3,941 属于这一类），财务看不出哪笔是真问题。M40 用 `BOOKED_TRANS_TYPES` 白名单拆成 `bookedAmount / unbookedAmount / bookedVariance`，判定只看 `bookedVariance`。**给某类业务补记账时，这个白名单必须同步加类型**（M41 生产、M42 盘点/修正各加过一批），否则补了账反而变成「不平」；**且白名单与补账要同批上线**，顺序是「先补账、再改白名单」——真机实证见坑 47
41. **SQL 里 `HAVING` 过滤行集、又在 Java 里做汇总，会让展示口径和汇总口径错位**：M40 估值表原本让 SQL `HAVING total_qty <> 0` 滤掉已发完批次，结果 `totalAmount`（全量）与 `bookedAmount`（只算表格行）差 146 元（已发完批次里「只出了货、没入库」的测试流水被漏掉）。规则：**过滤只影响展示、汇总一律全量**；要么全在 SQL 做、要么全在 Java 做，不要一半一半
42. **两个金额判「是否相等」时，容差要按界面显示精度取，不能按字段精度**：结存金额与成本单价都是 4 位小数，多批次「入库取整 + 出库累加」会留厘级尾差（真机 0.004），阈值写 `0.0001` 就判成「账实不符」，而界面 `money()` 只显示两位 → 弹出「金额差 ¥0.00」的警告条，用户看到的就是结论自相矛盾。阈值取 **0.01（1 分钱）**
43. **宽表的定宽列要按可用宽度算总和，长编码列配 `show-overflow-tooltip`**：M40 估值表 11 列定宽合计 1106px，最右「结存金额」直接挤出可视区（与坑 38 同款）。`MES-E2E-001` 这种 12 字符编码在 112px 列里会折成两行，加 `show-overflow-tooltip`（省略号 + 悬浮全称）比硬把列拉宽更好——拉宽又会挤掉下一列

44. **补账类接口不能把「带符号金额」直接传给凭证 poster，方向会被翻两次**：`ProductionVoucherPoster` 用 `debitStock = receipt == (amount.signum() > 0)` 判方向，而补账的 SQL 已经用 `SUM(CASE WHEN quantity>0 THEN cost_amount ELSE -cost_amount END)` 算出了带符号净额。第一版 M41 补账直接把净额传下去 → 领料出库的 1405 分录写成借方。真机症状：`glAmount` 多涨 7,190.9912（正好是 MES_IN/MES_OUT 两类绝对值之和），`bookedVariance` 从 −1,579.04 翻成 +5,611.95。**规则：poster 收「正数金额 + 方向布尔」，一切带符号的净额在调用前必须 `abs()`**，方向只由业务语义（入库/出库）决定。凡「先聚合再记账」的地方（核销补账、生产补账、折旧补提）都适用

45. **补账的「0 金额」必须单列计数，不能算进 `posted`**：M41 补账第二次跑显示 `posted 3`，看着像重复记账，查明是 3 条 `MES_IN` 金额为 0（物料无成本价）。`amount.signum()==0` 要单独计 `skippedZeroAmount` 并 `continue`，否则每跑一次都「成功补了 N 张」而凭证数不变。反过来也别把 0 金额凭证硬塞进 `FinanceService.post`——它会以「每条分录必须有正数金额」拒掉

46. **surefire 3.2.5 的 `-Dtest='A+B'` 不会执行任何测试**：多类必须用**逗号** `-Dtest=A,B`（`+` 分隔时 surefire 认为是一个不存在的类名，配合 `-Dsurefire.failIfNoSpecifiedTests=false` 就静默跑 0 例、构建还成功）。本条与坑 21 的容器清理配合：整类 error 报 `Connection refused` / `Failed to load ApplicationContext` 时先清 testcontainers 容器，别改代码

47. **给某类业务补记账时，「白名单」与「补账」必须同批上线，且取数层不能先把 0 金额丢掉**：M42 只把 `CHECK_IN/CHECK_OUT/OTHER_IN/OTHER_OUT` 加进 `BOOKED_TRANS_TYPES` 就重启，历史 7 笔无凭证的流水立刻被算成「已记账」→ `bookedVariance` 从 −896.2 变成 −4,154.2（差额 3,258 恰好是原 `unbookedAmount`），**报表比改之前更不平**；跑一次 `/finance/stock-adjust/backfill` 才回到 −896.2。发布顺序：先补账（或同一版本里先调补账接口），再让新白名单生效。另一半是同源问题：补账 SQL 一开始带了 `HAVING SUM(...) <> 0`，净额 0 的单元在取数层就被滤掉，Java 侧 `skippedZeroAmount` 计数成了死代码（`total` 也少算），测试断言 `skippedZeroAmount = 1` 拿到 0 才暴露 → **0 金额必须让行返回、由 Java 侧计数**（见坑 45），取数层不要提前过滤

48. **迁移里写死权限 id 会撞上已占号段，`INSERT ... WHERE NOT EXISTS` 静默 0 行、迁移还报 success**：M43 的 V51 按「136 是最后一个权限 id」推算 137~140 是空号，实际 M39 固定资产已占用 137~140，四条 `INSERT ... SELECT ... WHERE NOT EXISTS (id=137...)` **一条没插**，Flyway 仍记 success；症状是新页面接口返回 `10003 无权限`，追半天以为是网关或角色没授权。两条规矩：① **写权限种子前先 `SELECT MAX(id) FROM sys_permission`**，不要靠设计文档里的旧号段推算；② **权限种子一律不写死 id**，用 `(SELECT COALESCE(MAX(id),0)+1 FROM sys_permission)` 逐条动态取（V52 就是这么补的补丁，落地 141~144），role 授权用 `MAX(id) + ROW_NUMBER() OVER (ORDER BY p.id)` + `NOT EXISTS(role_id, permission_id)` 幂等。**已经执行过的迁移不要改内容**（checksum 冲突会让启动直接失败），只能新加一个补丁版本

49. **新增一个菜单 = 三处都要改，侧栏不是从 `sys_permission` 渲染的**：`sys_permission` 插权限行（接口鉴权用）、`router/index.ts` 加路由、**`views/layout/Index.vue` 里手写的 `menus` 数组**加一项（侧栏菜单真值在这里）。M43 只做了前两处，浏览器回归时「侧边栏有采购退货入口」那一项 FAIL 才暴露——页面路由可达但用户点不到。凡新增页面，回归脚本里「侧栏有这个入口」这条断言别删

50. **同一台机器上两个仓库并发跑 testcontainers 测试，会互相删掉对方的数据库容器**：本机清理脚本普遍写成 `docker rm -f $(docker ps -aq --filter "label=org.testcontainers=true")`，**label 是全局的、不区分项目**。M43 全量回归时另一个会话正在跑 `yichen-pay` 的 IT，结果是本项目整类整类地报错，报错长相还各不相同：`DataAccessResourceFailure`（`TRUNCATE ... CASCADE` 时 I/O error）、`CannotGetJdbcConnection`、`postmaster exit`、每例 30s 超时、`ApplicationContext failure threshold exceeded`（坑 21 那条）。**判据：代码一行没改、单类跑是绿的、批量跑挂在不同类上**——先 `ps -eo pid,command | grep [s]urefire` 看有没有别的仓库的 maven，再 `vm_stat | grep 'Pages free'`（低于 30 万就容易崩）。对策：① 别同机并发跑两个仓库的集成测试；② 必须并发时把测试**按 5 个类一批**跑，每批失败自动重跑，跑到每类最近一次全绿为止（M43 最后就是这么收敛到 49 类 378 例全绿的）；③ 别因为「整类 error」去改代码

51. **「退货/冲减类」单据不要回减累计量，用 `returned_qty` 增量 + 可发/可收量算式**：M43 采购退货把 `purchase_receive_item.returned_qty` 加上去、再回减订单行 `received_qty`；M44 销售退货**故意不回减** `sales_order_item.delivered_qty`，改在 `SalesDeliveryService.allowableToDeliver = quantity − delivered_qty + SUM(sales_delivery_item.returned_qty)` 里认已退量。理由：`delivered_qty` 是「实发累计」这个事实（历史/快照/报表都依赖它），退货是另一个维度；两者混写会让「已发数量」随退货漂移，对账时说不出「到底发过多少」。**凡是有「累计量 + 冲减量」的字段对（收货/发货/开票/核销），一律保留累计量、另立冲减量，把净额算在读取侧**。同一批的另一个坑：`sales_delivery_item.cost_amount` 是 M44 才加的列，**历史行是 NULL**——退货成本必须「优先取列、NULL 时按流水兜底并回写」，只认列会让 M44 之前的所有出库单退货成本算成 0（少两行分录、COGS 不回冲）

52. **并发兜底不能指望「唯一索引冲突」或「`updateById` 自动抛异常」——本项目两者都静默**：M45 核销作废一开始的设计是「两个并发请求靠 `uk_fin_voucher_biz` 抛 `DuplicateKeyException` 挡住」。读代码后发现两处都不成立：① `FinanceService.post` 是**查到既有凭证就原样返回**的幂等语义（`if (existing != null) return existing`），根本不抛异常；② MyBatis-Plus 的 `updateById` 更新 0 行只返回 0，不抛。合起来就是：并发作废同一笔核销，后提交的一方**什么都挡不住**，会把应收/应付的 `settled_amount` 回退两次。正确写法是 **`int rows = mapper.updateById(e); if (rows == 0) throw new BusinessException(SYSTEM_ERROR, "…已被他人修改，请刷新重试")`**（`ArapService.requireUpdated`）。凡「读实体 → 改字段 → `updateById`」的并发敏感路径（核销、作废、审批、库存增减）都要自己检查返回行数，别指望框架。

53. **同一个 SPI 有多个实现时，`ObjectProvider.getIfAvailable()` 会抛 `NoUniqueBeanDefinitionException`，不是返回 null**：M46 把「退货单金额只读」做成 `common.spi.ReturnAmountTrace`，`purchase` 与 `sales` 各注册一个实现（各自只认 `PUR_RET` / `SAL_RET`），finance 侧写 `returnAmountProvider.getIfAvailable()` 本意是「拿不到实现就跳过校验」，结果只要两个 Bean 都在就当场炸，症状是「红冲挂退货单」这条路径整体 500、四个用例一起报错。正解：**`orderedStream()` 遍历、取第一个返回非 null 的实现**（或给 SPI 加 `supports(type)` 自己分流）；`getIfAvailable()` 只适用于「至多一个实现」的 SPI。同类判断：要「可选依赖」就用 `ObjectProvider`，要「多实现择一」就必须自己遍历，别指望它替你选。

54. **同一个字段在「履行口径」与「金额风险口径」下必须分开算，别顺手复用**：M44 销售退货给 `allowableToDeliver` 加了 `+ SUM(returned_qty)`（允许补发），M47 信用敞口最初照着抄，结果「退货不释放额度」——应收降 40、订单余量回升 40，合计纹丝不动，客户退了货额度还在占着。正解：信用侧 `remaining = quantity − delivered_qty` **不含 returned**，退货让交易真实缩水、额度真实释放；补发不会被误拦（应收已降，补发把应收补回来，敞口回到原值）。**判断法**：这个数字是在回答「还能发多少」（履行）还是「客户还欠我多少」（风险）？前者认已退量，后者不认。同类还有「已开票金额 vs 已结算金额」——别用一个字段同时表达两件事。

55. **新增一种单据接审批，是「四处同批」而不是「加个枚举值」**：M48 销售报价单接审批要同时改 ① `common.spi.ApprovalBizType` 的常量与 **`ALL` 白名单**（`ApprovalRuleServiceImpl:252` 用它校验规则保存，少了它规则页根本选不到该类型）② `workflow.support.ApprovalSupport` 的 `AUDIT_PERMISSION`（审批权限码）与 `BIZ_TYPE_NAME`（中文名）③ `SalesApprovalCallback#bizTypes()` ④ 同一个回调的 `onApproved` / `onRejected` 分支。**只做 ②③④ 不做 ①**＝规则页配不出流程；**只做 ①②不做 ③④**＝审批走到最后一步抛「没有回调」把单据永久卡在 `SUBMITTED`（`ApprovalEngineImpl` 找不到 callback）。凡是「引擎 + 回调注册表」的结构，新增类型都要 grep 一遍 `ALL` 与 `bizTypes()`。

56. **批量插权限种子时，`INSERT ... SELECT ... (SELECT MAX(id)+1 FROM sys_permission)` 会让每一行算出同一个号，直接撞主键**：M48 V56 最初写成 `INSERT INTO sys_permission (...) SELECT s.code, ... FROM (VALUES (...),(...)) AS s(...)`，`MAX(id)+1` 在每行上重复求值 → 6 条 BUTTON 权限全要同一个 id → `duplicate key`。必须**一行一条 `INSERT ... VALUES (...)`**，或者用 `(SELECT COALESCE(MAX(id),0) FROM sys_permission) + ROW_NUMBER() OVER (ORDER BY ...)` 一次算好。与坑 48（不要写死 id）配套：动态取号是对的，但「一条语句插多行 + 同一个子查询取号」是它的反面陷阱。

57. **「转单类」单据的明细去重键，必须照目标单据的校验写，不能照兄弟模块的习惯抄**：M48 报价单转销售订单，最初照采购侧 M24-F 用了 `materialId@deliveryDate`（物料 + 交期）做去重，看起来更宽松更好用——但 `SalesOrderService.validateRequest` 是**物料级**去重（`seen.add(materialId)`，销售侧刻意不做交期维度），于是报价单里「同物料两个交期」一提交就 100% 撞「同一物料不能重复出现多条明细」，主功能第一步就断。**规则**：凡 A 单转 B 单，A 的明细唯一键必须是 B 的校验键的超集（B 更严则 A 也必须更严）。设计阶段就把「转单会不会被目标单据拒」当成一条硬校验来写，别等到真机验收才发现。

58. **挂在实体上的展示字段（`@TableField(exist=false)`），必须把每个出口都过一遍**：M49 给 `PurchaseQuotation` 加了 `supplierName` 并在 `page()` 里 `fillSupplierNames` 批量回填，`detail()` 漏了，结果列表显示「鑫达五金厂」、详情抽屉显示 `2132283858350010369`——同一个实体两个接口两副面孔，浏览器回归一打开抽屉就抓到。**凡「列表要显示、但表里没这一列」的字段（名称、过期标记、余额、计数），出口清单是 page / detail / 导出 / 下游转单，一个都不能漏**；更稳的写法是把回填放进 `of()` 之类的统一构造点，而不是每个方法各写一遍。

59. **定宽列要按「最长值 + padding」算，不是按表头算**：M49 比价表 9 列，折扣列给 64px 时 `5.00%` 的 `%` 掉到第二行、原价列给 74px 时 `22.0000` 折成 `22.000 / 0`——表头「折扣」「原价」明明都很短。同一条规矩的另一面：新增一列前先算「现有定宽列总和 + 新列 + `fixed="right"` 的操作列」，M49 在采购订单页加「来源报价」列后「已开票」被挤成「已开」（坑 43 第 N 次复现），最后靠**把「来源请购单」+「来源报价」两列合并成一列「来源单号」**解决——一张订单只有一个来源，本来就不需要两列。**列不够放时先问「这两列能不能合并 / 派生」，再考虑加宽表格**。

60. **「0 金额」不要顺着业务链一路传下去：财政侧的校验会把它变成整单失败**：销售出库售价 0（赠品/样品/零价补发）时收入为 0，但 `markApproved` 仍调 `ArapService.ensureReceivable(amount=0)`，后者以 `10001 应收客户或金额无效` 抛错，**整单审核回滚、库存与凭证一并撤掉**——这类单据永远发不出去。正解是**按「有没有这笔业务」分流，不按「有没有凭证分录」分流**：凭证照记（成本必须结转），应收只在 `revenueTotal.signum() > 0` 时生成。0 元应收既还不了款，也会让账龄表长期挂零（坑 45 是同一原则的上游版本：0 金额不要塞给下游）。**判据**：任何「金额 → 下游单据/台账」的调用，先问一句「这笔金额为 0 时这条记录有意义吗」；没有意义就跳过，别指望下游替你兜。

61. **可空字段的「清空」必须逐个列过一遍，别只修报出来的那一个**：M49-B 修 M48 的 `validUntil` 时才发现同一个 `update` 里的 `remark` 同样改不动；回头查 M49 自己的 `update`，`sourceRequisitionId/No` 与 `remark` 三列也漏了。`updateById` 跳 null 是**按列**发生的，所以清单要以「实体里所有允许为空的列」为单位，不是以「这次用户报的字段」为单位。**同一张字典/映射表在两个页面各写一份也会各缺一半**（M49-B 的 `Stock.vue` 与 `Batch.vue` 都缺 `COST_ADJ` 与六个状态转移）——重复的常量就该抽到 `src/utils/` 下单一来源。

62. **「既有的报表口径是错的」不要新开一张表并存，要就地改对**：M50 写设计时才发现 `report` 模块**早就有一张账龄表**（`AnalysisService.aging` + `/reports/aging` + `Analysis.vue` 第一个 tab），而它三处口径全错：读 `settled_amount` 当前值（等于「按今天的结清情况去分历史日期的账」，没有任何时点重放）、按**逾期天数**分档（账龄表该按**账龄天数**）、只有 `created_time` 没有业务日期。最初方案是「新建 `/finance/aging` 页面 + 新权限码」，中途自己推翻：**两套账龄表会给出两个不同数字，用户看到两个页面两个数字先怀疑系统坏了**，而旧实现没有保留价值。落地是 `AgingService` 搬进 finance、report 侧变薄委托、删旧 DTO 与实现、**复用既有端点与 `report:analysis` 权限**（不换权限码就避开了改路由 + 改手写侧栏菜单 + 补角色授权三处，见坑 49）。**判据：动手前先 grep「这个报表/接口/页面是不是已经有了」；已有且口径错，任务就是把它改对，不是再加一个。** 两套并存只在「新旧语义都有人用且必须同时在线」时成立，口径错不在此列。

63. **时点报表的「已核销/已结清」必须按流水重放，不能读 `settled_amount`；「撤销动作」的时间戳要单独存一列**：`fin_receivable.settled_amount` 只有当前值，`WHERE status IN ('OPEN','PARTIAL') + amount − settled_amount` 这种写法传任何历史截止日都返回「今天没结的部分按历史日期分档」。正解是把 `fin_settlement` 按 `settle_date <= asOf` 重放，作废的靠 `status <> 'REVERSED'` 排除。**次生坑**：`REVERSED` 行的 `settle_date` 还在（核销确实在那天发生过），只看 `settle_date` 会把「今天收、今天又作废」算成「历史时点已结清」——必须再判 `reversed_date > asOf`，而 `reversed_date` 是 M50 才加的列（V58），作废时同一次 `update` 写入。**凡「当前状态字段 + 历史时点报表」的组合，先问「这个字段有没有历史」**；没有就从流水重建，且撤销动作的时间戳必须落库。

64. **「合计」要么全量、要么跟着筛选，取决于这个数字回答谁的问题——不能照抄别的报表**：M40 存货估值定的是「过滤只影响展示、汇总一律全量」（坑 41，因为要跟 1405 余额对账，差一分就是账不平）；M50 账龄表**刻意反过来**：合计是当前筛选结果的合计（被 keyword / 金额下限 / 只看逾期 滤掉的行不计入），因为它回答的是「我现在看到的这批往来单位一共欠我多少」。落地时在接口注释写明「此处刻意与坑 41 相反」，并给 `ArapAgingTest` 加了「合计随筛选变化」的用例，防止后人按坑 41 改坏。**判据：这个合计要跟外部账（总账/银行/对账单）对，就全量；只在页面内自证，就跟筛选。**

65. **信用/额度类校验不能把「主数据查不到」当成「业务不能做」，且改完要跑所有依赖该路径的旧测试类**：M47 的 `SalesCreditService.assertAllowed` 无条件 `requireCustomer`，把 M38 定的「客户已归档/查不到 → 账期退 30 天、出库照常」彻底堵死（`SalesDeliveryService:261` 无条件调它），表现为 `PaymentTermTest.missingCustomerFallsBackToThirty` 报「客户不存在」——而这批测试在 M47/M48/M49 三轮回归里**一次都没跑过**（每轮只跑新模块的类）。修法：`assertAllowed`（放行侧）查不到客户就记 info 日志并跳过管控；`check()`（预检侧）仍要求客户存在。**判据：风控类校验默认「查不到就放行 + 留痕」，只有明确要拦的场合才拒**；每加一个「无条件前置校验」，都要回头把**所有**走这条路径的既有测试类跑一遍，不能只跑新加的。

66. **`category` 表达的是「借增还是贷增」，不等于「是不是损益」——5 开头的成本类也是 `EXPENSE`**：M51 对着真机科目表核对「谁该进利润表」时才发现，`ProfitTransferService` 的结转范围写的是 `category IN ('INCOME','EXPENSE')`，于是 **`5001 生产成本` / `5002 生产成本差异`（在制品）每个月末都被结进 4103 本年利润**：5001 归零 → 下期完工入库的贷方 5001 变成负数、成本凭空消失，资产端存货少了、权益端多了，**资负表必然不平**。同一批还发现 `BalanceSheetService.isProfitAndLoss(category)` 同错 + 资产端「存货」行只列 1405 不含在制品（差额正好是在制品余额）。修法：**损益判据统一改成「科目编码 6 开头」**，另立 `isCostSubject(code)`（5 开头）在资产合计里补加。真机当时 5001/5002 余额恰为 0 所以一直没暴露，一旦有在制品才会炸。**判据：凡按 `category` 做业务分支的地方（结转损益、报表分组、试算平衡、资产合计），都要单独问一句「5 开头的成本类会不会被误纳」。**

67. **期间发生额报表必须排除结转凭证，而 `subjectBalance` 不能排除——所以报表要自己查凭证行，别复用余额接口**：`FinanceService.subjectBalance()` 是余额口径（资产负债表的期初/期末要它），它**不剔除** `PERIOD_CLOSING`；利润表是期间发生额口径，**必须剔除**，否则结转一次收入与成本同时归零。M51 因此让 `ProfitStatementService` 自己查 `fin_voucher_line` 并按 `bizType <> 'PERIOD_CLOSING'` 过滤。真机实证：同一 SQL 截至 12-31，剔除结转 = −7520.0097（与实际损益一致），不剔除 = **+439.1977**（完全不同的数）。另一个同源细节：未映射科目的兜底行**统一用「贷 − 借」算「对利润的贡献」**（收入为正、费用为负），别再按 category 分符号——第一版对费用类取 `借−贷`，结果费用让利润反而增加。

68. **`el-date-picker` 挂载时会用 `v-model` 回写一次，把代码刚设的初值清空；而且「本月/本季/本年」的右端点会晚于今天**：M51 利润表首屏 `onMounted(() => quick('month'))` 先算好区间再 `load()`，结果第一次请求**丢了 `from/to`**（picker 挂载把那两个值清成 null，后端走默认值，界面看着对、请求参数却不对）。修法：`quick()` 算出区间后**显式传给 `load(next)`**，不读当前 `v-model`。同一处还踩了第二个：`new Date(y, m+1, 0)` 取月末 = 12-31，而后端硬校验「截止日不能晚于今天」→ **一进页面就报 10001**，必须把右端点 `cap` 到今天。**凡「快捷区间 + 后端有截止日上限」的页面，这两个坑一定一起出现。**

69. **真机「4103 本年利润 ≠ 利润表净利润」不等于报表错了，先查结转凭证的 `created_time` 和它之后有没有新业务**：M51 验收时净利润累计 −7520.0097、4103 贷方净额 −7109.6470，差 410.3627，第一反应是口径 bug。查明 12-31 那张 `PERIOD_CLOSING` 凭证是 **12-21 18:02** 创建的，12-22 又发生了销售出库与销售退回（净额 +410 左右）——「先结转、后补业务」。这恰恰是「利润表读凭证发生额永远实时」的价值：**4103 只在结转那一刻定格，利润表永远反映真实损益**。规则：4103 只用于**干净库的测试交叉校验**，生产环境不拿它跟利润表对账；要重结就走「反结转 → 重结」。排查顺序：① `SELECT created_time FROM fin_voucher WHERE biz_type='PERIOD_CLOSING'`；② 查该时间之后新增的 6 开头分录。

70. **复用一个服务去算报表的中间量时，它里面的「入口业务规则」会变成你的约束**：M52 间接法复用 `ProfitStatementService.build(from,to)` 取净利润，第一次跑测试 **12 例全挂在 `10001 截止日不能晚于今天`**——这条规则是 M51 给「用户误选未来期间」加的，属于接口层的提示，被写进了服务层，于是任何「报表 A 引用报表 B」的组合取数都被挡住（间接法要按任意区间取净利润）。修法：`build(from,to,checkFuture)` 重载，接口传 `true`、组合取数传 `false`。**判据：凡服务里出现「用户能不能选这个值」这类判断（日期不能晚于今天、金额不能超过 xxx、期间必须已启用），它都属于入口层；被别的服务复用的那一刻就会变成硬伤。** 写这类校验前先问一句「将来会有别的服务调它吗」。

71. **同一科目在直接法与间接法里的角色不同，`cash_flow_category` 绝对不能复用**：`1602 累计折旧` 在直接法里配的是 `INVESTING`（买设备付现属于投资活动），但在间接法里折旧是**必须加回的付现费用**（记经营活动）。M52 一开始想直接复用这一列判「经营类」，被自己否掉，改用**科目编码清单**（存货 1403/1405/1406/5001/5002、应收 1122/1123/1221、应付 2202/2203/2211/2221/2241、长期资产 1601/1602/1701/1702/1801）。**一个字段一旦承载了两个业务口径，就不要指望它同时满足两边**——宁可两份映射，也不要让某一边去「兼容」。

72. **「处置长期资产」的调节额只能用**贷方**，用净借方会把「赊购」算成「处置亏损」**：间接法里处置行取 `Σ(1601 贷 + 1701 贷) − Σ(1602 借 + 1702 借)`，得到的是「账面净值 = 处置净损失」，正好抵消记在 `6711/6711` 里的那笔损失（净利润 −11525 + 调节 11525 = 0）。若图省事写成「1601 净借方」，`借 1601 1000 贷 2202 1000`（赊购设备，无现金）会被算成 −1000，**把经营净额打成负数**。同一处还有个连带规矩：长期资产类**只统计无现金凭证**（现金购建属于投资活动现金流，不能进经营调节），而营运资本类**必须统计全部凭证**（赊销无现金、收款有现金，都是应收的真实变动，只看无现金会漏掉收款、经营净额直接算错）。`CashFlowIndirectTest.depreciationAccrual / scrapFixedAsset / buyEquipmentOnCredit` 三个用例把这三条锁死。

73. **间接法的「其他」行不要倒挤——倒挤等于把校验目标当输入**：第一版设计打算用「直接法经营净额 − 已列各项」凑出「其他」，好让 `diff` 恒为 0。这会让 `diff` 永远 0，报告彻底失去诊断价值（它存在的意义就是「两种方法对不对得上」）。改为真实计算「其余科目在无现金凭证里的 `贷−借`」，`diff` 因此有意义。**顺带定了一条口径**：`diff ≠ 0` 不是 bug 而是「账没分类清楚」的信号，只会来自三种原因——① 往来科目混用（赊购设备记进应付账款，准则上靠 `2202-01 货款 / 2202-02 设备款` 明细科目区分）；② 新科目没进清单；③ 现金科目 `is_cash` 没配。前端给的应是**黄色提示 + 这三种原因**，不是红条报警。凡「两种方法互为校验」的报表，都不要为了让校验通过而把差异抹平。

74. **`KEEP_TABLES` 里的表做「固定数量」断言，必须能认出测试造的行——否则单类绿、批量红**：M53 的 `ChartOfAccountsTest.seedAccountsComplete` 断言种子科目 48 个，单独跑 `ChartOfAccountsTest+BalanceSheetTest` 全绿，一跑 8 类批量就报 `expected: <48> but was: <49>`。多出来的 1 个是 `ProfitStatementTest` 为验证「未映射损益科目」造的 `6999 测试未映射费用`——`fin_account` 在 `KEEP_TABLES` 里（种子由 Flyway 灌、清不得），跨测试类不清表，于是一个类造的测试科目会污染另一个类的几何断言（与坑 28「`sys_role` 在 KEEP 里、删角色要自造临时角色」同源）。修法：断言前把测试专用编码排掉（`TEST_ONLY_CODES`，**用精确编码不要用前缀**——`69` 会误伤将来可能种的 `6901`）。**判据：单类绿、批量红、报错数字差 1~N 且差的都是「别的类造的测试数据」→ 是隔离问题，不是业务逻辑错**；反过来，「把断言改成 ≥48」是错的，那是把守卫废掉。

75. **期初/结转类流水同时进「结存」和「未记账」时，对账恒等式要两侧都扣——只扣总账侧会把期初报成不平**：M54 期初库存 `OPENING_IN` 不过滤地进 `selectValuation` 的 `totalAmount`（它必须进，结存数量就靠它），而总账侧由期初凭证承担、`openingGlBalance` 已扣。于是 `variance = gl − openingGl − totalAmount` 里期初被扣了一次、又加回来一次，真机灌 1500 期初后 `variance` 从 −896.2 变 **−2396.2**。修法是把「期初库存金额」也做成汇总列（`opening_amount` → `openingInvAmount`），`variance` / `unbookedAmount` 一律改按「**本期业务净额 = totalAmount − openingInvAmount**」算；`bookedVariance` 不用改（`OPENING_IN` 本来就不在白名单）。**判据：凡「某类流水既影响结存、又不该算本期业务/未记账」的场景（期初、结转、红冲回补），恒等式的每一侧都要能单独把它拎出来，只改一边必然多出这笔金额。** 顺带一条：`TRANS_TYPE_NAMES` 也要同时加中文名，否则明细账显示原始码 `OPENING_IN`（坑 39）。
76. **「重建守卫」的统计范围要按业务对象限定，不能数全库**：M54 的重建守卫第一版写成 `WHERE transTime > openingDate AND bizType <> STOCK_OPENING`，**没有限定物料**——真机首次保存直接返回 `laterTxCount = 219`（全库历史业务），前端「重建期初」按钮对任何账套永久禁用，用户再也改不了期初。改成 `.in(materialId, 期初涉及的物料)` 后真机为 0，并补用例 `otherMaterialBusinessDoesNotBlockRebuild`。**判据：凡「XX 之后还能不能改」这类守卫，先问「这个 XX 是全局时点还是某个对象的时点」**；全局口径在小数据量的测试库里恒为 0，一上真机就永久拦截。同源反例：`capture(now())` 的副作用快照也要按物料清（`StockDailyService.clearSnapshots`），否则期初落库后快照表会出现「期初日 + 今天、中间全空」。
77. **同一天里既有「真实快照日期」又有「操作发生日期」时，`capture` 只能有一个是对的**：`StockDailyService.capture(date, materialId)` 写的是**当前台账值**快照，`backfill(from,to)` 按流水的 `created_time` 回放——M54 期初这两条都不适用：期初流水的 `created_time` 是今天、`trans_time` 才是期初日。正解是「期初落库后（此刻台账值 == 期初值）直接 `capture(openingDate, m)`」，再顺手清掉 `increaseTx` 写下的「今天」那条。**判据：写历史日期的快照时，先确认「现在查到的值」是否等于「那个历史日期的值」**；不等就只能靠回放（`backfill`），不要拿 `capture` 硬写。

## 7. 当前进度（2026-12-22）

**已闭环的业务链路**：MES 净需求 → 采购申请（请购单）→ 审批 → 转采购订单 → 采购入库 →（来料不合格）采购退货 → 开票 → 自动记账 → 应收应付核销 → 经营报表；销售侧为报价 → 转销售订单 → 出库 → 开票 → 记账。采购侧报价（M49）与销售侧报价（M48）同构：一张报价单 = 一个供应商/客户，**有效期过后不允许提交、不允许转单**，选定后整单转成草稿订单；采购侧多一个只读 `compare` 横向比价接口（终态与过期报价不参与）。库存侧含安全库存预警、盘点、调拨、日结快照与标准周转；对外有开放平台读接口（基础资料/库存/采购/销售增量）与写接口（完工入库/领料出库/采购请购单推送，HMAC 签名 + 请求体幂等键）。

**物料主数据补全（M24-D，V37）**：`base_material` 加 `safety_stock DECIMAL(18,4) NOT NULL DEFAULT 0`（对标 SAP `MARC-EISBE`），物料页表单/列表/CSV 同步；开放物料接口直接回实体，加字段即自动透出，MES 侧靠既有物料增量同步落镜像 `md_material.safety_stock` 并在 MRP 净需求里按「毛需求 + 安全库存 − 供给」使用。**`NOT NULL DEFAULT 0` 有意不留「空」语义**：MRP 侧不存在「安全库存未知」——物料没同步过来时 BOM 都展不开，轮不到算这一项。

**请购行需求到货日 + 在途按交期分档（M24-F，V38）**：`pur_requisition_item` 加 `delivery_date DATE`（对标 SAP `EBAN-LFDAT`、Odoo `purchase.order.line.date_planned`），手工建单/改单与开放平台推送两个入口都能落，转采购订单时按行继承；列表加「需求到货」列（头级冗余 `earliestDeliveryDate` 由明细 `min` 回填）+ 区间筛选 + 「只看无交期」，CSV 同步。新增 `GET /api/v1/open/v1/purchase/in-transit/dated`（`SCOPE_purchase:read`，最多 500 个日期桶），把在途拆成「物料 + 到货日（含 null=无交期）」的桶，**`Σ dated.qty` 与原 `/purchase/in-transit` 的汇总值恒等**——两者共用私有 `loadInTransit`，只是出口不同，改取数口径必须只改这一处。MES 侧据它让「晚于本行需求日才到」的采购在途不再抵减本期缺口（只进「后续到货」列提示）。配套修掉一个真缺陷：请购/采购订单的明细去重键从「物料」改为「物料 + 到货日」（`materialId@deliveryDate`），否则 M24-E 拆行后同一物料多个交期推 PR 必被拒（`40001`）。**销售订单的同名校验刻意不动**——它没有交期维度。

**基础能力**：JWT + RBAC 接口级鉴权（`@PreAuthorize`）、多租户拦截、34 个页面（M30 新增待办箱 `/workflow/todos` 与审批规则 `/system/approval-rules`，M32 新增会计期间 `/finance/periods`，M34 新增期初余额 `/finance/opening`，M35 新增资产负债表 `/finance/balance-sheet`、M36 新增现金流量表 `/finance/cash-flow`、M48 新增销售报价单 `/sales/quotations`、M49 新增采购报价单 `/purchase/quotations`、M54 新增库存期初 `/inventory/opening`）、8 套主题 + 三档密度 + 圆角（偏好按账号存 `sys_user.pref_*`）、列表骨架屏、统一表单校验样式、窄屏三档响应式、写操作防重锁、金额千分位规范。

**采购到开票（金额级）**：采购订单列表可直接看「已入库金额 / 已开票金额 / 开票状态（未开票·部分开票·已开票）」并按状态筛选，详情抽屉显示开票进度；进项发票可回溯来源采购订单（列表列 + 订单号筛选 + 跳转）。口径 **分母是已入库金额（应付金额），不是订单总额**；finance 侧不反向依赖 purchase，走 `common.spi.PurchaseOrderTrace` + `ObjectProvider` 可选注入（设计见 `docs/purchase-invoice-trace-design.md`）。

**库存期初单（M54，V61）**：M34 期初余额只管「科目级余额」，`opening-balance-design.md` §7 明确把「期初库存数量/批次」留给后续；它是**阻塞性缺口**——新账套灌不进库存，第一张出库/领料单直接 `30001`，唯一入口是 M42 手工修正（单条、会记「借 1405 贷 6602」把期初当损益、明细账分不清期初与业务）。**不建表**：期初 = 一批 `inv_transaction`（`trans_type=OPENING_IN`、`biz_type=STOCK_OPENING`、`biz_no=期初-yyyy-MM`），台账由 `increaseTx` 累加，一个账套一张单、重复保存即全量重建。**期初单不出凭证**（对方科目是实收资本/股东投入/其他应付款，只能用户在期初凭证里定），推论：`OPENING_IN` **绝不进** `BOOKED_TRANS_TYPES`，否则与期初凭证双计（坑 40/47）。对账只看总额（`base_material.category` 是自由文本，做不了物料→科目映射）：`Σ期初单金额` vs 期初凭证 1403+1405 借方净额，差额只提示。期初日 = 启用期间首日 − 1（复用新抽的 `common/OpeningPeriod`，与 M34 期初凭证同一天）；单价空回退 `purchase_price`、批次空落 `DEFAULT`；明细唯一键 `(materialId, warehouseId, batchNo)`；**期初日之后该物料已有业务则拒绝重建**（`30002`）；落库后把 `trans_time` 校正到期初日、并给期初日单独补一条日结快照。跨模块走 `common/spi/StockOpeningGlPort` + `finance/StockOpeningGlAdapter`（`STOCK_SUBJECTS={1403,1405}` 作单一来源）。**同批修掉 M53 的连带缺陷**：`InventoryCostService` 存货科目原来是单科目 `1405`，原材料期初会让估值表显示「莫名不平」（坑 66 同源）。真机（测试物料/仓，验收后已清）：`totalQty 150 / totalAmount 1500`（单价留空回退 10、批次落 DEFAULT）、`laterTxCount 0`、台账 2 桶、流水 2 条 `trans_time=2026-11-30 00:00:00`、快照只有期初日一条、明细账两行「期初入库」、期初单 0 张凭证；估值表 `totalAmount 66071.05→67571.05` 而 `bookedAmount` 不变、`openingInvAmount=1500`、`unbookedAmount=0`、**`variance=bookedVariance=−896.2` 与加期初前逐位一致**（坑 75/76 由此而来）。测试 `StockOpeningTest` 16 例 + 受影响 8 类 84 例全绿；浏览器回归 `yichen-drama/e2e/m54-check.mjs` 30 项全 OK。设计见 `docs/stock-opening-design.md`，进度见 `docs/progress-log.md`

**利润表／损益表（M51，V59）**：把半成品的 `/finance/reports/profit`（只算 `6001−6401` 毛利 + 读 `4103`）升级成**固定 21 行的完整损益表**，路径与权限 `fin:report` 不变、不新增页面/菜单（坑 62：口径错就地改对，不并存第二套）。口径八条：① 期间**发生额**表不是余额表（收入贷−借、费用借−贷，红字天然扣减）；② **必须排除 `PERIOD_CLOSING`**，而 `subjectBalance` 不排除 → 新服务自己查凭证行（坑 67）；③ 本期 `[from,to]` 与本年累计 `[1/1,to]` 两个独立查询共用一个 `sumByRange`；④ 三个小计由行项目加总；⑤ 营业收入 = 6001+6051、营业成本 = 6401+6402；⑥ 行数固定 21（缺科目显示 0，空行本身就是「本期没发生」的表达）；⑦ 未映射损益科目合并成一行「其他损益（未映射）」**计入营业利润**并返明细 + 前端黄条；⑧ `4103` 不参与计算，只作测试交叉校验（坑 69）。V59 纯种子补 10 个准则常用损益科目（6051/6111/6117/6301/6402/6403/6601/6603/6604/6801）。**同批修掉两个真缺陷**：`ProfitTransferService` 结转范围按 category 把 5001/5002 在制品结进本年利润（坑 66）、`BalanceSheetService` 把在制品并进本年利润且存货行不含它。前端 `ProfitReport.vue` 从 64 行 4 张卡重写为 21 行两列表 + 5 张指标卡（毛利/净利率）+ 未映射黄条 + 本月/本季/本年快捷区间（坑 68）。测试 `ProfitStatementTest` 13 例 + 改造 `ProfitTransferTest`/`OpeningBalanceTest`；浏览器回归 `yichen-drama/e2e/m51-check.mjs` 20 项全 OK。设计见 `docs/profit-statement-design.md`

**现金流量表·间接法（M52）**：M36 只有直接法，本次补准则要求的「附注用间接法」。**不新建页面/接口/权限**，`GET /reports/cash-flow` 返回体加 `indirect` 段，前端 `CashFlow.vue` 加双 tab（坑 49 三处改动全部避开）。核心公式 `经营活动净额 = 净利润 + Σ(经营类、非现金、非损益科目的 贷−借)`，由「凭证借贷恒等 + 净利润定义 + 投资筹资净额与对方科目反号」三项推出，**不倒挤**（坑 73），所以 `diff` 有真实校验含义。八行固定结构：净利润 → 折旧摊销 → 处置净损失 → 存货减少 → 经营性应收减少 → 经营性应付增加 → 其他经营性项目 → 经营活动净额。三组取数是全表最容易写错的地方（坑 72）：**营运资本取全部凭证**（赊销无现金 + 收款有现金都要算）、**长期资产只取无现金凭证**、**处置行只认 `1601 贷 − 1602 借`**。净利润复用 `ProfitStatementService`（M51 口径，排除结转），但给它加了 `checkFuture` 参数（坑 70：接口层规则误落服务层，导致首次 12 例全挂 10001）。真机 12-01~12-22：净利润 4546.3838 + 调节 −4453.8838 = **92.5**，与直接法经营净额 92.5 差 **0.0000**、`reconciled=true`、`otherDetail=[]`；注意手工 SQL 若忘了排除 `OPENING` 会多出 514.5（期初灌余额不是本期业务）。测试 `CashFlowIndirectTest` 12 例（含 `buyEquipmentOnCredit` 锁定「赊购设备混进应付账款 → `diff=1000`、`reconciled=false`」，这是已知局限而非缺陷）；浏览器回归 `yichen-drama/e2e/m52-check.mjs` 18 项全 OK。设计见 `docs/cash-flow-indirect-design.md`

**会计科目体系补全（M53，V60）**：补的是「会计的施工面」——**科目表与报表映射**，不补业务写入方（新科目余额恒 0，要动余额得手工凭证或期初录入）。真机原来只有 26 个科目：**资产端连 `1403 原材料` 都没有**（只有 1405 库存商品，MES 清单生产的采购/领料/退料没法分开挂），负债端只有 2202、缺 2211 应付职工薪酬 / 2221 应交税费，权益缺 4002 / 4101；资产负债表 `ROWS` 也只有 8 行明细而准则格式是流动 8 + 非流动 6 + 流动负债 8 + 非流动负债 3 + 权益 5。V60 补 22 个科目到 **48 个**（资产 17 / 负债 9 / 权益 5 / 收入 5 / 支出 12，其中 5 开头成本类 3 个在 EXPENSE 内，见坑 66），`BalanceSheetService.ROWS` 重写为 **25 行明细 + 4 小计 + 4 总计 = 33 行**，`BalanceSheetRow` 只加一个纯展示字段 `subSection`（CURRENT/NON_CURRENT/EQUITY；`section` 三段仍承载左右分栏与 `signed()` 方向计算，**不动**——坑 71 的口径分离同理）。小计行由服务端算（复用 `summary` 字段）、分组标题由前端按 `subSection` 变化插入、**不占后端行**。现金流归类：**双向科目只配 `cash_flow_category` 不配 `cash_flow_item`**（2001 / 2201 / 1121 / 1221 / 2241 / 2501——借入与偿还准则要求分行列示，配单一 item 一定把一边算反），它们余额恒 0 所以只会在直接法 unmapped 里提示；方向单一的才配 item（1123 / 1403 → 购买商品接受劳务支付的现金，2211 → 支付给职工，2221 → 支付的各项税费，2203 → 销售商品收到的现金，4002 → 吸收投资）。**三条测试守卫**（`ChartOfAccountsTest` 10 例）：① 种子科目全集 ⊆ ROWS 覆盖集（`unmapped` 为空）；② 每段明细之和 == 该段分类合计；③ 双向科目不得配单一 item。②之所以成立的原因是**全量覆盖而非算法相同**（`sumByCategory` 是全量口径、`diff` 用两个全量值相减，漏配一行 `diff` 仍是 0），所以「V60 加科目但没同批改 ROWS」的后果不是报错而是「钱不知道在哪一行」——守卫就是要把它变成红灯。真机验收：33 行 / `unmapped` 0 / `diff` 0.0 / 资产 82,227.7903 = 负债 89,747.8 + 权益 −7,520.0097，流动资产合计 76,727.7903（2092.5 + 10310 + 64325.2903）。

**应收应付账龄表（M50，V58）**：把 `report` 模块那张**既有但三处口径全错**的账龄表改对（不是新增）。口径搬到 finance 的 `AgingService`，`report` 侧只做入口与权限（`report:analysis` 不变），前端重写 `Analysis.vue` 的账龄 tab。三条口径：① **账龄天数（asOf − bizDate）与逾期天数（asOf − dueDate）是两个数**，分档用前者、逾期单列；② 已核销靠 `fin_settlement` **按 `settle_date <= asOf` 重放**，作废的再判 `reversed_date > asOf`（V58 新增该列），绝不读 `settled_amount`；③ 合计是**当前筛选结果的合计**（与 M40「汇总一律全量」刻意相反，见坑 64）。V58 给 `fin_receivable`/`fin_payable` 加 `biz_date`（历史用 `created_time::date` 回填，故真机旧单全挤 0-30 档，属已知近似）、给 `fin_settlement` 加 `reversed_date`；写入侧同步改 `ArapService`/`SalesDeliveryService`/`PurchaseReceiveService`。新增 SPI `PartnerDirectory`（批量回填编码名称 + 服务端关键字搜索），finance 不反向依赖 base。同批修掉 M47 遗留缺陷：`SalesCreditService.assertAllowed` 不再因「客户查不到」堵死 M38 的降级路径（见坑 65）。设计见 `docs/ar-ap-aging-design.md`

**验证手段**：541 个后端 `@Test`（59 个测试类，surefire 实际执行 541 例）（真实 PostgreSQL 18 集成，含核心链路：采购状态机/库存增减/凭证借贷平衡；M28 新增 `SalesPromiseWriteTest` 13 例、M29 新增 `SalesPromiseAttainmentTest` 14 例、M30 新增 `ApprovalEngineTest` 17 例 + `ApprovalIntegrationTest` 14 例（M31 补到 17 例）、M32 新增 `FinPeriodCloseTest` 7 例、M33 新增 `ProfitTransferTest` 8 例、M34 新增 `OpeningBalanceTest` 8 例、M35 新增 `BalanceSheetTest` 8 例、M35-B 新增 `YearClosingTest` 10 例、M36 新增 `CashFlowTest` 10 例、M37 新增 `SettlementVoucherTest` 10 例、M38 新增 `PaymentTermTest` 9 例、M39 新增 `FixedAssetTest` 17 例、M40 新增 `InventoryCostLedgerTest` 14 例、M41 新增 `ProductionVoucherTest` 12 例、M42 新增 `StockAdjustVoucherTest` 15 例、M43 新增 `PurchaseReturnTest` 16 例、M44 新增 `SalesReturnTest` 17 例、M45 新增 `SettlementReversalTest` 10 例、M46 新增 `CreditNoteTest` 13 例、M47 新增 `CreditLimitTest` 15 例、M48 新增 `QuotationTest` 19 例、M49 新增 `PurchaseQuotationTest` 23 例、M49-B 新增 `ZeroPriceDeliveryTest` 2 例、M50 新增 `ArapAgingTest` 13 例、M51 新增 `ProfitStatementTest` 13 例、M52 新增 `CashFlowIndirectTest` 12 例、M53 新增 `ChartOfAccountsTest` 10 例、M54 新增 `StockOpeningTest` 16 例）+ 9 个 shell 端到端脚本（`scripts/*-e2e-test.sh`：采购库存 / 销售 / 库存进阶 / 财务 / 应收应付 / 发票 / 开放平台读 / 开放平台写 / 经营分析）+ 浏览器回归脚本。

**销售承诺日回写（M28，V39）**：MES 算出的交期承诺日要能落到 ERP——`sales_order_item` 加 `promised_date DATE`（V39 + `idx_so_item_promised`），新增 `POST /api/v1/open/v1/sales/promises`（`SCOPE_sales:write`，写入方是 MES）。四条口径：① **承诺日与客户要求日并存**，写承诺只改 `promised_date`、绝不动 `delivery_date`（改要求日是商务动作，承诺日是计划动作）；② **承诺日不参与 MRP 需求日**，否则「承诺一次就把需求往后推一次」，缺口会被自己的承诺抹平；③ **只接受 `APPROVED` 单、拒过去日期、拒已交完行**，批量 ≤50 且全成功或全失败（这是一次页面操作，不是跨系统对账批次），幂等键由 MES 生成（`MES-PROMISE-<分钟>-<内容指纹>`）；④ 写回走「只带 `id + version + promisedDate` 的 patch + `updateById`」，靠乐观锁兜并发，更新 0 行报 `30002`「已被他人修改」。读侧：`open-items` 增 `promisedDate`（该接口是手写映射，**加字段必须显式 set，不会自动透出**）；销售订单列表加 `latestPromiseDate` / `promiseLateCount`（`@TableField(exist=false)` + 一次 `in` 批量回填，不做 N+1）、页面加「承诺日」列（拖延标「晚 N」）、详情明细列与 CSV 列。`ALLOWED_SCOPES` 同批补了此前漏登记的 `purchase:write`。设计见 `yichen-mes/docs/sales-promise-writeback-design.md`

**销售承诺达成率与承诺日预警（M29，V40）**：M28 解决「承诺下去」，M29 回答「守住了没有」。两个只读接口（`GET /api/v1/sales/promises/attainment?from=&to=`、`GET /api/v1/sales/promises/lines?status=OVERDUE|DUE_SOON|OPEN|ALL`）+ 承诺履约页 `/sales/promises`，销售订单列表加 `promiseStatus=OVERDUE|DUE_SOON` 筛选与「逾期 N 天」红标（`promiseOverdueCount` / `promiseOverdueDays` 展示字段）。**不建表、不落快照、MES 零改动**——承诺日与发货日本来就都在 ERP。五条口径必须记住：① **两个口径的分界是结案与否**——达成率只看已结案（`delivered_qty >= quantity` 且有 APPROVED 出库日），`按期 / (按期 + 逾期完成)`；预警只看未结案（`delivered < quantity AND promised_date < today` 逾期，`[today, today+N]` 临期，N 默认 3），同一行只落一边；② **区间按承诺日归集不按出库日**，否则把承诺往后拖就能把逾期甩到下个月；③ **实际交付日取 `sales_delivery.delivery_date` 不是 `audit_time`**，分批出库取最后一批；④ **`closedLines=0` 时 `attainmentRate=null` 不是 0**（0 的含义是「一单都没守住」）；⑤ **已交付却查不到 APPROVED 出库单**的单列 `noDeliveryDateLines` 并从分母剔除（既不能当按期，也不能除零）。订单状态只认 `APPROVED`：`CLOSED` 是主动放弃履行，算进去会把「主动放弃」判成「违约」。实现上**刻意不做 join**（租户拦截器给 join 每张表拼 `tenant_id` 会歧义），统一「单表条件取行 → 按 id 批量取关联表 → 内存归集」，`IN` 按 500 分片；`lines` 内存分页（未结案行天然少），`orders` 必须先算订单 id 集合再 `IN` 且空集合直接返回空页。V40 补 `idx_sales_delivery_item_order (tenant_id, order_item_id)`。设计见 `docs/promise-attainment-design.md`

**交期承诺 ATP/CTP 被 MES 消费（M27，ERP 零改动）**：MES 新增「交期承诺」页（`/execution/atp-check`），按「现有 + 有日期在途 + 未结工单余量 − 已审核销售待交」逐日投影算最早可交日（ATP），库存/在途不够时再按单层 BOM 材料齐套 + 剩余产能正排（CTP）。**ERP 没有代码、迁移、测试改动**——它只是三个既有开放接口的读方：`stock-summary`（可用量）、`in-transit/dated`（按到货日分桶的在途）、`sales/open-items`（已审核销售待交行，往前兜 365 天，逾期未交也算占用）。三条与 ERP 相关的口径：① **无日期在途不参与承诺**（历史 PO/PR/手工急件落 `undatedSupply` 单列），所以 ERP 侧「`dueDate=null` 也要出现在分桶里」的契约是这条功能可用的前提，缺了它 MES 会把在途当不存在；② 安全库存不参与 ATP 承诺（`base_material.safety_stock` 只做提示），这是 ERP 已有字段在 MES 的第二处消费；③ 已承诺销售行必须能按 `itemId` 排除自身，否则正在报的这张单会把自己算成占用。真要接 SAP 的 `CO09`（可用性检查）或 Odoo 的 `forecasted_quantity`，对接口径是「物料 × 日期 × 可用量」，MES 的 `AtpProjectionPoint` 就是它的子集。

**粗能力计划被 MES 消费（M26，ERP 零改动）**：MES 新增 RCCP 页（`/execution/mrp/rough-cut`，资源粒度 = 工位类型，需求源 = MRP 净需求 + 未排程/已下达工单），把未来 N 天（默认 14、上限 62）的工序工时按工位类型折算成日负荷，回答「这份计划哪组会爆」。**ERP 没有代码、迁移、测试改动**——它的输入全部是 MES 自己的净需求与工单，产能口径取自 MES 的 `base_station`/`base_calendar`。唯一与 ERP 沾边的间接链路：净需求里的「供给」含 ERP 的库存汇总（`stock-summary`）与采购在途（`in-transit`/`in-transit/dated`），也就是说 ERP 多到货 1 件，MES 的粗能力负荷就自动少 1 件——两边不需要额外通知，`AGENTS.md` 里「聚合读接口只回有数据的行」的契约靠这条链路自证。真要接 SAP 的 RCCP（`CM01`/`CM21` 工作中心负荷），对接口径是「工作中心 × 日期 × 负荷分钟」，MES 侧现在的 `RcpCell` 就是它的瘦端子集。

**预测与独立需求被 MES 消费（M25，ERP 零改动）**：MES MRP 加第二需求源（`mrp_demand`，预测 `FC` / 独立需求 `IR`），并按「同物料、需求日 ± 7 天」用 ERP 已审核销售订单的待交行（`/api/v1/open/v1/sales/open-items`）**实时冲销**预测、结果不落库。ERP 侧无改动；将来对接 SAP `MD61` PIR 之类只需在 MES 的 `mrp_demand.external_no` 上落外部单号，ERP 不加表。

**采购提前期被 MES 消费（M24-G，ERP 零改动）**：MES MRP 用 `base_material.lead_time_days`（V24：「0 = 未维护」）算「建议下单日 = 需求日 − 提前期」，经既有开放物料接口透出（实体直出，加字段即自动透出），MES 侧落镜像 `md_material.lead_time_days`（V39，`NOT NULL DEFAULT 0`，同步 null 归 0）。ERP 侧**没有代码、迁移、测试改动**；唯一要记住的是：想在 MES 生效必须走 `PUT /base/materials/{id}` 前移 `updated_time`，直改库不会有增量同步。

**MES 对接补全**：开放平台写接口入库支持 `sourceBizNo`（本次入库冲销的原出库单号），入库定价顺序 `req.price` → `materialCostAmount`（M22-A 工单材料成本总额，按数量折单价）→ 原出库单价 → 现结存成本 → 0。MES 退料/红冲按原发料成本回冲，不再把期间变动的结存成本价差灌进存货金额（设计见 `docs/material-return-cost-design.md`）。


**存货成本明细账与结存估值（M40，零迁移）**：回答「存货这 6 万由哪些物料构成、每一笔怎么来的、与总账差在哪」。两个只读接口：`GET /reports/inventory/cost-ledger?materialId=&warehouseId=&batchNo=&from=&to=`（数量金额式明细账，期初 → 逐笔结存 → 期末 + 台账对账）、`GET /reports/inventory/valuation?asOf=&warehouseId=&materialId=`（物料 × 仓库 × 批次结存估值）；权限均复用 `report:analysis`，页面 `/report/inventory-cost`（两 tab，点估值的行进该物料明细账）。**八条口径最容易被改坏**：① **不建表、不读 `inv_stock` 实时表**——数量与金额全部由 `inv_transaction` 回放得出，所以能查任意历史日期；`inv_stock` 只用于对账 ② **`balance_qty` 有三种语义**（`increase` 写该状态结存、`adjustQty` 写非限制结存、`adjustCost` 写三状态总量），绝不能当结存列用，结存必须从期初逐笔累加 ③ **金额方向只看 `quantity` 符号**（正入负出、0 按差额原符号），不看 `trans_type`；但「是否进总账」必须用 `BOOKED_TRANS_TYPES = PUR_IN/SALE_OUT/COST_ADJ` 白名单（见坑 40） ④ **对账拆两段**：`variance` 全口径（含未记账业务，必然非 0）、`bookedVariance` 才是真正要对账的差异，`balanced` 以它判定；`本期期初 1405` 必须从 `OPENING` 期初凭证取（期初余额是凭证不是库存变动，漏了任何录过期初的账套都不平） ⑤ **成本重估行 `unitCost = null` 不是 0**（`quantity=0` 除不出单价，显示 0 会让人以为「0 元入库」） ⑥ **流水与凭证没有一一对应**，对账只能比总额、不能按单 ⑦ **区间半开 `[from 00:00, to+1 00:00)`**、时间一律 `COALESCE(trans_time, created_time)`（`trans_time` 可空，V6 之前的行是 NULL，直接比较会静默漏行） ⑧ **过滤只影响展示、汇总一律全量**（见坑 41）。状态转移流水（`QC_TO_UN` 等六个）是成对 ±`quantity`，按符号规则自动抵消，**不需要额外排除清单**。真机（203 笔流水 / 28 行 / 9 物料）：结存 741 / 66,031.1788，已记账 62,090.3352，未记账 3,940.8436，1405 余额 61,194.1352，全口径差 −4,837.0436，**真正差异 −896.2**（= 采购入库流水多 1,039.5 − 销售出库流水多 262.5 + 重估差 119.2）。**明确不做**：标准成本与差异分摊、存货跌价准备（1603）、存货库龄、成本还原/卷积、出库已结转部分追溯、多币种、按仓库分账、流水写成会计凭证。设计见 `docs/inventory-cost-ledger-design.md`

**生产领料 / 完工入库记账（M41，V50）**：把生产业务的存货成本接进总账，回答「1405 里哪些是生产带来的、5001 余额是什么」。`OpenApiWriteService` 在 `increase`/`issue` 之后统一调 `ProductionVoucherPort`（`common.spi`，finance 实现，openapi 不反向依赖）：领料 `MES_OUT` 借 `5001 生产成本` / 贷 `1405`，完工 `MES_IN` 借 `1405` / 贷 `5001`，退料方向同完工但 `bizType=PROD_RETURN`。**科目正名**：`5001` 由「生产成本差异」改为「生产成本」（在制品归集），新增 `5002 生产成本差异` 承接 M21-C-1 的重估差额（`CostAdjustVoucherPoster.VARIANCE` 已改 5002）；历史凭证不改写，靠 `summary`「成本重估-XXX」追溯。**七条口径**：① **幂等键用 MES 记录 id 不是流水 id**（跨批 FIFO 领料会写多条流水，用流水 id 会记出多张凭证）② **金额为 0 不记账**、库存照常变动（`FinanceService.post` 也拒 0 金额分录）③ **记账与库存变动同事务**，销账抛异常则整单回滚 ④ **凭证日期取 `LocalDate.now()`**（与既有业务单据一致，关账拦的是「往该月补账」不是「上月单据今天审」）⑤ **`MES_IN`/`MES_OUT` 已进 M40 的 `BOOKED_TRANS_TYPES`**，改这里必须同步改报表白名单，否则补了账反而变成「不平」⑥ **盘点、修正、调拨、状态转移一律不记账**，`unbookedAmount` 的目标值是 3,258.00 而不是 0（M42 才是盘点）⑦ **完工入库金额含人工+制造费用、领料只算材料**，所以 5001 会出现贷方余额（真机 −682.8436）——这是真相不是 bug，ERP 侧没有工资计提凭证，不要为了「好看」把它拆到 5002。**历史流水补账**：`POST /api/v1/finance/production/backfill`（权限 `fin:period`），按 `(trans_type, biz_id)` 聚合、凭证日期取 `MIN(COALESCE(trans_time, created_time))::date`、单条失败不影响其余、已关账期间计 `skippedPeriodClosed` 不自动反关账（M37 同款）。**验收判据**：补账前后 `bookedVariance` 必须**纹丝不动**（gl 与 bookedAmount 同步增长），变了就是取数口径错——真机因此抓出坑 44。真机：93 条流水 → 90 张凭证（+3 条零金额跳过），`unbookedAmount` 3,940.8436 → 3,258.0000，`glAmount` 61,194.1352 → 61,876.9788，`bookedVariance` 恒 −896.2；关账后结转 `PZ20261221-139`、年结 `PZ20261221-140`，资产负债表 79,453.5956 平衡。**明确不做**：盘点盈亏与库存修正记账（M42 候选）、调拨与状态转移记账（金额自动抵消）、人工成本/制造费用归集路径、生产订单结算差异分摊（SAP `KO88`）、WIP 期末报表、在制品明细账页面。设计见 `docs/production-cost-voucher-design.md`

**盘点盈亏 / 手工库存修正记账（M42，零迁移）**：补齐存货记账的最后一块业务——盘点差异与手工库存修正也进总账，`unbookedAmount` 归 0。**一步进损益，不建 `1901 待处理财产损溢`**：盘盈借 `1405` / 贷 `6602 管理费用`，盘亏反向（中小企业没有核销单与核销审批流，只挂 1901 不核销比不做更糟；将来若要对齐用友/金蝶的两段式，只需换对方科目 + 加核销单）。端口 `StockAdjustVoucherPort`（`common.spi`，finance 实现 `StockAdjustVoucherPoster`），inventory/openapi 都不反向依赖 finance，`ObjectProvider` 可选注入、finance 未装则只改台账。**七条口径**：① **一张盘点单按「单据净额」只出一张凭证**——同一张单可能既盘盈又盘亏，明细在 `inv_check_item`、账页在 `inv_transaction`，凭证只表达「这张单对 1405 与 6602 的净影响」；净额为 0（账实相符或盈亏相抵）**不生成凭证、也不占幂等键** ② **幂等键**：盘点 `bizType=INV_CHECK` + 盘点单 id；手工修正 `bizType=MANUAL_ADJUST` + **流水 id**（手工修正没有业务单据，一笔修正恰好一条流水） ③ **金额取流水 `cost_amount`，不重算**（重算会让补出来的金额与流水对不上），`amount` 恒正、方向只由「增/减」决定（坑 44 的翻版） ④ **手工修正方法改名**：`InventoryService.writeTransaction` 两个重载返回 `InvTransaction`（原来只回 id），并新增 `increaseTx / decreaseTx / adjustQtyTx`，原 `increase/decrease/adjustQty` 签名与返回语义保持不变——要拿流水就必须加 `Tx` 后缀的出口，别改原方法的返回值语义（10 处调用点里只有成本重估用过返回值） ⑤ **记账与库存变动同事务**：`InventoryController.adjust` 与 `InvCheckService.markApproved` 都 `@Transactional`，期间已关账抛 `30004` → 整单回滚（单仍 `DRAFT`、流水 0 条、库存未改） ⑥ **`CHECK_IN/CHECK_OUT/OTHER_IN/OTHER_OUT` 已进 M40 的 `BOOKED_TRANS_TYPES`**，历史流水必须跑 `POST /api/v1/finance/stock-adjust/backfill`（权限 `fin:period`），**且白名单与补账必须同批上线**（见坑 47） ⑦ **账页中文名**：`OTHER_IN/OTHER_OUT` 目前只由手工修正写入，所以叫「库存修正增/减」，不叫「其他入库/出库」。**验收判据**：`unbookedAmount → 0.00`，`bookedVariance` 在补账与新增业务前后**纹丝不动**（恒 −896.2）。真机：补账 7 张（105 / −42 / −52.5 / 1,050 / −52.5 / 1,980 / 270，凭证日期取业务日 12-05/12-14/12-16），线上盘点 `CK20261221-001` 净额 +3 @13.2787 − 2 @6.2 = 27.4361 出一张凭证、手工修正增 12.4 / 减 13.2787 各一张；关账 164 张凭证 89,087.0253 → 重结转 `PZ20261221-151`（12,328.7648，6602 由贷 975 变借 2,309.5574）→ 年结 `PZ20261221-152`（7,109.647）；资产负债表资产 82,738.1530 = 负债 89,847.8 + 权益 −7,109.6470（diff 0），估值终值 `759 / 66,231.8530 / booked 66,231.8530 / unbooked 0.00 / gl 65,335.6530 / bookedVariance −896.2`。**明确不做**：调拨与状态转移记账（金额成对自平）、`1901` 两段式、盘亏责任认定与赔偿分摊（1221）、手工修正改造成正式单据（仍无单号，凭证 `biz_no` 为空）、按物料类别/仓库配置多套对方科目、盘点差异税会差异。设计见 `docs/stock-adjust-voucher-design.md`

**采购退货单（M43，V51 建表 + V52 权限补丁）**：补齐「来料不合格」的正规出口——M43 之前只能走手工库存修正减，库存减了但**应付没减、订单显示收满**。独立单据 + 必须引用原入库行（对标 SAP `MIGO 122` 退货、Oracle RTS、Odoo `stock.return`、用友/金蝶红字入库单），单号 `PT{yyyyMMdd}-{seq}`，表 `purchase_return` / `purchase_return_item`，`purchase_receive_item` 加 `returned_qty`。**七条口径**：① **必须引用原入库行、价格强制取原入库单价**——`ReturnCreateRequest` 只收 `receiveItemId + quantity`，前端传价一律忽略，服务端回查 `purchase_receive_item.price` ② **可退数量 = 已入库 − 已退**，累加 `returned_qty` 与 `GREATEST(received_qty - qty, 0)` 用 `setSql` 走库内计算，不用「先查再写」 ③ **冲减的是原入库单那一行应付**（`ArapService.reducePayable`），守卫「可冲减 = amount − settled − invoiced」，超了抛 `30002` 并点名「已核销 X、已开票 Y，可冲减只剩 Z（需先红冲发票或反核销）」；0 金额入库没有应付行时返回 null 不算错 ④ **出库按原价**（`InventoryService.decreaseAtCost`），结存均价重算 `(oldTotal×oldCost − qty×unit)/newTotal`，不用当前均价 ⑤ **库存变动、应付冲减、凭证（借 2202 / 贷 1405）同事务**，任一失败整单回滚（测试 `stockNotEnoughRollsBack` / `closedPeriodRollsBack` 锁死）⑥ **`PUR_RET` 是第七个进账类型**（`BOOKED_TRANS_TYPES` + 账页中文名「采购退货」），`bookedVariance` 前后**恒 −896.2**；前端三处映射（`Stock.vue`/`Batch.vue`/筛选）此前写成不存在的 `PUR_RETURN`，已纠正 ⑦ **订单行 `received_qty` 回减**，退回后订单可再次收货（`orderCanReceiveAgainAfterReturn`）。真机：`PT20261221-001` 退 2 件 @50 = ¥100，库存 150→148、均价 6.2→**5.6081**、入库行 `returned_qty=2`、应付 200→100、凭证 `PZ20261221-153`、订单行 4→2、估值 `757 / 66,131.8530 / unbooked 0.00 / gl 65,235.6530 / bookedVariance −896.2`；测试 `PurchaseReturnTest` 16 例。**明确不做**：红字发票/退款、反核销（`fin_settlement` 无作废动作）、退到待检/不合格品库、退货原因主数据表（现在是常量 `QUALITY/OVER_DELIVERY/WRONG_ITEM/PRICE/OTHER`）、跨入库单合并数量、退货损失与索赔、自动重开已关闭采购订单、无来源的直接退货。设计见 `docs/purchase-return-design.md`

**销售退货单（M44，V53 建表）**：补齐销售侧的同款缺口——M44 之前客户退货只能走手工库存修正增，后果是**三本账同时错**（库存回来应收没减、收入与成本不回冲导致毛利虚增、订单显示已发满无法补发）。独立单据 + 必须引用原出库行（对标 SAP 退货订单 RE + 退货交货 651 + 贷项凭证、Oracle RMA、Odoo `stock.return`、用友/金蝶红字发货单），单号 `XT{yyyyMMdd}-{seq}`，表 `sales_return` / `sales_return_item`（头多一列 `total_cost`：售价与成本分开记），`sales_delivery_item` 加 `returned_qty` / `cost_amount`。**七条口径**：① **必须引用原出库行、售价强制取原出库售价**——`SalesReturnCreateRequest` 只收 `deliveryItemId + quantity`，前端传价一律忽略 ② **一张退货单只挂一张出库单**（`deliveryId` 必填）；`customerId`/`warehouseId` 可选但传了就必须与出库单一致，跨客户/跨仓请拆单 ③ **可退数量 = 已出库 − 已退**（`quantity − returned_qty`），审核时 `setSql` 库内累加 ④ **冲减的是原出库单那一行应收**（`ArapService.reduceReceivable`，镜像 `reducePayable`，守卫「可冲减 = amount − settled − invoiced」）⑤ **回库存按原出库成本**，批次按原 `SALE_OUT` 流水数量比例摊回原批次、尾差给最后一批；查不到流水时退化为按行批次整体回冲 ⑥ **四行凭证分两组拼**：成本 > 0 才加「借 1405 / 贷 6401」，收入 > 0 才加「借 6001 / 贷 1122」——`FinanceService.post` 会拒 0 金额分录（坑 35）⑦ **`SALE_RET` 是第八个进账类型**（`BOOKED_TRANS_TYPES` + 账页中文名「销售退货」），`bookedVariance` 前后**恒 −896.2**。另两条：**不回减 `delivered_qty`，改在 `allowableToDeliver` 里认已退量**（见坑 51）；**`close` 作废不回滚已发生的库存/应收/凭证**（坑 18，测试 `deleteOnlyDraftOrRejected` 锁死「作废后库存仍是 92」）。真机：`XT20261222-001` 退 1 件 @100（来源 `SD20261221-002`），售价 100 / 成本 **13.2787**（出库流水 26.5574 ÷ 2），库存 115→**116**、均价不动，出库行 `returned_qty 0→1`、`cost_amount` 按流水兜底回写 26.5574，应收 200→100，凭证 `PZ20261222-001`（1405/6401 13.2787 + 6001/1122 100），估值 `758 / 66,145.1317 / unbooked 0.00 / gl 65,248.9317 / bookedVariance −896.2`；测试 `SalesReturnTest` 17 例，浏览器回归 21/21。**明确不做**：红字发票/贷项凭证、退款单与换货单、反核销、退到待检/不合格品库、退货原因主数据表（常量 `QUALITY/WRONG_ITEM/OVER_DELIVERY/PRICE/OTHER`）、跨出库单合并数量、退货计划与 RMA 号、退货损失与索赔、运费/保险分摊、自动重开已关闭销售订单、无来源的直接退货。设计见 `docs/sales-return-design.md`

**核销作废 / 红冲（M45，零迁移）**：M37 把核销做成「流水 + 凭证同事务」，但没有回头路——收款填错金额、银行退票、客户撤销付款时，账面已核销而钱没到，只能靠「再记一笔反向核销」（`settled_amount` 只加不减，做不到）或直接改库（三处同改，漏一处就账实不符）。M45 补上正规动作 `POST /api/v1/finance/settlements/{id}/reverse`（权限复用 `fin:settle`），**零迁移**：`fin_settlement.status` 列 V12 就有，红冲凭证靠 `bizType=SETTLE_REVERSAL + bizId=核销单 id` 反查，不加列。**六条口径**：① **红冲，不是 void**——原核销凭证保持 `POSTED`，另出反向凭证（`voidVoucher` 要求原日期所在期间开放，而核销常落在已关账月份，物理上冲不了；且 void 让凭证从账页消失，不合留痕）② **红冲日期取「作废当天」**，与原核销日期无关（与 M37 补账「取原核销日期」刻意相反：补账补历史，红冲记今天）③ **结算科目取原核销的 `method`**（CASH→1001、BANK/OTHER→1002），不能取当天默认，否则出现「1001 少了、1002 多了」④ **应收/应付 `settled_amount -= amount` + 状态重算**（0→OPEN、满→SETTLED、否则 PARTIAL），金额与状态必须一起回 ⑤ **只作废 `status=NORMAL` 且原凭证仍 `POSTED` 的核销**（凭证已被手工 void 时账簿里这笔钱本就没了，再回退应收是双重否定）⑥ **红冲凭证 + 核销状态 + 应收应付回退同事务**，任一失败整笔回滚（测试 `closedPeriodRollsBack` 锁死「关账时状态仍 NORMAL、应收未回退、无红冲凭证」）。另两条：`backfillSettlementVouchers` 只挑 `NORMAL`，作废行不会被重新补账；`SETTLE_REVERSAL` 不进 `BOOKED_TRANS_TYPES`（不碰 1405），`bookedVariance` 前后恒 −896.2。真机：应收 `YS20261221-002`（100 元）核销 60+40 → SETTLED，作废第二笔（CASH）→ 红冲 `PZ20261222-004` **借 1122 40 / 贷 1001 40**、应收回 60 PARTIAL、原 `PZ20261222-003` 仍 POSTED；前端再作废第一笔 → `PZ20261222-005`、应收回 **未核销 ¥0.00**；科目余额 1001 **借 40 / 贷 40 → 期末 0**、资产负债表 **diff 0 / balanced true**、估值 `bookedVariance −896.2`。测试 `SettlementReversalTest` 10 例，浏览器回归 21/21。**明确不做**：反核销单、物理删除核销行、作废红冲凭证本身、部分作废、审批流、银行退票单据、多币种、现金流量表的「冲销匹配剔除」（净额正确，流入+流出双增是红冲固有代价，SAP `FB08` 同理）。设计见 `docs/settlement-reversal-design.md`

**红字发票（M46，V54）**：M43/M44 冲减应收/应付的守卫文案写着「需先红冲发票或反核销」——反核销 M45 补了，红冲一直没入口；而 `voidInvoice` 当时**没有任何时间约束**，跨月也能作废、还会释放税局号码供复用，与税务口径（当月作废、跨月红冲）相反。M46 补 `POST /api/v1/finance/invoices/red`（权限 `fin:invoice:red`，id 动态取号落到 149，V54）。**九条口径**：① 红字金额存**正数** + `direction='RED'`，保留 `ck_fin_invoice_amount CHECK (amount>0)`，净额一律 `SUM(CASE WHEN direction='RED' THEN -amount ELSE amount END)` ② 红字必须引用原票、原票必须仍 `ISSUED`、红字不能再生红字 ③ 上限 = 原票金额 − 已开票红字累计（DRAFT/VOID 不占额度），行级按 `original_item_id` 汇总已红冲数量 ④ `issue` 按方向分支：正常票 `+amount`/`+qty`，红字 `−amount`/`−qty`（销项无 `receive_item_id`，行级天然空转）⑤ **`voidInvoice` 必须按 direction 分支**——作废红字要把冲掉的额度 `+=` 回来，这是最容易写反的一行 ⑥ **跨月禁止作废**（判据是 `invoice_date` 的 `YearMonth`，不是 `issued_time`、不是会计期间），文案引导「请改为开具红字发票」 ⑦ 原票已开红字时拒作废原票（否则原票没了红字还挂着，已开票额会变负）⑧ 红字**不生成凭证、不改原票状态、不动退货单**，于是 M43/M44 守卫自然放行、上游零改动 ⑨ 不做价税分离（系统至今无税率字段）。单号 `HZ{yyyyMMdd}-{seq}`；挂退货单时金额 ≤ 退货单金额（`ReturnAmountTrace` SPI，见坑 53）且同一退货单+同一原票只能红冲一次（部分唯一索引 `uk_fin_invoice_red_biz`）。**行为变更**：存量往月发票的作废入口全部关闭（两个老测试都以 `LocalDate.now()` 开票，不受影响）。真机：`JX20261222-001` 跨月（2026-11-15，100 元）→ 红冲 50 → 应付 100→50、入库行 2→1、原票仍 `ISSUED`；红字作废 3 次每次都把额度精确加回，末态保留 1 张 `ISSUED` 红字（应付 50）。测试 `CreditNoteTest` 13 例，浏览器回归 25/25。**明确不做**：价税分离、金税/红字信息表对接、红字审批流、反核销（M45 已交付）、红字与凭证联动、作废号码重新启用、行级已红冲量物化列。设计见 `docs/credit-note-design.md`


**客户信用额度与逾期管控（M47，V55）**：`base_customer.credit_limit` 从 V3 就在却全项目零引用——M37–M46 把财务闭环补完，销售侧却可以无限挂账。M47 补三道闸 + 一个视图。**八条口径**：① **额度 0 = 不控**（SAP「未维护额度即不检查」），`credit_check` ∈ {`WARN` 放行, `BLOCK` 拒绝} ② **敞口 = 未结应收 + 已审核未交订单**，两段都要算（只算应收则下单阶段恒 0）③ **订单审核排除自身、出库审核不加本单**（写反的症状：额度刚好够却被拒）④ **退货释放额度**：信用口径不认 `returned_qty`（见坑 54），`remaining = quantity − delivered_qty` ⑤ **逾期规则独立于 WARN/BLOCK**：`credit_overdue_days > 0` 时最长逾期 ≥ 阈值直接拒，`due_date IS NULL` 按不逾期 ⑥ **三个检查点**：订单 `submit` 预检（放行/警告）、订单 `markApproved` 硬校验、出库 `markApproved` 硬校验；草稿不查、`SUBMITTED` 在审不占额度（否则两单在审互相挤占）⑦ **校验必须在写操作之前**：拒单时单据状态、库存、`delivered_qty` 一个都不许动 ⑧ **软校验不加锁**：并发最多超一张单，换取零锁开销。错误码 `CREDIT_LIMIT_EXCEEDED(30005)`，文案含「额度/已占用/本单/超出」四个数，销售照数字就能处理。接口：`GET /sales/credit`（视图，客户扫描上限 2000、超限置 `truncated`）、`GET /sales/credit/check`（预检，权限 `hasAnyAuthority('sales:credit','sales:order','sales:delivery')`——只读，跟着业务页走）、`GET /sales/credit/{customerId}`（明细）、`PUT /base/customers/{id}/credit`（唯一写入口，只改三列不碰 `creditDays`）。视图行 `usageRate` 允许 >100、`available` 允许为负，额度 0 时两者为 `null`（不是 0）。前端：新页 `/sales/credit`（占用率进度条 + 敞口 tooltip 拆两段 + 逾期天数金额合一列）、订单弹窗信用条（选客户/改金额即预检，超限标红但**草稿仍可保存**）、客户页两字段与两列。真机（CUS-AN）：额度 1000 时预检 500 → OK、700 → BLOCK；订单 600 过、700 拒（30005 四个数）；出库不加本单通过；额度调低到 1000 后出库 10 件被拒且库存 242 与 `delivered_qty` 纹丝不动；逾期 40 天/阈值 30 → 拒，阈值 0 + 额度 0 → 放行。测试 `CreditLimitTest` 15 例；定向回归 57 例（承诺写回/达成率/销售退货/红字发票）全绿；浏览器回归 32/32。**明确不做**：SAP 式信用控制范围/风险类别、超额特批审批流、自动冻结解冻订单、供应商侧对称管控、强一致并发锁、额度变更历史表、MES 联动、客户停用联动。设计见 `docs/credit-limit-design.md`



**空壳或未做**：税务电子发票对接。（`yichen-erp-workflow` 已不是空壳：M30 引擎核心 + 8 类单据接入 + 角色删除引用校验 + 前端全交付；**只差「列表审批列」刻意不做**——状态列已表达待审，再加列会让台账超宽）

**单据审批流（M30，Flowable 7 只做执行引擎）**：`ACT_*` + `flw_*` 47 张表由 Flowable 自建自升级（**Flyway 原则的唯一例外**）；`sys_approval_rule` / `sys_approval_step` / `sys_approval_link`（V41）是我们自己的规则与留痕，线性步骤链在提交时动态生成极简 BPMN（`userTask + candidateGroups`，或签、无网关）。8 类单据接入（PR/PO/采购入库/SO/销售出库/盘点/调拨/状态转移，发票不接），每条链的审批权限码 = `<模块>:<单据>:audit`，`biz_type → 权限码` 映射写死在 `ApprovalSupport`（新增单据类型要同步改两处）。**四条口径最容易被改坏**：① **无匹配规则 = 不起流程、单据停 `SUBMITTED` 等人点「通过」**，不是自动通过（C3 v2，改动它会连带改掉 200 例既有断言与 MES 推送单行为）；② **业务落地与最后一步审批同事务**，回调抛异常则整单回滚、任务仍待办；③ **M15 质量放行走 `markApproved`（系统代审）**，绝不能改回 `approve`——否则一旦给状态转移配了规则，MES 放行会静默变成「等人审」；④ **单据作废（close）必须一并 `cancel` 流程**，否则待办里挂着已作废的单。设计见 `docs/approval-workflow-design.md`。**接口契约**：`GET /workflow/{bizType}/{bizId}/state` 的逐级明细字段是 `records`，动作值是 `APPROVED` / `REJECTED` / `PENDING` / `CANCELLED`（**不带 `ACTION_` 前缀**），当步未审的那条 `action=PENDING`；`GET /purchase/orders/{id}` 返回 `data.order` + `data.items`（订单嵌一层）。删角色走 `SysRoleService.deleteRole`（`ObjectProvider<ApprovalRoleUsagePort>` 可选注入、workflow 未装则放行），仍被规则当审批人时抛 `10001`——**停用的规则也算引用**，停用随时会启用。**前端三处最容易被改坏**：① `ElMessageBox.prompt` 取消会 reject，必须 `.catch(() => null)` 且不能用 `doAction(fn, row, '已成功')` 包装（否则取消也提示成功）；② `ApprovalTrace` 用 `watch([bizType, bizId], immediate)`，不要 `onMounted`，否则抽屉复用时会显示上一张单的审批记录；③ 「待办审批」菜单刻意不挂 permission（有权限才有单，任何登录用户都该看得见），「审批规则」挂 `sys:approval`

**采购申请审批回执（M31，MES 消费 ERP 审批状态）**：`GET /api/v1/open/v1/purchase/requisitions/status` 的 `RequisitionProgressView` 加 5 字段（`approvalStatus` / `ruleName` / `currentStep` / `totalSteps` / `rejectReason`），**不新增接口、不加迁移**。审批进度走 `common.spi.ApprovalTracePort`（workflow 侧 `ApprovalTracePortImpl` 实现）`ObjectProvider` 可选注入——openapi 不能反向依赖 workflow，缺失时全行填 `NONE` 且不能 500。三条口径：① **审批状态与单据状态是两个字段**：无规则停 `SUBMITTED` 与「审批中」在单据状态上完全相同，只有 `approvalStatus` 能区分；② **`NONE` 不等于通过**（从未起流程 / 流程被作废连带取消 / 审批模块未安装三种来源）；③ **进度只取 `sys_approval_link` 快照**（一单取最新一条 `deleted=false`），驳回原因取 Flowable `ACT_HI_PROCINST.DELETE_REASON_` 去「驳回：」前缀，与 `ApprovalStateView.rejectReason` 同源，批量一次取完不做 N+1。配套在 MES 侧修掉一个真缺陷：`findSameSnapshotToday` 命中复用前必须先查「ERP 侧仍存活」（`{SUBMITTED, APPROVED, CONVERTED}`，无 `erpBizNo` 视为存活），否则被驳回的单会被当成「今天已推过」复用，页面报「复用批次 RP-…」而 ERP 里那张单是 `REJECTED`；**回查失败保守不复用**（错复用 = 静默丢需求，多建单至少可作废）。

**会计期间关账（M32，V42）**：`fin_period`（`period` yyyy-MM / `status` OPEN|CLOSED / `closed_*` / `reopened_*` / `reopen_reason`），**无行 = 未关账**，不预生成未来期间、也不在 `fin_voucher` 上加 `period` 列（与 `to_char(voucher_date,'YYYY-MM')` 双份真值早晚不一致）。准入只有两处：`FinanceService.post`（一处拦截覆盖业务审核、成本重估、手工记账）与 `voidVoucher`；关账前置三条校验（不能关未来月份 / 期间内无借贷不平衡凭证 / 不能重复关），反关账**只能反最近一个已关期间**且必须填原因、只把状态改回 OPEN 不删行。权限三档：`fin:period`（菜单）/ `fin:period:close` / `fin:period:reopen`。**最容易被误解的一条**：业务单据的凭证日期都是 `LocalDate.now()`，所以关账拦的是「往该月补账 / 改账 / 冲账」（成本重估回填原日期、冲销、关掉当月后当天审核），**不是**「拦住上月单据今天审核」——页面提示必须原样写清。三件已验证的事实：关掉 2026-12 后审核入库单报 `30004` 且单据仍 `DRAFT`、库存流水 0 条（整单回滚）；反关后同一张单审核通过、凭证日期落 2026-12；已关期间凭证冲销报 `30004`。设计见 `docs/period-close-design.md`。（结转损益已由 M33 单独交付，见下段。）

**期末结转损益（M33，V43）**：把损益科目（`category IN (INCOME,EXPENSE)`）**截至期末的累计余额**结平到 `4103 本年利润`（新增科目，`category` 新增枚举 `EQUITY`，前端 `SubjectBalance.vue` 的 `CATEGORY` 映射已补「所有者权益」）。**不加表**：结转凭证复用 `fin_voucher`，`biz_type='PERIOD_CLOSING'`、`biz_id=fin_period.id`、`voucher_date=期间末`，靠 `uk_fin_voucher_biz` 保证一期一张。四条口径最容易被改坏：① **结转额取累计余额不取本期发生额**——本期法遇到历史漏结转就把残额永久留在损益科目上（M34 之前系统没有期初余额体系，这条口径更是唯一选择）；② **`PERIOD_CLOSING` 是唯一一个能往已关账期间记账的 bizType**（`FinanceService.post`/`voidVoucher` 的唯一豁免，系统没有手工记账 HTTP 入口，外部构造不出）；③ **利润表 `ArapService.profitReport` 必须 `ne(bizType, PERIOD_CLOSING)`**，否则结转一次 6001 被借平、6401 被贷平，收入与成本同时归零（有测试锁死）；④ **反结转 = 逻辑删除结转凭证 + 分录，不是置 VOID**——`uk_fin_voucher_biz` 是 `WHERE deleted=FALSE` 的部分索引，VOID 会占位让重新结转撞索引；反结转只允许对已关账期间、且只允许反最近一个已结转期间。配套：`ProfitReportRow.yearProfit`（4103 截至期末贷方净额）、`PeriodView.closingStatus`（NONE/POSTED/VOID）、权限 `fin:period:closing`(133)、接口 `POST /finance/periods/{period}/closing` 与 `/closing/rollback`。**利润表与科目余额表口径刻意不同**：利润表排除结转凭证，余额表包含（余额表看的是真实凭证）。设计见 `docs/profit-transfer-design.md`；年末「本年利润 → 未分配利润」不做（要先有会计年度概念）。

**期初余额录入（M34，V44）**：账套启用前的科目余额落成**一张 `biz_type='OPENING'`、`biz_id=0` 的普通凭证**（`biz_no='期初-{period}'`），**不建表**——`uk_fin_voucher_biz` 天然保证「一期账套只有一张期初」，`biz_id` 是 `NOT NULL` 所以用 0 当账套级哨兵。期初日期由后端按「启用期间首日 − 1 天」算，前端只选 `yyyy-MM`、不能传日期，并拒绝未来月份。**只允许 ASSET / LIABILITY / EQUITY，禁 INCOME/EXPENSE**：会计上期初的损益类余额必然为 0，而且这一条让利润表免于被污染（期初里不可能出现 6001/6401，`ArapService.profitReport` 不需要再加排除条件）。重建 = **逻辑删除旧凭证 + 旧分录再 `post`**（不置 VOID，否则占住部分唯一索引让重录撞索引，M33 同款坑），顺序必须「先删旧再 post」，反过来就是 `DuplicateKeyException`。科目余额表改标准三段式：`openingBalance`（`voucher_date < from` 的累计）+ `debitTotal`/`creditTotal` + `balance`（**语义从「本期净额」变成「期末余额」**）；`from = null` 时期初一律 0（没有起点就没有期初），行集合扩成「期初有余额 **或** 本期有发生额」——只有期初没有本期发生的科目必须在表里，否则期初列的数据没有行可放。`OPENING` 与 `PERIOD_CLOSING` 一起进 `PERIOD_CLOSED_EXEMPT` **常量集合**（不要写成 `if` 套 `if`，出现第三个例外只改一处）。配套：`GET /finance/opening`（含 `laterVoucherCount`，期初日之后已有凭证时只提示不拦）、`GET /finance/opening/subjects`（只回可选科目 + 已用标记，比前端过滤可靠）、`POST /finance/opening`，权限 `fin:opening`(134) / `fin:opening:write`(135)，V44 顺带补 `1001 库存现金`、`1002 银行存款`（无代码引用，零风险）。设计见 `docs/opening-balance-design.md`。

**资产负债表（M35-A，V45）**：`GET /api/v1/finance/reports/balance-sheet?date=`（权限复用 `fin:report`，**不新增权限**）返回 `rows[]` + `unmapped[]` + `totalAssets/totalLiabilities/totalEquity/totalLiabEquity/diff/balanced`，两列（期末 = 截至 `date`，年初 = 截至上一年 12-31）。**不建 FSV 报表模板表、不落快照**：数据来源直接复用 `FinanceService.subjectBalance(null, asOf)`（它就是「截至某日各科目余额」，期初/方向/不做 join 全部继承），年初列再调一次同一方法取上年末。行定义硬编码在 `BalanceSheetService.ROWS`（资产=货币资金1001,1002 / 应收账款1122 / 存货1405；负债=应付账款2202；权益=实收资本4001 / 本年利润4103+全部损益 / 未分配利润4104）。**四条口径最容易被改坏**：① **合计行按「整类科目求和」而不是「明细行相加」**——明细相加会让「新增科目忘配行」变成静默少算且报表仍然「平」，另外单独回 `unmapped[]`（有余额但没配行的科目）提示；② **未结转的损益必须并入「本年利润」行**——已结转时损益净额为 0 不会重复、反结转后 4103 归 0 仍正确、部分结转也正确；③ **不平（`diff≠0`）照实返回不抛异常**，正常账套不平只剩「科目 `category` 缺失或非法」一种原因，要让人看得见而不是 500；④ **报表日参数是 `date` 不是 `asOf`**，与 `/finance/reports/profit` 的报表口径一致，省略取今天。资产类贷方余额**照原样显示负数、不做应收/应付重分类**（重分类要按明细账龄，留到后面）。V45 只补两个权益科目 `4001 实收资本`、`4104 未分配利润`（`WHERE NOT EXISTS (id / code)` 兜重复），不加表。设计见 `docs/balance-sheet-design.md`。

**年度结转（M35-B，V46）**：把 4103 本年利润在年末结平到 4104 未分配利润，`GET /api/v1/finance/years`（`fin:period`）+ `POST /finance/years/{year}/closing`、`/closing/rollback`（`fin:period:year`，V46 权限 id=136）。**不建会计年度表**：年度 = 自然年，从 `voucher_date` 现算，年度末恒等于 `{year}-12-31`；**年结状态 = 一张凭证**（`biz_type='YEAR_CLOSING'`、`biz_id={year}`、`biz_no='年结-{year}'`、`voucher_date={year}-12-31`），靠 `uk_fin_voucher_biz` 保证一年一张，不新增页面（区块挂在既有 `/finance/periods` 顶部）。**四条前置**：该年度 12 月已关账 → 12 月已结转损益 → 4103 年度末余额非 0 → `{year}` 必须晚于所有已年结年度（**禁逆序补做**，否则 4103 会变借方）。**三道逆向守卫（改了 M32/M33 行为）**：反年结要求「该年度 12 月仍已关账 + 无更晚已年结年度」；`ProfitTransferService.rollback` 与 `FinPeriodService.reopen` 各加「该年度未年结」守卫，三处都**直查 `FinVoucherMapper.countYearClosing(year)`**，不让 `YearClosingService` 与它们互相注入（构造环，坑 29）。`YEAR_CLOSING` 与 `OPENING` / `PERIOD_CLOSING` 一起进 `PERIOD_CLOSED_EXEMPT` 常量集合（唯一三个能往已关账期间记账的 bizType）。**一条已知现象**：年结凭证日期是 `{year}-12-31`，在 12-31 之前查「当天」的资产负债表看不到年结效果（仍显示本年利润有值），改成 12-31 才对——与 M33 期间末凭证同性质，属会计正确行为，不是缺陷。设计见 `docs/year-closing-design.md`。

**现金流量表（M36，V47）**：`GET /api/v1/finance/reports/cash-flow?from=&to=`（权限复用 `fin:report`，**`from` 必填**——没有起点算不出期初）。**不建表**：现金科目与现金流项目都是科目属性，`fin_account` 加 `is_cash` / `cash_flow_category`（OPERATING / INVESTING / FINANCING）/ `cash_flow_item` 三列，V47 按 code 预置 11 个科目的归类。**五条口径**：① **现金流 = 含现金科目的凭证按「对方科目」归类**，`cashNet = Σ借 − Σ贷 over 现金分录`，为 0 整张跳过（账户划转不是现金流）；② 一笔现金流按非现金分录**金额占比**拆项目、最后一项补差；③ 归类挂非现金科目，没配的进 `unmapped[]` 但金额仍计入净增加额（不能静默丢）；④ **`OPENING` 期初凭证不是现金流但它的现金算进期初**——期初现金 = `voucher_date < from` 的现金余额 + 日期落在区间内的 OPENING 现金净额，否则「区间覆盖期初日」时会把期初算成流入；⑤ 三节净额 + unmapped == 期末 − 期初，不平照实返回 `diff`。项目顺序写死在 `CashFlowService.ITEM_ORDER`（准则顺序），不在列表里的自定义项目名追加到节末尾。设计见 `docs/cash-flow-design.md`。（M37 补上收付款记账后真机已出真数：销售收现 250 / 购货付现 -157.5 / 净增 92.5，见下段。）

**收付款记账（M37，无迁移）**：`ArapService.settle()` 核销时**同一事务内**调 `FinanceService.post` 生成凭证——收款 借 `1001`/`1002` 贷 `1122`，付款 借 `2202` 贷 `1001`/`1002`；`bizType` 分 `RECEIPT` / `PAYMENT`（方向是报表与审计的第一分类位），`bizId = fin_settlement.id`，靠 `uk_fin_voucher_biz` + `post` 的 bizId 幂等保证「一张核销单一张凭证」。**七条口径**：① **记账失败 = 整笔回滚**（含核销日期落在已关账期间 → `30004`，`settled_amount` 不变、流水不留行）——允许「核销成功但没记账」正是 M36 发现账实不符的成因；② 结算科目按 `method`：`CASH`→`1001`、`BANK`→`1002`、**`OTHER`→`1002`（暂时按银行存款，票据/第三方支付要先有 1121/1012 与结算方式主数据）**、非法值 `10001`；③ **历史补账是独立接口** `POST /finance/settlements/backfill`（权限复用 `fin:settle`），逐个提交、单条失败不影响其余，**已关账期间单独计数跳过**（`skippedPeriodClosed`），凭证日期取**原核销日期**不是今天；④ **不自动反关账**——反关账是财务决策；⑤ 报表零改动（M36 的 `is_cash` 与 `1122`/`2202` 归类让三张报表自动出数）；⑥ 核销记录返回 `voucherDocNo` / `voucherStatus` 两个 `@TableField(exist=false)` 展示字段（一次 `in` 回填，不做 N+1）；⑦ **核销作废/红冲不做**（要牵出「作废核销 → 冲销凭证 → 恢复 settled_amount」整套状态机）。设计见 `docs/settlement-voucher-design.md`。真机实测：15 条历史核销补 15 张凭证（`RECEIPT` 5 张 250 / `PAYMENT` 10 张 157.5），`1002` 20000→20092.5、`1122` 9560→9310、`2202` -89505.3→-89347.8，资产负债表 90163.0287 平衡，现金流量表净增 92.5。

**往来账期与到期日（M38，V48）**：修掉一个真缺陷——账龄表**四档逾期恒为 0、所有金额落「未到期」**，根因是 `SalesDeliveryService` / `PurchaseReceiveService` 各写死一处 `plusDays(30)`，客户真实账期（月结 30/60、到货 60、现结）无法表达。V48 加 4 列：`base_customer.credit_days` / `base_supplier.credit_days`（`INT NOT NULL DEFAULT 30`，**迁移后行为与改造前完全一致**）、`sales_order.payment_days` / `purchase_order.payment_days`（**可空**）。**七条口径最容易被改坏**：① **不建付款条件表**——账期就是一个整数天数，SAP `T052` 的分期与 2-10 net 30 折扣对中小企业无价值（将来对接映射 `T052-ZTAG1`）；② **订单上的 `payment_days` 可空**，NULL = 跟随往来方账期（客户账期改了这张单跟着变），`30` = 钉死，`0` = 现结；③ **到期日在应收/应付生成时定格写 `due_date` 快照**，不在账龄查询时实时算——客户改账期不该改写已发出的对账单，历史 18 张应收 + 24 张应付一律不重算；④ 优先级 `订单.paymentDays` → `往来方.creditDays` → 30，任一层查不到都不抛异常；⑤ **账期解析放 sales / purchase，不进 finance**（finance 只依赖 common+framework，拿不到 `base_customer`），`ArapService` / `ArapCreateRequest` 零改动；⑥ **账龄表后端代码零改动**（`AnalysisService.aging` 本来就按 `due_date` 分档），只改 `Analysis.vue` 的说明文案；⑦ 越界 `0~365` 报 `10001`，`update` 清空账期必须走 `LambdaUpdateWrapper` 显式 `set`（`updateById` 跳 null）。真机验收：账期 60 / 45 / 90 / 20 四组单据到期日逐个对上（`2026-10-31` / `2026-10-16` / `2026-11-30` / `2026-09-21`），账龄表第一次出真数（应收 `31-60 300` + `61-90 200`，应付 `1-30 200` + `90+ 300`）。设计见 `docs/payment-term-design.md`。**一条前端通用坑**：`BaseList.vue` 的 `el-input-number` 默认 `:precision="f.precision ?? 2"`，天数/件数/次数这类整数字段必须显式 `precision: 0`，否则 `60` 显示成 `60.00`。

**固定资产（M39，V49）**：`fin_asset`（卡片）+ `fin_asset_depreciation`（折旧明细），新科目 `1601 固定资产` / `1602 累计折旧` / `6602 管理费用` / `6711 营业外支出`（V49 种子 id 12~15、`tenant_id=1`，照 V44/V45 的 `WHERE NOT EXISTS` 写法）。**八条口径最容易被改坏**：① **不建资产类别主数据表**——类别是枚举（HOUSE/MACHINE/VEHICLE/ELECTRONIC/FURNITURE/OTHER），折旧科目统一固定，`asset_category` 留作映射 SAP `ANLA-ANLKL`；② **只做年限平均法**（`depreciation_method` 只接受 `STRAIGHT_LINE`，非法值 `10001`）；③ **月折旧额与残值在启用时定格落卡片**（同 M38 `due_date` 的快照思路），启用后禁改原值/年限/残值率（要改就报废重登记）；④ **折旧按月批次计提**，明细落子表、凭证只出一张汇总（借 6602 / 贷 1602），**`biz_id` 用 `yyyyMM` 整数**（如 `202611`）不是 `fin_period.id`——计提时期间通常还没关账、`fin_period` 无行拿不到 id；同一 bizType 内 `biz_id` 语义必须唯一（购入/处置用 `asset.id`、折旧用 yyyyMM）；⑤ **反计提 = 逻辑删除行 + 逻辑删除凭证**，不置 `VOID`（`uk_fin_voucher_biz` 是 `WHERE deleted=FALSE` 部分索引，同 M33）；只能反最近一期；⑥ **处置只做报废**（借 1602 已提全额 + 借 6711 净值 / 贷 1601 原值），不做出售（要增值税销项 + `1606 固定资产清理`）；⑦ **资产负债表加「固定资产」行 = 1601 + 1602**，零特殊代码——1602 是 ASSET 类，贷方余额在 `subjectBalance` 里就是负数，相加即净值（与「货币资金 = 1001 + 1002」同模式）；⑧ **只有「启用」才记购入凭证**（借 1601 贷 1002），草稿卡片不产生任何凭证，可反复改。**欠期拦截**：一次批量计提要求每台资产从启用期间到目标期间逐个补齐，缺哪几个月直接报 `10001` 列出来（一次点击生成 5 张凭证会让人不知道账从哪来）。真机构造：12000/5%/24 期 → 残值 600、月额 475、购入 `PZ…-033`；6000/0/12 → 月额 500；11 月计提 2 台 975（`biz_id=202611`）；反计提→重提凭证号正常递增不撞索引；报废 A → 1602 借 475 + 6711 借 11525 / 1601 贷 12000；资产负债表 11-30 固定资产 17025 → 报废后 5500，`diff=0`。**明确不做**：双倍余额递减/年数总和/工作量法、资产出售、启用后改原值/年限/残值率、转移与盘点、减值准备、在建工程转固、按部门分摊折旧、卡片与采购订单/发票自动关联、税会差异两套台账、台账导出与条码打印。设计见 `docs/fixed-asset-design.md`。（一条口径缝隙：M34 期初余额里录的 1601 不进卡片，历史资产无法用本模块计提折旧，资产负债表按科目余额出数、不受影响。）

**阶段明细**：每次改动的范围、验收口径与踩坑已拆到 `docs/progress-log.md`，需要追溯时再查。

**关键坑（新增）：**
- **「期间」不要落成凭证表的一列**：`period` 必须恒等于 `to_char(voucher_date,'YYYY-MM')`，一旦落列就有「改日期漏改 period」的不一致；查询/统计一律现算，唯一索引放在 `fin_period` 上
- **关账能拦到谁，取决于凭证日期从哪来**：本项目业务单据全传 `now()`，真正落到历史月份的只有成本重估（回填原日期）与冲销；写页面提示时先讲这句，否则用户会以为关账能挡「上月单据今天审核」
- **反关账保留 `closed_time`：列表不能「有值就显示关账时间」**：反关后行仍是「未关账」却顶着关账时间，肉眼看着像没反成功。未关账状态要显示灰色「曾于 X 关账」，把「曾经关过」当历史而不是当前状态
- **新增页面要加两处：路由 + `layout/Index.vue` 的 `menus` 数组**：侧边菜单不是从 `sys_permission` 生成的，只加路由 `meta.permission` 时页面能直接访问、侧边栏却没有入口（M34 期初余额页就是这么漏的，接口和直连都正常，只有浏览器回归点菜单才发现）。`meta.permission` 管的是「能不能进」，`menus` 管的是「看不看得见」。
- **`@Select` 自定义统计不要手写 `tenant_id`**：租户拦截器会给它自动补条件，手写一遍会变成两个 `tenant_id = ?`（值不同时静默查空）
- **部分唯一索引 + 「反做」改状态 = 重做必撞索引**：`uk_fin_voucher_biz (tenant_id,biz_type,biz_id) WHERE deleted = FALSE` 只认行在不在，不认状态。M33 的反结转若把结转凭证置 `VOID`（不删行），同一期间再结转就直接撞索引。所以「反做」要么走逻辑删除（本项目选这条，数据留库可追溯），要么把 `status` 也写进索引条件。凡是「同一业务键只能有一张有效单据」的表，设计反做动作前先看清索引条件里有没有 `deleted`
- **周期性财务标记不要建实体表，「一年一张」用业务键就够了**：年结状态就是一张 `biz_type='YEAR_CLOSING'`、`biz_id={year}` 的凭证，`uk_fin_voucher_biz` 天然就是「一年只能有一张」的约束，反做走逻辑删除即可重做。建 `fin_fiscal_year` 表等于多一个与凭证不同步的真值源（M35-B 讨论过并否决）。同理「期间」也不落列，一律从 `voucher_date` 现算
- **同一类「一次性 / 周期性」凭证的 `biz_id` 语义必须分开**：`OPENING` 用 `biz_id=0`（一期账套一辈子一张），`YEAR_CLOSING` 用 `biz_id={year}`（每年一张）。全用 0 → 第二年撞索引；全用 year → 期初失去「账套级哨兵」。新增这类凭证时先问「同一 bizType 会有几条」
- **逆向动作的守卫要直查底层表，不要让两个 Service 互相注入**：`YearClosingService` 要拦「反结转」、`ProfitTransferService.rollback` 要拦「反年结」，互相注入就是构造环（同坑 29）。两边各自 `voucherMapper.countYearClosing(year)` 直查，谁也不用认识谁；同理 `FinPeriodService.reopen` 也直查。**三处守卫是同一个判断的复制，改口径时三处一起改**
- **「按凭证配对」的报表不能复用 `subjectBalance`**：余额表按科目聚合，已经丢掉了「哪一行跟哪一行配」，现金流量表必须凭证级取分录再配对；两者唯一能共用的是「截至某日的余额」（本设计用它算期初/期末现金）
- **期初余额要「日期 < from」+「特殊 bizType 特判」两条一起**：只按日期，报表区间覆盖期初日时会把期初凭证算成当期流入；只特判类型，`from` 之前的期初余额会丢。M36 的 `openingCash` 是两段相加，改任一段都要看 `CashFlowTest.openingExcludedButInBalance` 是否还绿
- **缺必填参数 / 参数格式错必须回 `10001`，不能让 Spring 落到通用 `Exception` 分支**：`@RequestParam` 必填时缺参抛 `MissingServletRequestParameterException`、日期格式错抛 `MethodArgumentTypeMismatchException`，两者原先都被 `handleUnknown` 兜成 `10005 系统内部错误`（M36 真机验收第一次就撞到）。已补全局 handler；需要精确文案时用 `required = false` + Service 层校验（如 `from`）
- **「核销 + 记账」必须同事务，记账失败要连核销一起回滚**：M37 之前 `ArapService.settle()` 只改 `settled_amount` + 插流水、不 post 凭证，结果真机 15 条核销 0 张凭证——应收应付虚高、现金流量表恒为 0，而且是**静默**的（页面看着收款成功）。凡是「业务动作必然产生会计后果」的地方，两者必须一个事务；补账类接口要单独设计、并且必须让人看见跳过了几条
- **补账类回填的凭证日期取「原业务日期」不是今天**：用今天会把 12 月的收款记到别的月份，账期错位不可逆。同时补账**绝不能顺手反关账**——反关账是财务决策，接口只能跳过并计数
- **批量测试整类 error + 单类耗时几百秒 = 测试容器被 OOM 杀了**：本机同时跑 yichen-mall / yichen-cloud / MES 三套栈时，Testcontainers 的 PG 会 `FATAL: terminating connection due to unexpected postmaster exit`，随后每个用例 `CannotGetJdbcConnectionException` 且各等 30s。**这不是业务代码坏了**——清理 `label=org.testcontainers=true` 的残容器后单类串行重跑即可。别急着改代码
- **同一家族的第二张脸：`An I/O error occurred while sending to the backend` / `SQL State 08006`**（M38 遇到）。它比上面那条更**具有欺骗性**：单类只花 11~60s、报错栈顶是 `Failed to load ApplicationContext` → `flywayInitializer` → `Error while retrieving the list of applied migrations`，看着像「迁移脚本写挂了」，其实还是容器在跑测试的中途被杀。判据：**BaseEntity 相关的 `@Test` 无一例外全 error、且日志里出现 `08006` 或 `terminating connection`**。处理同一条：清残容器 + 单类串行重跑。想少踩就把 5 类一批改成 1~2 类一批——本机 18 组容器常驻时，Docker 的 15.6GB 顶不住一次起 5 个 Spring 上下文
- **`No space left on device` 是 Docker 虚拟磁盘满，不是宿主磁盘满**：测试报 `could not extend file "base/16384/..."` 时先 `df -h /` 看宿主（往往是「4% 用了 337GB 可用」），真正的空间在 `~/Library/Containers/com.docker.docker/Data/vms/0/data/Docker.raw`。安全的回收顺序：`docker ps -aq --filter "label=org.testcontainers=true" | xargs -r docker rm -f` → `docker builder prune -f`（M38 一次回收 13.48GB）→ `docker image prune -f`（**不带 `-a`**）。**`docker system prune --volumes` 绝对不能跑**——这台机上有 `yichen-postgres` / `yichen-mes-postgres` 的正式数据卷
- **「禁逆序补做」的后果要写进错误提示**：年结先结 2027 再补 2026，会让 4103 在该时点变借方——因为结转额取的是「该年度末的时点余额」，而更晚的年度已经把利润搬走了。只说「不能结」用户不知道该怎么办，必须说「请按年度顺序」
- **`max(doc_no)` 取号必须包含已逻辑删除的行**：反结转逻辑删除凭证后，`BaseMapper` 的常规查询带 `deleted=FALSE`，max 回退到被删那张，新凭证号与已删凭证重号——`uk_fin_voucher_doc_no` 也是 `WHERE deleted = FALSE`，**不报错**，但审计上出现两个同名 PZ 号。已改成 `FinVoucherMapper.selectMaxDocNoIncludeDeleted`（自定义 `@Select`，不手写 tenant_id）。AGENTS.md 早先记过同一坑（采购请购单），凡是「反做=删行」的单据都要对一遍取号 SQL
- **「同一物料不能重复出现」的校验键要跟着单据维度走**：M24-E 让 MES 按需求日拆行后，请购/采购订单里同一物料多个交期是**合法**的，原按物料的去重直接把它判成 40001。键改成 `materialId + "@" + deliveryDate`（空交期归一成同一档），报错文案按「同一物料同一到货日 / 同一交期」分开写。销售订单保持按物料（它没有交期维度），别顺手统一
- **JDBC 读 `DATE` 列拿到的是 `java.sql.Date`，与 `LocalDate` 用 `equals` 永恒不等**：测试断言交期必须 `((java.sql.Date) row.get("delivery_date")).toLocalDate()`；业务代码本来就该用实体字段（MyBatis 已转 `LocalDate`），只有 jdbc 直查的测试要显式转
- **同一个取数要输出两种口径时，抽一个私有方法只换出口**：`/purchase/in-transit`（物料汇总）与 `/purchase/in-transit/dated`（物料 × 到货日）共用 `loadInTransit`，靠 `Σ dated.qty == summary.inTransitQty` 自证一致。各写一套 SQL 迟早出现「两个页面在途数不一样」，而对账时无法判断谁对
- **日期桶要显式带上 null（无交期）那一档**：历史 PO/PR 没有交期，按「有日期的才算在途」会让它们在 MES 侧直接消失（M24-B 真机就少算过 2761）。ERP 侧 `TreeSet(nullsLast(...))` 保留 null 桶，MES 侧把 null 桶当「无日期供给」抵所有行
- **重估的差额乘「整批在手量」会把别人的成本一起改**：同一 `(物料,仓库,批次)` 常叠着多张入库单、单价各不相同。按整批在手量算差额、并把 `cost_price` 置成新单价，等于用一张工单的目标单价给整批重新定价（真机 `10 → 1664`）。正确做法：调整数量 = `min(本单入库量, 在手量)`、原单价取**本单流水**的 `|cost_amount| / quantity`、台账只加差额、均价按 `新金额 / 在手量` 重算。凡是「按单据重估/调整」的金额计算，原单价一律回单据本身取，不要用结存均价代替
- **分项成本缺失时不能按 0 相加定价**：ERP 侧三个分项各自 null 当 0 是必须的（口径单一），但**调用方**必须保证不会「材料没算出来却先传人工」——否则成品成本被系统性打低且事后无从区分「真 0」与「没算」。MES 侧因此要求材料 `costPending` 时整单走默认价暂估、人工也不单独入账，等材料回填后由重估一并补
- **`updateById` 跳过 null，而「空 = 用全局默认」有语义**：费率/上限这类「留空表示回退默认」的字段，清空必须补一次 `lambdaUpdate().set(列, null)`，否则前端删了值、后端仍保留旧值，界面上看着清空了、算成本还在用旧费率
- **`InventoryService.increase` 没有 remark 参数，想给流水留痕只能事后回写**：带批重载 11 参依次是 `…, QualityTag, stockStatus`，第 11 个是库存状态不是备注，硬塞会把它写进 `stock_status` 把货变「冻结」。入库成功后按 `(bizType, bizId, transType)` 定位唯一那条流水再 UPDATE `remark`（M22-A 的「材料成本归集 X」就是这么落的）
- **成本类入参传总额不传单价**：MES 只知道自己这张工单耗了多少金额，不知道 ERP 的入库数量会怎么拆；传 `materialCostAmount` 由 ERP 折单价，尾差能在这边统一算进 remark。反过来两边各折一次，金额对不上时无法判断是谁的舍入
- **成本重估的差额乘「在手量」不是「入库量」**：已出库部分成本已结转并出了凭证，按入库量重估等于改历史账；新单价却必须除**原入库数量**（单位成本是工单属性，与还剩多少无关）。两个分母搞混，重估后单价与金额会自相矛盾
- **重估要留 SKIPPED 单，不能悄悄不动**：差额 <0.01 时直接 return 会让「这条工单为什么没调整」无从回答，运维只能靠猜；落一张 `status=SKIPPED` 的单据，跳过也是事实
- **自动重估只在「已归集=空」时触发，且失败只 WARN**：算准过一次就不再自动改（否则每来一笔退料都重估、成本随补料节奏跳），要改走手工接口；重估挂在领料投递之后，ERP 暂时不可用时不能反过来把领料投递拖成失败
- **「成本没算出来」不能当 0 传**：MES 有未回填成本的领料行时传 0，成品成本被系统性打低且事后无从区分「真 0」与「没算」；正确做法是带 `costPending` 标记不传金额，由 ERP 退回默认价（M22-A）
- **测试库必须与生产同源（M13-A 已解决）**：此前用手写 `schema.sql` 模拟 PG，`sales_delivery/sales_delivery_item`（V7 就存在）长期缺失，导致销售出库链路一个 `@Test` 都没有。现在 `schema.sql` 已删除，所有测试继承 `com.yichen.support.PostgresIntegrationTest`（Testcontainers + Flyway），加表只需写迁移脚本
- **Testcontainers 版本必须 ≥ 1.21**：Boot 3.2.5 默认 1.19.7 连不上 Docker Desktop 4.39+，报 `Could not find a valid Docker environment`（daemon 的 MinAPIVersion 升到 1.40，老 docker-java 发的 API 版本太低，`/info` 直接 400）。而且 Boot BOM 里是**嵌套 import** testcontainers-bom，覆盖 `testcontainers.version` 属性无效——必须在根 pom 的 `dependencyManagement` 里把 `testcontainers-bom:1.21.4` **排在 spring-boot-dependencies 之前**导入
- **已在表里的关系不要为「展示」再加冗余列**：入库单与采购订单是 1:1 且 `order_id` 从 V5 就在，加 `source_order_no` 只会多一个同步点；用 `@TableField(exist=false)` 展示字段 + 批量回填即可，代价是一次 `in` 查询
- **两跳筛选（按关联单号筛）查不到时必须返回空页**：先查订单拿 id 命中为空就直接返回空页，不能跳过 `in` 条件——否则用户以为筛了其实全量，比筛不出来更糟
- **「来源」这类关系字段不要塞进创建请求 DTO**：`PurchaseOrderRequest` 直接映射 POST body，把 `sourcePrNo` 放进去就等于允许调用方伪造来源；改成 service 内部重载 `create(req, sourcePrId, sourcePrNo)`，手工单走空值重载
- **靠 remark 传递数据的历史单，改文案就断链**：V26 回填用 `po.remark = '由请购单 ' || pr.doc_no || ' 转入'` 精确匹配，只要当初改过这句文案就回填不到，只能靠 `converted_order_nos` 反查补；新功能一律落列，不要再往备注里写语义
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
- **开放平台写接口的 externalNo 必须落到库存流水**：`inv_transaction.biz_no` 优先记调用方外部单号（MES 工单号），未传才退回内部单号；响应 `bizNo` 仍是内部单号。否则跨系统只能看到 MI 单，无法按工单反查
- **测试脚本单号断言不要写死 `00` 前缀流水**：`^XX[0-9]{8}-00[0-9]+$` 在流水到 010 后必然失配，统一用 `-[0-9]{3,}$`
- **新增权限种子的 id 必须先查真库**：V19 想用 114 给 `sys:operlog`，但 V15 已把 114 给了 `report:analysis`，启动即 `duplicate key value violates unique constraint "sys_permission_pkey"`；写迁移前先 `select max(id) from sys_permission`，并用 `WHERE NOT EXISTS (id / code)` 兜住重复执行
- **审计日志的租户与操作人必须在业务执行之后取**：`AuthController.login()` 是在方法体内才 `TenantContext.setTenantId(user.getTenantId())`，切面在建入口时就取值只会拿到 null（落到哨兵租户 0，查询页看不到）；同理失败登录没有 SecurityContext，用户名只能反射从请求体取
- **URL 里同样不能把雪花 ID 转成 Number**：`Number("2132780654155288577")` → `…8600`，筛选条件一刷新就指向不存在的记录；`useListQuery` 对 16 位以上的数字型参数保留字符串
- **CSV 导出不要给数字加千分位**：展示层 `utils/format.ts` 的 `money/qty/price` 是给人看的，导出必须走裸数字，否则 Excel 拆列且无法求和；转义按 RFC 4180，备注里一个逗号就能让整表错列
- **改完 jar 重启必须确认端口真的换到新进程**：`kill <pid>` 只发 SIGTERM，Spring 优雅关闭要几秒，紧接着 `nohup java -jar` 会因为 `Failed to start bean 'webServerStartStop'`（端口占用）而在后台悄悄死掉，而**老进程继续服务**——症状是「新字段不返回、新接口 10005」（老 jar 没有映射，`NoResourceFoundException` 被全局兜成系统内部错误）。重启流程固定为 `kill -9` → `lsof -ti:18080` 确认空 → 起新进程 → `curl /doc.html` 200 → `lsof -ti:18080` 看 pid 变了
- **成本这类「按单号回查」的接口，缺失单号不能补空行**：MES 要用「查不到 = 没推过或推失败」来区分重推，补空行会让它以为已回读成功
- **开放平台入库价格缺省 = 沿用当前结存成本**：MES 领料红冲只推数量，若按 0 入账会把移动加权成本稀释（70@10 退 5 后变 8.67）。`getStock` 无台账时返回 **null**，取值必须先判空再取 `costPrice`，否则首次入库直接 NPE
- **退料/红冲入账要带 `sourceBizNo` 按原出库单价回冲**：只推数量会让 ERP 用**当前**结存成本入账，期间任何入库都会让退料金额虚增/虚减（真机实测 10→13.33）。`InventoryService.findOutboundUnitCost` 用 `biz_no + material + warehouse` 反查 `quantity < 0` 的最近一条出库行
- **`inv_transaction` 出库行 `cost_amount` 是正数、`quantity` 是负数**：`writeTransaction` 只对数量取负，算单价必须 `|cost_amount| / |quantity|`，直接相除得负单价（本轮测试因此全红）
- **改了两仓的对外契约字段，两侧 DTO 必须同步**：MES `StockWriteRequest` 与 ERP 同名 DTO 字段要一一对应，否则 Jackson 静默丢弃未知字段，签名通过、数据丢失、测试全绿却真机不生效
- **质量结论只做流水标记，不进库存维度**：`inv_transaction.quality_status` / `inspection_no` 由 MES 完工回写；不合格品也照常入库（账实先对上），要做「质检库存/冻结库存」得给 `inv_stock` 加库存状态维度，别偷偷用流水列当数量维度
- **`InventoryService.increase` 有两个签名**：带 `QualityTag` 的重载才落质量列，旧签名委托传空；新增入库调用若需要带结论，必须走重载，否则字段静默丢失
- **测 `sys_oper_log` 要用 JdbcTemplate 直查**：Mapper 查询会被租户拦截器加 `tenant_id` 条件，而测试线程没有租户上下文（拦截器兜底成 `tenant_id=0`），断言会全部查空；断言租户值也顺带覆盖了登录设租户这段逻辑

- **一张采购订单只能有一个供应商，「转单」必须能拆单**：M12-C 前 `convert(id, supplierId)` 整单一个供应商，多物料多供应商时只能强行塞一张单（对不上账）。现在 `convertAuto` 按供应商分组拆单，回链用 `converted_order_nos` 逗号串（`converted_order_id/no` 记首张兼容旧数据），凡是读转单结果的地方都要按串拆开——进度回查就漏算过一次
- **交期这类「行级字段 + 头级冗余」必须两头一起写**：头 `delivery_date` 只做筛选冗余，真值在行；直接 UPDATE 头会把数据改出自相矛盾的状态（验收时踩到）。改单要走 service，由 `earliestDelivery` 重算
- **Element Plus 日期选择器的 placeholder 在 `input` 属性上**，`innerText` 读不到；浏览器断言占位文案要用 `input[placeholder="…"]`
- **请购单「转满即 CONVERTED」，再转是状态不合法（30002）而不是数量为 0**：状态机优先于数量校验，前端按钮也因此自然消失；别把「没有可转的剩余数量」写进常规路径的断言
- **单据转单结果要能累加**：`converted_order_nos` 每次转单**追加去重**、`converted_order_id/no` 只记首张（旧查询按单号读），读的地方按逗号串拆——覆盖式写入会让前几次的采购单从台账上消失
- **finance 不能反向依赖 purchase**：`PurchaseReceiveService`（purchase）调 `FinanceService`（finance），反向 import 会形成模块环。跨模块取数一律在 `common.spi` 放接口、上游模块实现、下游用 `ObjectProvider` 可选注入，缺失时按「无关联」降级而不是启动失败
- **开票进度的分母必须是「已入库金额」而不是订单总额**：没入库就没有应付，订单全额未收也不可能开票；用订单总额当分母会让「部分开票」永远不到 100%
- **Element Plus 2.x 的 `filterable` 下拉，已选值不在 `input.value`**：值渲染在 `.el-select__selected-item`，浏览器断言读输入框会得到空串，误判成「没回显」。断言改读弹窗文本
- **行级「已开票数量」的真值在入库行，不在订单行**：`purchase_receive_item.invoiced_qty` 是唯一可写的真值，订单行 `invoicedQty` 只是 `@TableField(exist=false)` 展示字段（按 `order_item_id` 一次 `sum` 回填）。反过来写订单行会让「同一订单行多次入库」的对账全乱
- **累加型数量列必须用条件更新兜并发**：`UPDATE ... SET invoiced_qty = COALESCE(invoiced_qty,0) + #{delta} WHERE ... AND COALESCE(invoiced_qty,0) + #{delta} BETWEEN 0 AND quantity`，更新 0 行就说明被别人抢了额度，抛 30002 让整单回滚。先查后改在两张草稿同时开票时必然超开
- **`el-input-number` 的 `min > max` 会在渲染期直接抛错，把整个弹窗渲染中断**（表现为「点按钮没反应」，控制台是 `[InputNumber] min should not be greater than max`）：动态 `:max` 一定要兜住 0，写成 `:max="x > 0 ? x : undefined"`。发票登记弹窗正是踩了这个——`selectedRemaining` 未选单据时为 0，`min=0.01` 直接炸，curl 测接口完全发现不了
- **列表行数据不含明细，详情抽屉要再拉一次 detail**：`openDetail(row)` 只把行对象塞进 `current`，`items` 永远空、明细表永不渲染。抽屉先打开（体验不阻塞）再 `getInvoice(row.id)` 合并，失败静默丢明细
- **`try { await api() } finally { saving = false }` 没有 `catch` 时，业务错误会冒成 unhandled rejection**（控制台 `pageerror`），虽然拦截器已弹提示、体验尚可，但浏览器回归会被判成错误。这是全项目既有范式（54 处），改动需统一治理，别在单个页面单独改
- **明细表继承 `BaseEntity` 就要补全列，不只是 `status`**：`inv_status_transfer_item` 建表只写了业务列 + `status`，实体字段 `rowStatus` 映射 `row_status`、`BaseEntity.docNo` 映射 `doc_no`，测试直接 `column "row_status" does not exist`、`column "doc_no" does not exist`（与 V10 补 `status`、V20 补 `sys_org.doc_no` 同一个坑）。建明细表时逐列对 `BaseEntity`：`id/tenant_id/doc_no/status/version/created_*/updated_*/deleted/remark`，业务列另计
- **`.el-dialog__headerbtn { top: 50% }` 是相对 `.el-dialog` 定位，不是相对 header**：全站弹窗的关闭 ✕ 因此一直浮在弹窗垂直中部（看着像明细表右上角多了个叉）。改成 `top: 8px`（header 高约 50px、按钮 34px）后回到页眉右侧。以后改 Element 组件定位先确认 `position: relative` 的祖先是谁
- **新增列表列要先算总宽**：库存台账加 2 列后 11 列在 1500px 视口下被 `fixed="right"` 操作列盖住「库存金额」，表现为「金额显示成 ¥ 6.0」。要么压列宽（批次 85、状态列 95），要么把行操作文案缩短（「状态转移」→「转移」）；别等用户来说
- **自动单据不落 `auditor_id` 就别硬塞系统账号**：M15 的质量放行转移单是「系统代审」，`auditor_id` 留空 + `audit_time` 有值 + remark 记「MES 检验单 X 判定 Y 自动放行」，审计靠备注回溯。硬塞 0 或管理员 id 会让「谁审的」这个问题给出错误答案
- **状态转移的数量必须取台账当前余量，不能搬入库流水数量**：入库后可能已手工部分转移，按历史流水量搬会超量（30001）或留残量。放行接口一律 `getStock` → 该状态余量 → 整批搬
- **「跳过」是成功而不是失败**：质检判定可能早于完工入库（此时 ERP 尚未入库，或入库时 `QualityFinishedGoodsPort.resolve` 已读到判定直接落非限制）。放行接口对「无入库流水 / 已在目标状态」返回 `skipped=true`，并且**照样把幂等记录标成功**——否则 MES 会当失败重试到 DEAD
- **跨模块的 topic 字面量宁写死别反向依赖**：MES `quality` 模块发 `INSPECTION_DECIDED` 时不能在 quality 里 import `openapi.OutboxDispatcher`（会造成模块环），用私有常量 + 注释指向 dispatcher，dispatcher 侧白名单是兜底
- **`OutboxDispatcher` 的 `finally { TenantContext.clear() }` 会连带清掉测试线程的租户**：`@Test` 里 `dispatch()` 之后直接查 outbox 会被租户拦截器过滤成 `tenant_id=0` 查出 0 条，断言前必须重新 `TenantContext.setTenantId(1L)`
- **`-Dtest` 跑多个测试类要用逗号**：`-Dtest=A,B`；写 `A+B` 不报错但静默跑 0 个用例，绿色通过是假象

- **Docker Desktop 磁盘满会让 Flyway 迁移失败且报错藏在深层 cause**：`Migration of schema "public" to version "28" failed! ... ERROR: could not extend file ...: No space left on device`，外层只显示 Tomcat 起不来 / `UnsatisfiedDependencyException`。`docker builder prune -f` + `docker image prune -f` 能回收 8GB 左右（卷 30GB 可回收但属用户数据，别动）；清理后重启应用即可正常迁移

- **批次化不能只改「入库」**：`inv_stock` 的唯一索引从 V5 就带 `batch_no`，看着像「多批次天然支持」，但业务层 8 个调用点全写死 `DEFAULT`。只把入库改成带批，台账立刻出现非 DEFAULT 行，而调拨/盘点/销售出库仍在扣 `DEFAULT` 桶——DEFAULT 没货就报「库存不足」（`batchHint` 会点名哪个批次有货，不至于算错账，但功能直接不可用）。**批次化必须按「入口→出口」成对推进，中间态要么禁填批次、要么同批上线**
- **`normalizeBatch` 不许返回 null**：唯一索引 `(tenant_id, material_id, warehouse_id, batch_no)` 对 NULL 是「各自独立」的，同一物料仓可以插出多行 NULL 批次；所有入口（采购入库、开放平台、状态转移）都必须先归一到 `DEFAULT` 再落库
- **同名 DTO 跨仓必须同步字段**：MES `StockWriteRequest` 与 ERP 同名类要一一对应，Jackson 默认忽略未知字段——少一个 `batchNo` 就是「签名通过、接口 200、数据丢失」，日志里一点痕迹都没有
- **放行/转移这类「按物料仓库取台账」的地方，一旦多批次就必须按批次取**：`getStock(materialId, warehouseId)` 只代表 DEFAULT 桶，多批次场景下拿它算余量、定位转移对象，会把别的批次的量算进来。凡是从「入库流水」出发的动作，都用 `inbound.getBatchNo()` 定位台账行
- **前端拿台账做「现有量」提示时，键要带批次**：按「物料+仓库」累加多批次会显示一个提交后必然 30001 的数字（`StatusTransfer.vue` 的 `refreshStockMap` 踩过）；键改成「物料+仓库+批次」，未填批次按 `DEFAULT`
- **「按效期排序」不等于「效期优先」**：M16-C 首版 FEFO 写 `COALESCE(expiry_date,'9999-12-31') ASC`，只解决了「无效期排最后」，过期日期越早反而排得越前——真机出库 3 件、仓里 38 件效期正常货，系统却挑中了已过期批次，等于主动生成「发过期料」。正确语义是**先分三档再加策略**：效期内（0）→ 无效期（1）→ 过期/冻结（2，只能兜底被动用）。凡是「按某个日期字段优先」的需求，先问「这个字段为坏的极值（过期/空）应该排哪」
- **批次列表 13 列 + `fixed="right"` 必然遮挡**（与「新增列表列要先算总宽」同因）：首版把「生产日期」「失效日期」「检验」「来源」都做成独立列，总宽超视口，`fixed` 操作列直接盖住「结存金额/来源」，只有截图才看得出来。收敛手法：成对日期合并两行（`line-height:1.5`）、低频信息移入详情抽屉、操作列给 `class-name` 后 `:deep(.op-col .el-button + .el-button){margin-left:8px}` 压间距，4 个文字按钮实测要 240px 才不换行
- **`IssueResult.batchNos()` 是方法不是 getter**：`@Getter` 不会为 record 风格的方法生成 `getBatchNos()`，服务里读批次串必须 `batchNos()`；写成 getter 编译不过，别以为 Lombok 漏了

- **效期的来源必须落在主数据，不能让每个调用方各算一遍**：M16-C 做完批次档案仍是「有档案没用效期」，因为保质期不知道、生产日期没人传。M17 的解法是「物料给保质期（MHDHB）+ 完工给生产日期 + ERP 推算失效日期」，三个入口（MES/采购/手工）都不碰规则。凡是「派生字段没人填」的问题，先查它的两个输入谁来提供，而不是在调用方补计算
- **批次的生产日期要用事实时间不是计划时间**：完工回写取 `actualEndTime`，取 `planEndTime` 会把货架寿命算早（延期工单等于人为缩短保质期）；字段缺失时兜底当天，宁可偏晚不可偏早
- **`BatchService.ensureBatch` 的保质期入参有三档优先级**：调用方显式值 → 物料主数据 → 都不给则不推算；显式 `expiryDate` 存在时一律不推算。新增入库调用方传 `null` 即可自动继承主数据，别自己查物料再传进来（会绕开 fillBlanks 的「只补空缺」语义）

- **`getStock` 用 `selectOne` 必须配 `LIMIT 1` + 固定排序**：唯一索引正常时只有一行，但历史库若真有重复行（早期手工 SQL/索引重建残留），无排序的 `LIMIT 1` 会随机返回，表现为「成本单价偶尔跳变」

- **盘点守卫的判据是「有没有真实批次」，不是「DEFAULT 行在不在」**：DEFAULT 桶被扣空后行仍在表里（余量 0），按「`getStock == null` 才报错」判断会让「不指定批次」的盘点单照样建成，账面 0、实盘 N，审核就是整批货凭空盘盈（真机踩到，`countBatches > 0` 才报 10001）
- **跨批出库的成本与结存都不能取「一条流水」**：成本要 `Σ(批数量×批成本)`（`IssueResult.totalCostAmount`），结存要「该物料该仓所有批次之和」（`totalStock`）；取最近一条流水会把整单成本按最后一批单价结算，返回扣减总量会让调用方把「出了 25」读成「剩 25」
- **出库明细的 `batchNo` 空值必须存 `null`，不能 normalize 成 `DEFAULT`**：存 DEFAULT 等于把单据钉死在默认桶，FIFO 永远不触发；`null` 才是「审核时再分配」的语义
- **`increase` 的带批重载要保留 8 参版本**：调拨转入这类内部场景不需要质量标签，只留 11 参会逼调用方传 `null, null`，签名一长就容易错位

- **按「申请量」汇总在途必须扣已转单量（`converted_qty`）**：M12-F 让请购单可以部分转单，行上的 `quantity` 是原申请量、`converted_qty` 才是已经变成 PO 的部分。按 `quantity` 求和会让已转部分在「PR 全量」与「PO 未收差额」里各算一次——真机 `MAT-002` 在途报 364（实际 327），MES 净需求被低估 37，而单测当时只造了整单转/未转两种，漏了部分转。凡「申请量 → 在途」的汇总一律 `quantity − converted_qty`，剩余 ≤ 0 的行不计
- **开放平台 scope 少授一个，表现是「业务数据未知」而不是报错**：接口回「无权限访问」，客户端按设计降级成「该项未知」，页面上只是一片「—」，日志里一条 WARN。换应用密钥或部署新环境后先核对 `sys_open_app.scopes`（MES 读接口要 `base:read,inventory:read,purchase:read,sales:read`）
- **聚合读接口「只回有数据的行」既是契约也是上限保护**：`stock-summary` / `in-transit` 都只回有台账/在途的物料，调用方靠「没返回」判断为 0。反过来若给无数据物料补 0 行，50 个的上限会被空行吃掉，真正有货的物料反而查不到
- **租户拦截器会给 join 的每张表都拼 `tenant_id`，两张表都有该列就是歧义**：M29 想 `sales_delivery_item JOIN sales_delivery` 取发货日，SQL 直接因列名歧义报错。ERP 里的报表取数一律走「单表条件取行 → 按 id 批量取关联表 → 内存归集」（配 `CHUNK=500` 分片），别为省一次查询去 join；真要 join 得用 `InterceptorIgnoreHelper` 包裹并手写全表别名条件，代价比多查一次大
- **报表区间按「哪个日期」归集决定了指标能不能被操纵**：M29 的达成率按承诺日归集，若按出库日，业务只要把承诺往后拖一拖，逾期就跑到下个月、当月达成率凭空变好。凡是「承诺 vs 实际」类指标，区间一律挂在**承诺/计划日期**上
- **「没有可评行」必须返回 null，不能返回 0**：`attainmentRate`、`avgLateDays` 在无数据时是 `null`，前端显示「—」。返回 0 会被读成「一单都没守住」，与「区间内没有已结案的承诺行」完全相反（同 M24-B 的 `netQty=null`）
- **报表页的默认区间可能漏掉远期记录，看着像 bug 其实是正确行为**：M29 默认「今天−23 ~ 今天+7」，12-29 的承诺行不在区间，达成率只算 1 行显示 0.0%。浏览器回归特意加「把区间改到整月后变 50.0%」的断言——改动这类默认值时先想清楚它排除了什么

**待办清单（体验 / 工程加固，2026-12-15）：**
- [x] 用户管理页（sys:user）—— 权限 / 筛选 / 角色分配 / 重置密码 / 启停保护（提交 `8d0226d`）
- [x] 工作台骨架屏 —— 去掉整页遮罩，按真实布局占位（提交 `cde924f`）
- [x] 表单校验样式统一 —— `theme.css` 静态占位 + 警示色分主题（提交 `e1f2b4f`）
- [x] 列表导出 CSV：`utils/csv.ts`（UTF-8 BOM + RFC 4180 转义 + 裸数字 + 翻页聚合 1 万行上限）+ 基础资料/库存/采购/销售六类列表导出（提交 `b7df373`）
- [x] 分页与筛选同步：`src/composables/useListQuery.ts`（筛选/页码/每页条数 ↔ URL query，push 历史可后退）+ 6 类列表接入、`page-sizes=[10,20,50,100]`（提交 `36f321b`）
- [x] 核心业务集成测试：`CoreBusinessFlowTest` 5 用例——订单状态机全流转、入库移动加权成本、超收先审先得、出库不足、凭证借贷平衡/幂等/应付联动（提交 `c3ea6fb`）
- [x] 操作审计日志：`sys_oper_log` 表（V19）+ 控制器层切面自动记录写操作 + 查询页 `/system/oper-logs`——脱敏、失败留痕、5 个用例 + 14 条浏览器断言（提交 `4d5686c`）
- [x] 采购申请（请购单 pur_requisition）：状态机 + 转采购订单 + 开放平台 MES 推送（V22 + 权限 116–121，49 tests）
- [x] 请购单作废口径（M11-D，无迁移）：`close` 放开到 `SUBMITTED/APPROVED/CONVERTED`（未转单也能作废，对标 SAP PR 删除标记与用友/金蝶关闭）、`delete` 放开到 `DRAFT/REJECTED`；`SUBMITTED` 行按钮文案「作废」+ 二次确认说明不可再转单，`REJECTED` 行可直接删；顺带修掉「逻辑删除后单号回退撞唯一索引」（`selectMaxDocNoIncludeDeleted`，51 tests）
- [x] 开放平台采购执行进度回查（M12-A，无迁移）：`GET /api/v1/open/v1/purchase/requisitions/status?docNos=`（`SCOPE_purchase:read`，最多 20 个）返回 PR 状态 / 转出的 PO / 请购量 / **按物料对齐**的已入库量；查不到的给 `MISSING` 与「未转单」区分；MES 需求汇总页据此显示「ERP 状态 / 采购订单 / 入库进度」（53 tests）
- [x] 开放平台采购在途回读（M12-B，无迁移）：`GET /api/v1/open/v1/purchase/in-transit?materialIds=`（`SCOPE_purchase:read`，最多 50 个）返回「已审核 PO 未收货差额 + 未转单 PR 量」，只回有在途的物料；MES 用它扣减建议采购量，避免隔天重复下采购单（55 tests）
- [x] 请购单按默认供应商拆单转单（M12-C，V23）：物料 `default_supplier_id` + PR `converted_order_nos`；`POST /purchase/requisitions/{id}/convert-auto` 按供应商拆成多张 PO，缺默认供应商整体拒绝并点名物料；进度回查按 `converted_order_nos` 聚合全部关联 PO（58 tests）
- [x] 采购交期与到货逾期提醒（M12-D，V24）：物料 `lead_time_days` + 行级 `delivery_date`（头级冗余取最早）+ `GET /purchase/orders/delivery-alerts`；列表 `deliveryStatus=OVERDUE|DUE_SOON`，逾期只算已审批且未收完（61 tests）
- [x] 请购单部分转单（M12-F，V25）：行级 `converted_qty` + 转单可传 `items[{itemId,quantity}]`（不传 = 各行剩余全转）；未转满留 `APPROVED` 可再转、转满才 `CONVERTED`，`converted_order_nos` 追加去重；开放平台进度增 `convertedQty/remainingQty`（66 tests）
- [x] 采购订单记来源请购单（M12-H，V26）：`purchase_order` 加 `source_pr_id/source_pr_no`，转单生成时由 service 内部写入（**不放进请求 DTO，防伪造**），V26 按 remark「由请购单 X 转入」精确匹配回填老单；列表加 `sourcePrNo` 模糊筛选 + 「来源请购单」列（点击跳请购单并带 keyword）+ CSV 列（67 tests）
- [x] 采购入库单可回溯采购订单（M12-I，无迁移）：`purchase_receive.order_id` 早已存在，缺的只是展示——列表回填 `orderNo`（`@TableField(exist=false)` + 一次 `selectBatchIds` 批量填，不做 N+1）、增 `orderNo` 模糊筛选（两跳：先按单号查订单拿 id，再 `in`；**查不到返回空页，不退化成不筛**）；页面加「采购订单」列（点击跳订单页带 keyword）+「来源采购订单」筛选 + 详情的来源描述项（68 tests）
- [x] 销售出库单可回溯销售订单（M12-J，无迁移）：与 M12-I 同构——`sales_delivery.order_id` 已有，补列表 `orderNo` 回填（批量 `selectBatchIds`）+ `orderNo` 两跳筛选（查不到返回空页）+ 页面「销售订单」列（跳 `/sales/orders?keyword=`）/筛选/详情；顺带补测试库缺失的 `sales_delivery(_item)` 表与 1122 科目（销售出库链路此前无 `@Test` 覆盖），新增 `SalesTraceabilityTest`（69 tests）
- [x] 工作台「采购到货提醒」面板（M12-E，无迁移）：复用 `delivery-alerts`，汇总逾期/临期行数 + 前 6 行明细（单号可跳列表）+「查看全部」带 `deliveryStatus=OVERDUE`；接口失败静默降级
- [x] 组织架构页（sys:org）：组织树 CRUD（防成环 / 删除保护）+ 用户「所属组织」下拉（提交 `ed21d3d`）
- [x] 采购到开票追溯（M12-K-A，无迁移）：订单侧 `receivedAmount/invoicedAmount/invoiceStatus` 三个展示字段 + `invoiceStatus` 筛选；发票侧 `purchaseOrderNo` 回填与两跳筛选；`common.spi.PurchaseOrderTrace` + `ObjectProvider` 解 finance→purchase 反向依赖（72 tests，浏览器回归通过）
- [x] 发票校验 / 行级三单匹配（M12-K-B，V27）：新表 `fin_invoice_item` + `purchase_receive_item.invoiced_qty`；`common.spi.PurchaseReceiveTrace`（purchase 实现，finance 用 `ObjectProvider` 可选注入）提供「可开票行 / 订单行已开票 / 加减已开票数量」；发票可按入库行登记（行数量 ≤ 剩余、单价缺省取入库价、头金额由行汇总），开票累加、作废回退，条件更新兜并发；前端登记弹窗「按入库行登记」开关 + 可编辑行表、发票详情明细表、采购订单明细「已开票」列（76 tests，浏览器回归通过）
- [x] 库存状态维度（M14，V28）：`inv_stock` 拆非限制 / 质检 / 冻结三列（对标 SAP `MARD` 的 LABST/INSME/SPEME，成本仍一份），`inv_transaction.stock_status` 记录每笔落在哪个状态，`inv_stock_daily` 分状态留量；新表 `inv_status_transfer(_item)` 承载六个方向的转移单（单号 `ST`+日期+流水，草稿→审核，条件更新兜并发，每次转移写两条镜像流水）；`InventoryService.increase` 收敛到 10 参、只把 `UNQUALIFIED` 判进质检库存，`decrease` 仍只吃非限制且报错点名「另有质检库存 X」。前端：台账加「可用量 / 质检库存 / 冻结库存」三列 + 库存状态筛选 + 行内「转移」带参跳转，新页 `/inventory/status-transfers`（81 tests）
- [x] 质检判定自动放行（M15，无迁移）：开放平台 `POST /api/v1/open/v1/inventory/quality-release`（`SCOPE_inventory:write`），MES 判定落定后按「该工单最近一条 `MES_IN` 入库流水」定位物料仓库，把**质检余量**整批搬到非限制（PASS/CONCESSION）或冻结（FAIL），内部生成并自动审核 `ST` 状态转移单（`auditor_id` 留空、备注记检验单号与判定）；幂等键 `UD:{检验单号}`，幂等逻辑抽成 `OpenApiIdempotencySupport` 供 4 个写接口共用；无流水/已在目标状态返回 `skipped=true` 且同样缓存幂等；`statusQty` 改 public 供跨包判断方向（88 tests，MES 侧 178 tests，真机 + 浏览器回归通过）
- [x] 批次化库存写入（M16-A，V29）：`purchase_receive_item.batch_no` + `inv_status_transfer_item.batch_no` + `idx_inv_stock_batch`；`InventoryService` 全线加「带批次」重载（旧签名委托 `DEFAULT`，8 个既有调用点行为不变）、`normalizeBatch` 归一、`batchHint` 点名其它可用批次；采购入库明细带批、开放平台 `batchNo`、MES 完工回传 `productBatchNo` 落到 `batchNo`；状态转移按「物料+仓库+批次」去重与审核、质检放行按「入库流水批次」定位；批次内独立移动加权，开放平台无价时按批内成本沿用；前端台账批次模糊筛选（进 URL）+ 入库明细批次列 + 转移明细批次列/按批现有量（96 tests，真机 + 浏览器回归通过）
- [x] 出库按批（M16-B，V30）：`sales_delivery_item` / `inv_transfer_item` / `inv_check_item` 加 `batch_no`（空 = 审核时自动分配）；`InventoryService.issue → IssueResult` 逐批扣减、每批一条流水、各按批成本，未指定批次 FIFO（DEFAULT 优先 → 建账最早 → id）；`lastOutCostAmount` → `outCostAmount`（跨批求和）；销售出库/调拨/盘点走 `issue`，调拨按分配结果逐批入目标仓，盘点未指定批次而该物料有真实批次报 10001；开放平台出库响应加 `batchNos`、`balanceQty` 改总量；前端三张单明细批次下拉 + 详情批次列（106 tests，真机 + 浏览器回归通过）
- [x] 批次主数据与效期（M16-C，V31）：`base_batch` 档案（供应商批号 / 生产日期 / 失效日期 / 检验状态 / 冻结）+ 入库自动建档（只补空缺不覆盖人工值）+ 效期与冻结的出库守卫 + `FIFO`/`FEFO` 可选策略 + 批次追溯（正反向流水，零跨模块依赖）+ 新页 `/base/batches`（119 tests，真机 + 浏览器回归通过）。**分配顺序是三档优先级不是单纯排序**：效期内 → 无效期（DEFAULT/历史批）→ 过期或冻结垫底，后者只能当最后手段被动用

- [x] 物料保质期与 MES 完工带效期（M17，V32）：`base_material.shelf_life_days`（SAP MHDHB）+ `BatchService.ensureBatch` 在调用方没给保质期时取物料主数据，按「生产日期 + 保质期」推算失效日期；MES 完工载荷带 `completedDate`（取 `actualEndTime`）→ 请求体 `productionDate`；两仓 `StockWriteRequest` 字段对齐（122 tests，MES 180 tests，真机 MES 完工 → ERP 批次自动带效期，浏览器回归通过）
- [x] 开放平台成本回读（M21-A，无迁移）：`StockWriteResponse` 加 `unitCost`/`costAmount`（出库取 `IssueResult.totalCostAmount`、跨批 `unitCost` 是加权均价；入库取实际落账价），新增 `GET /api/v1/open/v1/inventory/costs?bizNos=`（`SCOPE_inventory:read`，上限 50，返回流水列表，缺失单号不补空行，超限抛 10001），金额统一「正数量 + 正金额 + direction」；**幂等命中回放首次成本**（`sys_open_idempotency.response_json` 存快照，期间成本变动不影响历史金额，126 tests，真机跨批 5×10+3×20=110 / 均价 13.75、抬价到 50 后重放仍 110）
- [x] 产成品按工单材料成本定价（M22-A，无迁移）：`StockWriteRequest` 加 `materialCostAmount`（**总额不是单价**，单价由 `amount / quantity` 四位舍入），入库定价优先级插入在 `req.price` 之后：**显式 price > 材料成本 > 沿用结存成本 > 0**。定价来源写进流水 `remark`（「材料成本归集 X」，尾差 ≥0.01 追加「，入账 Y（尾差 Z）」）——`InventoryService.increase` 的第 10 参是 `stockStatus` 不是备注，要留痕只能入库成功后按 `bizType/bizId/transType` 回写流水（130 tests，真机 `MI20261218-001` 1 件 `cost_amount 3.2000` + remark 归集 3.2）
- [x] 产成品成本分项合价 + 重估数量口径修正（M22-C-1，无迁移）：开放平台 `StockWriteRequest` 加 `laborCostAmount` / `overheadCostAmount`，定价金额改为**三项合价**（材料 + 人工 + 制造费用，各自 null 当 0 相加，三项皆空才回退「沿用结存成本」），`inv_transaction.remark` 输出「工单成本归集 材料 X + 人工 Y + 费用 Z」（为空的段不出现，尾差 ≥0.01 追加「入账 A（尾差 B）」）。同时修掉 M22-B 遗留的**重估数量口径 bug**：`InventoryService.adjustCost` 签名改 `(materialId, warehouseId, batchNo, adjustQty, oldUnitPrice, newUnitPrice, …)`，调整数量取 `min(该单入库量, 在手量)`、差额 = `(新单价 − 本单原入库单价) × 调整数量`、台账金额按差额加减且**均价重算为 新金额/在手量**（不再把 `cost_price` 直接置成新单价——真机上那是把同批其它入库单的成本一起改，`10→1664`）；`InvCostAdjustService` 的原单价改取**本单流水自己的** `|cost_amount| / quantity`，`CostAdjustResult` 增 `stockAvgPrice`（138 tests，真机 `CA20261218-002` 本单 1 件 63.2→83.2 差额 +20、台账 235.8→315.8 均价 15.79，浏览器 13 断言全绿）。**M22-C-2（制造费用）完全复用这里的 `overheadCostAmount` 与三项合价，ERP 无需改动**——别为了「支持制造费用」再动一遍定价分支

- [x] 成本重估分项化（M22-C-3，V34）：`inv_cost_adjust` 新增 `target_amount` + `material_cost_amount`/`labor_cost_amount`/`overhead_cost_amount`（历史 `target_amount` 用 `new_amount` 回填——旧版没有该列，总额只写在 `remark` 里，**不要写 `RENAME COLUMN`**）。开放平台 `cost-adjust` 新字段 `targetAmount`（不传退回 `materialCostAmount`，兼容 M22-B），三项和与总额容差 0.01、超出抛 10001；**`materialCostAmount` 的语义要按调用方区分**：只有同时给了 `targetAmount` 或人工 / 费用，才把它当材料明细落库，否则落空（否则老调用方单据上会多一句「（材料 12.6）」的假明细）。`CostAdjustResponse` 加 4 字段；`InvCostAdjustService.adjustByWorkOrder` 改 5 参（旧 2 参委托）；前端详情抽屉「目标总成本 / 成本构成」（分项空显示 `-`）。分项只留痕，差额口径不变（142 tests，真机 `CA20261218-004` 133.2 = 3.2+80+50、`CA20261218-005` 147.2 = 3.2+120+24 台账 520.9995，浏览器 10 断言全绿）
- [x] 成本差异凭证（M21-C-1，V35）：`fin_account` 插 `5001 生产成本差异`（id=6，EXPENSE），`inv_cost_adjust` 加 `realized_qty` / `realized_diff_amount`。一张 CA 单拆两段差额——**在手段** `diffAmount` 进 `1405`、**已实现段** `(新单价 − 旧单价) × 已出库数量` 进 `6401`，对方科目统一 `5001`（记反向净额）：全部在手两行、部分已出库三行。`common.spi.CostAdjustVoucherPort` + finance `CostAdjustVoucherPoster`，inventory 走 `ObjectProvider` 可选注入（不反向依赖 finance）；靠 `FinanceService.post` 的 `(biz_type, biz_id)` 幂等，凭证与 CA 单**同事务**（记账失败整单回滚），`SKIPPED` / 差额 0 不出凭证。**已实现乘数是「原入库量 − 在手量」不是出库流水数量**（有过退料/调拨时两者不等）。`CostAdjustResponse` / 单据 / 前端详情带 `realizedQty`、`realizedDiffAmount`（147 tests，真机入 2@10 出 1 → `CA20261218-006` 单价 6.3、凭证 `PZ20261218-001` 借 5001 7.4 / 贷 1405 3.7 / 贷 6401 3.7、台账 1 件 6.3，`CA20261218-007` SKIPPED 无凭证，浏览器 11 断言全绿）

- [x] 产成品成本重估（M22-B，V33）：M22-A 的「成本没算出来按默认价入库」留下了错账，这张单把它纠正回来（对标 SAP MR22 / 用友成本调整单）。新表 `inv_cost_adjust`（`CA`+日期+3 位流水），**新单价 = 目标材料成本总额 / 原入库数量**、**差额 = (新单价 − 本单原入库单价) × min(原入库数量, 在手量)**（M22-C-1 真机订正，见 M22-C-1 条；已出库不追溯，留给 M21-C）；原入库流水不动，另记 `trans_type=COST_ADJ / quantity=0 / cost_amount=差额`；差额 <0.01 落 `SKIPPED` 单不动账（「为什么没改金额」有据可查）。`InventoryService.adjustCost` 只碰台账与流水、`InvCostAdjustService` 只出单，库存层不依赖单据表。开放平台 `POST /open/v1/inventory/cost-adjust`（幂等 `CA:{工单号}:{金额}`、命中回放首次结果）；管理端 `GET /api/v1/inventory/cost-adjusts`（只读，权限沿用 `inv:stock`）+ 新页「成本重估单」（真机 `CA20261218-001` 10.0000→3.2000 / 差额 −6.8 / 台账 3.2 / `COST_ADJ` 流水，浏览器 11 断言全绿）

> 约定：完成一项就把对应 `[ ]` 改为 `[x]` 并补提交号 / 验收摘要；新增页面或接口同步补测试与「当前进度」条目。

- [x] 销售订单交期与待交销售行读接口（M24-A，V36）：`sales_order_item.delivery_date`（行交期，真值）+ `sales_order.delivery_date`（头级冗余，取行最早，改单一律走 `SalesOrderService.earliestDelivery` 重算）+ 两个索引进库，历史回填行取 `order_date`、头取行最早。`GET /api/v1/open/v1/sales/open-items`（`SCOPE_sales:read`，`from`/`to` 按交期过滤，`pageSize` 上限 200，只回 `APPROVED` 且 `delivered_qty < quantity` 的行，行交期为空时 `dateFallback=true` 并退回订单日期）。**行的 `deliveryDate` 不放进请求 DTO 之外的地方**，头交期故意不接收请求值（防伪造冗余）。物料/客户用 `selectBatchIds` 批量取，不做 N+1。前端销售订单列表加「交期」列、明细可编辑交期（占位「默认订单日期」）、详情与 CSV 同步（154 tests，真机 `V36` 迁移 → 签名 GET 回 2 行 → 头交期自动落最早 12-22 → MES MRP 毛需求与手算一致，浏览器 27 断言全绿）

- [x] 开放平台库存汇总读接口 + 在途口径修正（M24-B，无迁移）：`GET /api/v1/open/v1/inventory/stock-summary?materialIds=`（`SCOPE_inventory:read`，Java 内按物料聚合跨仓跨批结存，去重后上限 50、超限抛 10001，**只回有台账行的物料**=没返回即结存 0；`quantity` 只算非限制，`qcQty`/`blockedQty` 单独透出但不进可用，**不扣 `locked_qty`** 与库存台账「可用量」同口径）。**顺带修 M12-B 遗留缺陷**：`purchaseInTransit` 对请购行按 `quantity` 全量求和，而 M12-F 部分转单后 `converted_qty > 0`，已转部分在 PR 与 PO 差额里各算一次（真机 `MAT-002` 在途 364 vs 实际 327，MES 净需求被低估 37），改为 `quantity − converted_qty` 的剩余量、剩余 ≤ 0 的行不计，`PurchaseInTransitTest` 补第三例锁死（159 tests，真机 `stock-summary` 回 112/264/244 与库表一致、`in-transit` 修后 327，MES 净需求 87/761/964 与手算一致，浏览器 21 断言全绿）

**下一步（按顺序）：**

> 批次能力三期路线（`docs/batch-management-design.md`）**全部完成**：M16-A 录入侧（V29）、M16-B 出库侧（V30）、M16-C 主数据与效期（V31，`docs/batch-master-design.md`）。当前能力：入库按批、台账按批、状态转移与质检放行按批、销售出库/调拨/盘点/开放平台出库按批（未指定批次走 FIFO，可选 FEFO）、批次档案含效期与冻结、批次正反向追溯。**M16-C 之后批次侧只剩扩展项**：批次序列号/拆分合并、保质期百分比检查点（SAP SLED）、按批次库存报表细化。

1. MES 二期扩展：BOM 倒冲领料驱动与退料冲销（完工回写带质检状态已由 MES M8-F 上线，ERP 侧 M14 已把质检库存做成库存维度）
2. 税务集成（电子发票平台对接与税费凭证，需确认服务商接口）
3. 快照按仓库/批次维度细化（当前只按物料跨仓汇总）；大表场景考虑日报汇总表替代查询时回补
4. 销售交期与 MRP 支撑（M24-A，V36）：`sales_order(_item).delivery_date` + `GET /api/v1/open/v1/sales/open-items`（`SCOPE_sales:read`，只回已审核未交完的行）；MRP 引擎在 MES，ERP 只提供需求源，**不新建 ERP BOM**
5. （M13-D 候选，已决定暂缓）ERP+MES 合并部署：共享 external network + 顶层 `deploy-all.sh` + 开放平台应用种子，等有交付需求再做，方案见 `docs/deploy-design.md` §5

**销售报价单（M48，V56）**：补齐商务前段——报价 → 转销售订单。`sales_quotation`（`valid_until`/`payment_days`/`converted_order_id/no/time`/六态状态机）+ `sales_quotation_item`（`price`/`discount_rate`/`unit_price`/`amount`/`delivery_date`），`sales_order` 加 `source_quotation_id/no` 回溯来源。**三条规则**：① **报价不产生任何业务副作用**——不占信用额度、不进 `open-items`（MRP 待交行）、不碰库存、不出应收/凭证；页面照调 `/sales/credit/check` 但只作软提示，文案明写「报价不占用信用额度」② **有有效期**，`valid_until` NULL = 长期，过期**不允许提交、不允许转单**，判定按日期动态比较（`expired/expiredDays` 是查询期算的展示字段，不落状态、不引定时任务）③ **转单只一次、整单转**，生成 `DRAFT` 订单（明细与账期全继承），订单仍需提交+审批才成立合同。**金额算法**：`unitPrice = price × (100 − discountRate) / 100`（4 位 HALF_UP）、`amount = unitPrice × quantity`，转单把 `unitPrice` 原样写进订单行 `price`，所以**报价单金额 ≡ 转单后订单金额恒等**（`price=10, discount=33.33, qty=3 → 6.6670 / 20.0010`）。**五条口径**：① 明细**物料级去重**，必须与 `SalesOrderService.validateRequest` 一致（照抄采购侧 `materialId@deliveryDate` 会让转单第一步就断，坑 57）② `valid_until >= quotation_date` ③ 转单用条件更新 `eq(status,'APPROVED')` + 查影响行数做 CAS（坑 52），并显式补 `updated_time/updated_by`（坑 37）④ `onlyOpen` = 状态不在 `(CONVERTED, CLOSED)`；`onlyExpired` = `valid_until < today AND status IN (DRAFT,SUBMITTED,APPROVED,REJECTED)` ⑤ 接审批要四处同批（`ApprovalBizType.ALL` + `ApprovalSupport` 两个映射 + 回调 `bizTypes()` + `onApproved/onRejected`，坑 55）。**表结构**：报价行必须有 `status` 列（`BaseEntity` 有 `status`，缺列 `Unknown column`，坑 15）；7 个权限 152~158 逐条 INSERT（坑 56）。前端 `/sales/quotations` 9 列（过期行红日期 + 「过期 N 天」标签）、两个布尔筛选、「转成订单」列、详情抽屉（780px / 列宽合计 718）、保存→提交→批准→转订单全链路；订单页加「来源报价」列与详情项。测试 `QuotationTest` 18 例；浏览器回归 43 项。**明确不做**：部分转单、头级整单折扣、数量阶梯价/客户协议价（SAP `KONV`）、打印 PDF/邮件、版本历史、过期自动关闭、价格差异报表、报价参与 MRP/ATP/信用。设计见 `docs/quotation-design.md`

## 8. AI 开发工作流约定

1. 改完代码**必须验证**：后端 `mvn -q clean package`（含测试），前端 `npm run build`
2. 涉及新表：Flyway 新增 `V<N>__<描述>.sql` 即可（测试跑同一套迁移，不再维护测试 DDL）
3. 新增接口用 curl 做真实回归（`docker compose up -d postgres redis` 后 `mvn spring-boot:run -pl yichen-erp-admin`）；不要只依赖 MockMvc
4. 测试类统一继承 `PostgresIntegrationTest`（基类负责起库 + `@BeforeEach` 清业务表），不要再写 `@SpringBootTest` / `@ActiveProfiles`；需要 MockMvc 的类自行加 `@AutoConfigureMockMvc`
5. 单据类新表：头表带 `doc_no`（编号规则 `<前缀><yyyyMMdd><4位序号>`）、状态机字段 + 审核接口
6. 提交信息格式：`<模块>: <做了什么>`（如 `base: 物料管理 CRUD`）

### 测试底座（不要改回 H2）
- 基类：`yichen-erp-admin/src/test/java/com/yichen/support/PostgresIntegrationTest.java`
- 容器：`postgres:18-alpine`，static 单例，JVM 内所有测试类共用；数据源用 `@DynamicPropertySource` 注入
- 隔离：`@BeforeEach` 按 `pg_tables` 清空业务表，只保留 `flyway_schema_history`、`sys_tenant/role/permission/user/user_role/role_permission`、`fin_account`（admin 账号与科目种子）。**Flowable 的表必须排除**（`act_` / `flw_` / `databasechangelog` 三前缀），理由见踩坑 21
- **不要用 `@Transactional` 做回滚隔离**：业务方法内层事务会参与外层事务，抛异常时数据不会真回滚，"整单回滚"类断言会失效
- 跑完清理容器，**但顺序不能错**（本机常同时有 `yichen-pay` / `jxf-cloud` 在跑测试，它们的容器也带 `label=org.testcontainers=true`，混着删会打断别人的构建——已发生两次）：
  1. 先查有没有别的测试在跑：`ps aux | grep "[s]urefire"`，出现非本项目的路径就**不要清**，等它结束或只清自己的
  2. 只清本项目的镜像版本：`docker ps -aq --filter "label=org.testcontainers=true" --filter "ancestor=postgres:18-alpine" | xargs -r docker rm -f`（`yichen-pay` 用 `postgres:16-alpine`，靠 `ancestor` 区分）
  3. 绝不碰 `yichen-postgres` / `yichen-mes-postgres` / `yc-redis` 等常驻容器
- 设计与取舍见 `docs/test-db-testcontainers-design.md`
