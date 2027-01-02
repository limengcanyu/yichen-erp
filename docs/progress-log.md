# 易宸 ERP 开发进度与阶段验收记录

> 从 `AGENTS.md` 拆出：保留每个阶段改动的范围、验收口径与踩到的坑，供追溯使用。
> 日常开发只需看 `AGENTS.md`；要查某个功能为什么这么做、当时怎么验的，回到这里检索。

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

---

## 2026-12-15 · 与 yichen-mes 联调（M7-A 完工回写）

**ERP 侧改动（唯一一处代码）**：`OpenApiWriteService` 写库存时，`inv_transaction.biz_no` 优先使用请求体 `externalNo`（MES 工单号），未传才退回内部 MI 单号；响应 `bizNo` 仍是内部单号。修复前 MES 传来的工单号只进了幂等记录备注，流水里查不到。

**联调结论**（真实库 + 两个后端进程）：

- MES 工单 `WO202612150001` 完工 → Outbox → ERP 入库 10 件，结存 10，幂等记录 `WO:WO202612150001:FIN / MI20261215-001`
- 手动把 outbox 置回 NEW 重投 → ERP 幂等命中，结存仍 10，MES 侧备注记为「幂等命中」
- 第二张工单 `WO202612150002`（5 件）→ 流水 `biz_no=WO202612150002`，结存 15
- ERP 15 个 `@Test` 通过；MES 51 个测试通过

**环境坑**：本机 16379 被 `yc-redis`（yichen-drama）占用，ERP 联调时临时用 16381 的 Redis，正式启动需腾出 16379 或改 `spring.data.redis.port`。

---

## 2026-12-15 · M7-B 领料出库联调（ERP 侧零改动）

MES 补了领料发料单（`MR` 单号）后，复用现有 `POST /api/v1/open/v1/inventory/outbound` 推原料出库。ERP 侧**未改代码**——上一轮 `externalNo → inv_transaction.biz_no` 的修复让领料单号可直接反查。

**联调证据**（真实库 + 两个后端进程）：

- 新建原料仓 `WH-MES-RAW`（id `2132785395342073858`），用开放接口播种 `MES-E2E-001` 100 件（幂等键 `SEED:M7B:RAW:1`）
- MES 领料 12 件 → ERP 结存 100 → 88，流水 `biz_type=MES_ISSUE`、`biz_no=MR202612150001`、`quantity=-12`，成本价 10 保持移动加权
- 把 MES Outbox 置回 `NEW` 重推 → ERP 返回 `idempotent=true`，结存仍 88、MR 流水仍 1 条
- 仓库按业务拆开：`default-warehouse-id` = 成品仓，`default-issue-warehouse-id` = 原料仓，同一物料两仓互不影响

**MES 侧**（提交见 yichen-mes）：`wo_material_issue` 头行 + V12 迁移 + `MATERIAL_ISSUED` 投递器分支 + 领料发料页；MES 61 个测试通过。

## 2026-12-15 · M7-C 物料主数据拉取联调（ERP 侧仅开放应用 scope）

MES 新增物料缓存表后，首次消费 ERP 的只读接口 `GET /api/v1/open/v1/base/materials`。ERP 侧**未改代码**，只给联调应用补了 `base:read`：

```sql
UPDATE sys_open_app SET scopes = 'inventory:write,base:read'
WHERE app_key = 'ak_0145c8c5b5b08aec00ed413a';
```

**联调证据**

- ERP `base_material` 现存 10 条存活（另有 13 条逻辑删除，接口按 `deleted` 过滤不外发）
- MES 定时同步（启动后 20s）+ 手动 `POST /api/v1/base/materials/sync` 均成功，MES `md_material` 正好 10 条，`watermark=2026-12-15T18:11:47.75914`
- 增量验证：改一条物料后再次同步返回 `fetched=1, updated=1`，条数不变
- 领料发料仍走 `inventory/outbound`：`MR202612150008` → ERP 流水 `biz_no=MR202612150008`、`biz_type=MES_ISSUE`、`quantity=-3`

**提示**：开放平台应用的 scope 是数据（`sys_open_app.scopes`，逗号分隔），新增集成方向时先确认 scope 再排查签名问题——401 与 403 的区分就在这里。

## 2026-12-15 · M8 操作审计日志（`sys_oper_log`）

设计文档：`docs/oper-log-design.md`。取舍写在文档里，这里只记实现与验收证据。

**实现**

- V19 建表 `sys_oper_log`（17 列 + 3 个 `(tenant_id, ...)` 索引），**不继承 BaseEntity**：审计只追加、不改不删，不需要 version/deleted/doc_no
- `OperLogAspect` 切 `com.yichen..controller..*` 上的 POST/PUT/DELETE/PATCH：控制器层切入，业务事务此时已提交，日志写失败只 WARN，不影响业务返回；业务异常照样留痕（`success=false` + 错误码 + 错误信息）
- 操作人：JWT 请求取 `Authentication` 的 `principal`(userId) + `details`(username，由 `JwtAuthenticationFilter` 写入，避免每条日志查库)；开放平台请求记 `open:<appKey>`；登录接口还没有安全上下文，用反射从请求体读 `username`
- 脱敏：JSON 参数里 `password/pwd/oldPassword/newPassword/appSecret/secret/token/authorization` 一率替换为 `***`，整体截断 2000 字符
- 查询：`GET /api/v1/system/oper-logs`（`sys:operlog`），支持用户名/模块/结果/关键字/时间范围 + 分页；前端页 `/system/oper-logs` 带行展开看参数与失败原因

**两个必须踩了才知道的点**

1. `sys_permission` 的 id 号段不能凭记忆挑：本打算用 114，但 V15 已把 114 给了 `report:analysis`，启动直接 `duplicate key value violates unique constraint`。改成 115，并给两条 INSERT 加 `WHERE NOT EXISTS`（按 id 与 code 双重判断）；`sys_role_permission` 主键在真库是雪花 ID，改成 `MAX(id)+1` 取号，不假设号段
2. 切面里租户与操作人**必须在 `pjp.proceed()` 之后取**：`AuthController.login()` 是在方法体内才 `TenantContext.setTenantId(...)`，入口处取值只能拿到 null，日志会落到哨兵租户 0，查询页（租户 1）一条也看不见

**验收证据**（真实 PG + 真实浏览器）

- `mvn test` 全绿：20 个用例（新增 `OperLogTest` 5 个：登录成功/登录失败/GET 不记/业务失败留痕/查询过滤）
- 真库三条记录：登录成功（`success=t`，`request_params` 里 `"password":"***"`）、密码错（`code=20002`）、缺物料编码（`code=10001`，`error_msg=物料编码不能为空`），`tenant_id` 均为 1，`duration_ms` 分别 341/75/6
- 前端构建通过；浏览器 14 条断言全绿：菜单出现「操作日志」、列表能看登录与失败记录、展开行参数已脱敏、结果筛选/模块筛选/重置均生效、无 pageerror 与 4xx/5xx

**已知取舍**：未知用户名的登录尝试没有租户，落 `tenant_id=0`（系统级哨兵），租户内查询页看不到——真要做安全监控应另开系统级视图，而不是放松租户隔离。

## 2026-12-15 · 列表导出 CSV（前端零后端改动）

设计：`docs/csv-export-design.md`。

- 新增 `src/utils/csv.ts`：`toCsv`（RFC 4180 转义、ISO 时间转 Excel 格式、布尔转是/否）、`downloadCsv`（UTF-8 BOM Blob）、`collectAll`（200/页翻页聚合，50 页上限）、`stampedName`（带 `yyyyMMddHHmm`）
- 数字导出走裸值 + 固定小数位（金额 2 / 单价 4 / 数量 2），**刻意不带千分位**——带逗号会被 Excel 拆列、无法求和
- 接入 6 个列表：基础资料（物料/客户/供应商，共用 `BaseList.vue` 加 `name` prop）、库存台账（跟预警/物料/仓库筛选，库存金额=数量×成本单价）、采购订单、销售订单（状态转中文）
- 验收：浏览器 14 条断言全绿——真实下载、BOM 首字符、表头逐字匹配、含真实数据（10 行物料 / 8 行库存 / 26 行采购 / 21 行销售）、无千分位、采购页筛「已审核」后 26→24 行且状态全为已审核
- 前端 `npm run build` 通过（新增 1 个 TS 索引报错：`row[col.prop]` 改为 `(row as Record<string, any>)[col.prop]`）

## 2026-12-15 · 列表筛选与分页同步 URL

设计：`docs/list-url-sync-design.md`。

- 新增 `src/composables/useListQuery.ts`：筛选/页码/每页条数 ↔ URL query；默认值不写 URL；变化 push 历史（指纹比较去重）；`watchUrl` 处理前进/后退；`boolean` 的 `false` 不被当空值丢弃
- 接入 6 类列表：基础资料（`BaseList.vue` 关键字）、库存台账（物料/仓库/只看预警）、采购订单、销售订单（关键字+状态）、操作日志（用户名/模块/结果/关键字/时间范围）
- 分页统一 `total, sizes, prev, pager, next` + `[10,20,50,100]`，换条数回第 1 页
- 页面保留原有变量名（`materialId` 等用 `computed` 读写 `filters`），业务与模板零改动
- 复发了老坑：URL 里的雪花 ID 被 `Number()` 截成 `…8600`，下拉选不中、刷新丢筛选；`useListQuery` 对 16 位以上数字保留字符串，库存页 ID 筛选按字符串收发
- 验收：浏览器 21 条断言全绿（默认 URL 干净、筛「已审核」刷新还原、换 50 条/页、后退两跳再前进、直开 `?size=10`、`?success=false`、`?keyword=`）；CSV 导出 14 条与操作日志 14 条回归仍全绿

## 2026-12-15 · 组织架构页（sys:org）

设计：`docs/org-design.md`。

- 后端新增 `SysOrg` 实体 + `SysOrgMapper` + `SysOrgService(Impl)` + `SysOrgController`：`GET /api/v1/system/orgs/tree`（服务端组装 children）、`/all`（用户弹窗选组织）、`POST`/`PUT`/`DELETE`
- 业务规则：名称必填、编码租户内唯一（可空）、父节点必须存在、防成环（从新父节点向上走 100 层，遇到自身即拒绝）、删除保护（有下级或 `sys_user.org_id` 仍挂靠则拒绝）、停用不级联
- 坑 1：V1 的 `sys_org` 没有 `doc_no`，而 `BaseEntity` 有该字段 → 默认查询 SELECT 到不存在的列，直接 10005；新增 **V20 补 `doc_no`**，与 V2 给 `sys_role` 补列同因
- 坑 2：`updateById` 跳过 null 字段，把子组织改成根组织（`parentId=null`）静默不生效 → 更新后再补一次 `lambdaUpdate().set(列, null)`
- 前端：`api/org.ts` + `views/system/OrgList.vue`（`el-table` 树形 + `el-tree-select` 选上级 + 新增下级/编辑/删除），路由 `/system/orgs` 与「系统管理」菜单项；用户管理页新增「所属组织」列与弹窗下拉（`orgId` 一直有字段没入口，这次打通）
- 测试：`OrgIntegrationTest` 6 用例（嵌套树与排序 / 编码重复·空名·父不存在 / 防成环两次 / 改名改序清父 / 删除保护三级 / 匿名拦截）；测试 `schema.sql` 补 `sys_org` 建表与 `sys:org` 权限种子（id 13，role 1 授权）
- 验收：后端 26 个 `@Test` 全绿；真库 Flyway 到 V20，`sys_org` 有 `doc_no`；浏览器 20 条断言全绿（菜单可见、建根、新增下级有缩进、编码重复报错、改名停用、有下级拒删、用户设组织成功、组织下有用户拒删、零 JS 报错）；审计 14 条 / CSV 14 条 / URL 同步 21 条回归仍全绿
- 顺手修：组织页 `save`/`handleDelete` 缺 `catch`，会抛 unhandledrejection（MES 侧踩过的同一个坑）

## 2026-12-15 · 核心业务链路集成测试（无生产代码改动）

设计：`docs/core-flow-test-design.md`。

- 测试库 `schema.sql` 补齐 6 张表/列（对齐真库）：`base_warehouse`、`purchase_order_item.received_qty`（V5 的列一直缺）、`purchase_receive` / `purchase_receive_item`、`fin_account` / `fin_voucher` / `fin_voucher_line`；并 MERGE 4 个科目种子（1405/2202/6001/6401）
- 之前**财务凭证零测试**：借贷平衡这条最该守住的规则在 Maven 里完全没有断言
- 新增 `CoreBusinessFlowTest` 5 个用例，走真实 Service（不起 MockMvc）：
  1. 采购订单状态机：`DRAFT→SUBMITTED→REJECTED→DRAFT→SUBMITTED→APPROVED→CLOSED` 全流转 + 非法流转 `30002` + 回草稿清审核痕迹 + 非草稿禁删
  2. 未审核订单不能开入库单；入库 10@10 库存 `10/成本 10`，再入 10@20 移动加权成本变 `15`；流水 `biz_no` 可反查入库单号
  3. 超收双保险：订单 10、两张草稿各 6，先审先得——第二张审核抛 `10001`，库存只 +6，被拒单仍是草稿
  4. 出库：正常扣减，超可用量抛 `30001` 且库存不变，流水数量为负、成本金额按移动平均
  5. 凭证：入库自动记账借贷平衡（借 1405 / 贷 2202 各 100）、同业务单据幂等返回原凭证、不平账抛 `30003` 不落库、应付 `fin_payable` 金额与状态正确
- 验收：后端 31 个 `@Test` 全绿（原 26 个无回归）；真库体检：`fin_voucher` 30 张 POSTED 凭证 `total_debit <> total_credit` 为 0，`PURCHASE_RECEIVE 20 张 / SALES_DELIVERY 17 张`

## 2026-12-15 · 开放平台入库价格语义（配合 MES 领料红冲）

- `OpenApiWriteService` 入库分支：`price` 为空时沿用该物料在该仓库的**当前结存成本**（无台账/无成本才按 0 建账），显式传价仍按传入价参与移动加权
- 起因：MES 领料红冲只知道数量、不知道 ERP 成本，原按 0 入账会把移动加权成本直接稀释（70@10 退 5 后成本掉到 8.67）
- 新增 `OpenApiInboundPriceTest` 4 用例：空台账不抛 NPE、未传价成本不变、显式价生效（15→22.5）、同幂等键重放不二次变动
- 验收：后端 35 个 `@Test` 全绿；真机 65→70 且 `cost_price` 保持 10


## 2026-12-16 · 退料/红冲按原发料成本回冲（M7-D 成本口径补全）

设计：`docs/material-return-cost-design.md`。跨两仓，ERP 提供能力、MES 带原单号。

- 问题：MES 退料/红冲只推数量，ERP 入库按「当前结存成本」定价；只要领用与退回之间发生过入库，结存价已变，退料金额就把价差凭空灌进存货（真机 10→13.33），SAP 261/262 口径要求退料跟原发料走
- ERP：`StockWriteRequest.sourceBizNo`；`InventoryService.findOutboundUnitCost(bizNo, materialId, warehouseId)` 反查 `quantity < 0` 的最近出库行，查不到返回 `null` 不抛；`OpenApiWriteService` 入库定价顺序 `req.price` → 原出库单价 → 现结存成本 → 0
- MES：`MaterialReturnedPayload.sourceIssueDocNo`；红冲填原单号、退料填被退 MR 单号；`MaterialReturnHandler` 传 `sourceBizNo` 并按下同号/不同号区分备注；`issueDocNo` 与幂等键语义不动（红冲与退料不撞键）
- 坑：`inv_transaction` 出库行 `cost_amount` 正、`quantity` 负，算单价必须取绝对值；两仓同名 DTO 必须同步字段，否则 Jackson 静默丢字段（签名通过、测试全绿、真机不生效）
- 验收：ERP 39 个 `@Test`（新增 `OpenApiReturnCostTest` 4 例）、MES 107 个全绿；真机抬价到 13.3333 后退 1 件入账 10、结存回 13.3058（= (1600+10)/121 手算一致）；红冲 3 件按原出库价 39.9174 回冲；浏览器 9 条断言全绿

## 2026-12-16 · 完工回写带质检状态（M8-F）

设计：`docs/finished-goods-quality-design.md`。跨两仓：MES 判结论，ERP 落流水标记。

- 问题：MES 有完整检验闭环（检验单 + NCR），但 `WO_COMPLETED` 只推数量与批次，ERP 分不清这批货是合格、让步接收、不合格还是未检验
- ERP：`V21__trans_quality.sql` 给 `inv_transaction` 加 `quality_status` / `inspection_no`；`InventoryService.increase` 加重载接收 `QualityTag`（旧签名委托空标签，出库/盘点传空）；`OpenApiWriteService` 白名单校验四个取值（非法报 `10001`）并把中文结论拼进单据备注；库存流水抽屉新增「质量」列，补齐 `MES_IN/MES_OUT` 类型名
- MES：execution 新增 `FinishedGoodsQualityPort` + `NoopFinishedGoodsQualityPort`（`UNINSPECTED` 兜底），quality 用 `QualityFinishedGoodsPort` 实现（优先 `FINAL`、否则最新 `CONFIRMED` 检验单）；`WO_COMPLETED` 载荷与 handler 透传 `qualityStatus/inspectionNo`
- 口径：不合格也照常入库（实物已产出，账先对上），质量结论只做标记；质检库存/冻结库存维度单独立项
- 顺带修复 `InspectionServiceImpl.create` 不写 `inspectionType`：改为从计划继承，否则终检优先永远不生效
- 坑：共享 H2 内存库下，自己造的检验单若不清表且单号落在「当日序号」区间，会让后续 `QualityFlowTest` 按 count 取号撞唯一索引——测试必须 `@AfterEach` 清 `qa_inspection_order` 并用不会撞号的单号
- 验收：ERP 42 个 `@Test`（新增 `OpenApiQualityTagTest` 3 例）、MES 116 个全绿（新增 `FinishedGoodsQualityTest` 5 例 + `QualityFlowTest` 1 例）；真机与浏览器见设计文档第 8 节

## 2026-12-16 · 采购申请（请购单）与 MES 净需求推送（M11-B）

设计：`docs/purchase-requisition-design.md`。跨两仓：MES 出净需求，ERP 落请购单并转采购订单。

- 问题：M11-A 把跨工单净需求算出来了，但 ERP 没有承接「要买什么、要多少」的单据——只能人工照着报表敲采购订单，审批人（生产/部门经理）和采购员是同一个人，缺可追溯的需求来源
- ERP 新增 `pur_requisition` / `pur_requisition_item`（`V22__purchase_requisition.sql`）+ 权限 116–121：`DRAFT → SUBMITTED → APPROVED/REJECTED`，`REJECTED → DRAFT`，`APPROVED → CONVERTED → CLOSED`；请购单不带供应商，转单时才指定
- 转单规则：整单全量转、复用 `PurchaseOrderService.create`、单价取行建议价 → 物料 `purchase_price` → 0、回链 `converted_order_id/no/time`、重复转单 `30002`
- 开放平台 `POST /api/v1/open/v1/purchase/requisitions`（scope `purchase:write`）：系统单直接落 `SUBMITTED`、`source_type=MES`、`external_no` 存 MES 需求批次号；幂等复用 `sys_open_idempotency`（`purchase:requisition` api），同键同内容 `idempotent=true` 回缓存、同键异内容 `40001`、处理中 `40002`
- 前端 `采购管理 → 采购申请`：列表（关键字/状态/来源筛选 + CSV 导出）、新建/编辑、提交/审核/驳回/回草稿、转采购订单（选供应商）、关闭、详情抽屉
- 坑：`pur_requisition_item` 继承 `BaseEntity` 却漏了 `status` 列，真机转单直接 `column "status" does not exist`（H2 测试因 `schema.sql` 有该列所以全绿）——再次印证「继承 BaseEntity 的实体，DDL 必须逐列对照」，测试 schema 与迁移必须同源
- 坑：清本地 V22 时用 `DELETE FROM sys_role_permission rp USING sys_permission p WHERE rp.permission_id = p.id` 写漏了过滤条件，把 ADMIN 全部权限关联删光（66 条）——回填按 `MAX(id) + row_number()` 重建，并按 V5 口径恢复 `MES_INTEGRATION` 的 `inv:manage/stock/transaction`
- 验收：ERP 49 个 `@Test`（新增 `PurchaseRequisitionTest` 7 例）全绿、前端 `npm run build` 通过；真机 MES 应用补 `purchase:write` 后推送 414 → `PR20261216-001` 金额 1324.8、重放 `idempotent=true`、审批后转 `PO20261216-001`（DRAFT、明细 414@3.2）；浏览器 21 条断言全 PASS

## 2026-12-16 · 请购单按默认供应商拆单转单（M12-C）

设计：`docs/requisition-auto-convert-design.md`。只动 ERP：MES 推送的请购单审批后不再必须人手选供应商。

- 主数据补口：`base_material.default_supplier_id`（`V23__material_default_supplier.sql`），物料表单加「默认供应商」下拉；通用列表组件 `BaseList` 支持 `type: 'select'` 字段
- 转单：`convertAuto(id)` 按默认供应商分组、每组一张 PO（复用 `PurchaseOrderService.create`，单价口径不变）；缺默认供应商整体拒绝并点名物料编码；`markConverted` 统一回链首张 + `converted_order_nos`
- 进度回查跟着改：`converted_order_nos` 拆单号后批量查 PO，入库量在多单上按物料聚合；老单只有 `converted_order_no` 也能读
- 前端：APPROVED 行加「按默认供应商转单」（二次确认写明拆单与拒绝规则），转单列/详情改显示 `convertedOrderNos`
- 坑：Element Plus 2.x `filterable` 下拉的已选值不在 `input.value` 里，浏览器断言要读文本而不是输入框值，否则会误判「没回显」
- 验收：ERP 58 个 `@Test` 全绿（`PurchaseRequisitionTest` 14 例）、前端 `npm run build` 通过；真机 `PR20261216-008` 拆 `PO20261216-003/004`，各收 12/4 后进度 `16/30`；浏览器 11 条断言全 PASS；MES「最近的推送」回查兼容

## 2026-12-16 · 采购交期与到货逾期提醒（M12-D）

设计：`docs/purchase-delivery-design.md`。解决「买完就断线」：采购订单此前只有订单日期，没人知道哪张单该到了。

- 主数据：`base_material.lead_time_days`（采购提前期，天，对标 SAP 计划交货时间/用友存货档案采购提前期）；物料表单加字段，通用表单的 `number` 支持 `precision`（天数不要 2 位小数）
- 单据：`purchase_order_item.delivery_date`（行级交期，对标 SAP `EINDT`）+ `purchase_order.delivery_date`（头级冗余取最早行）；建单/改单时行交期 = 显式传值 → 订单日期 + 物料提前期 → 留空
- 口径：逾期只算 `status=APPROVED` 且还有未收行（`quantity > received_qty`）；草稿/已关闭/收满的不算；列表补 `overdueDays` / `openQty` 两个展示字段
- 接口：`GET /purchase/orders?deliveryStatus=OVERDUE|DUE_SOON&dueSoonDays=7`；`GET /purchase/orders/delivery-alerts?days=7` 行级返回（`DeliveryAlertView`）
- 前端：列表加「到货状态」筛选与「交期」列（逾期显示红色标签）、明细行加交期日期选择、详情明细加「已收/交期」
- 坑：只改头表 `delivery_date` 不改行会自相矛盾（真机验收时踩到，改数据要两头一起改）；Element Plus 日期选择器的 placeholder 在 input 属性里，`innerText` 读不到
- 验收：ERP 61 个 `@Test` 全绿（新增 `PurchaseDeliveryTest` 3 例）；真机 MAT-002 提前期 7 → 建单 `PO20261216-009` 交期 2026-12-23；`PO20261216-002` 交期改昨天后 `deliveryStatus=OVERDUE` 命中 `overdueDays=1 / openQty=314`，`delivery-alerts` 返回 `OVERDUE / MAT-002 / 314`；浏览器 13 条断言全 PASS

## 2026-12-16 · 工作台「采购到货提醒」面板（M12-E）

设计：`docs/dashboard-delivery-card-design.md`。M12-D 有了逾期数据，但要点进采购订单页才看得到；工作台此前只有「最近销售订单 / 经营概览」，采购侧没人盯。

- 零新接口：面板直接吃 `GET /purchase/orders/delivery-alerts?days=7`，逾期口径只有一处实现，不在前端重算
- 位置：放在「最近销售订单 / 经营概览」之后、快捷入口之前，全宽通栏；标题右侧汇总 chips（逾期 N 行 / M 行 7 日内到期）+「查看全部 →」跳 `/purchase/orders?deliveryStatus=OVERDUE`
- 明细：单号（点击跳 `?keyword=<单号>`）/ 供应商 / 物料 / 未收 / 交期 / 提醒（逾期红色「逾期 N 天」、临期橙色「N 天后到期」），只显示前 6 行；空态「近期没有到货提醒」
- 降级：走现有 `safe()`，接口失败静默成 `[]`，不拖垮工作台其余卡片；窄屏隐藏供应商列
- 验收：前端 `npm run build` 通过；浏览器 12 条断言全 PASS（面板存在、汇总「逾期 1 行」、明细 `PO20261216-002 / MAT-002 / 314 / 逾期 1 天`、「查看全部」跳转带 `deliveryStatus=OVERDUE` 且筛出该单、点单号跳 `?keyword=`、0 pageerror）；清空 PO 交期后空态文案出现，验完已恢复数据

## 2026-12-16 · 请购单部分转单（M12-F）

设计：`docs/requisition-partial-convert-design.md`。此前转单是整单全量：请购 100、先买 30 只能整单转再改量，或拆成两张重开，「请购 → 已下采购 → 已入库」在系统里失真。

- 迁移 `V25__requisition_converted_qty.sql`：`pur_requisition_item.converted_qty DECIMAL(18,4) DEFAULT 0`；老单按 `status IN ('CONVERTED','CLOSED') AND converted_order_id IS NOT NULL` 回填为 `quantity`，避免历史单显示「已转 0」
- 转单：`convert` / `convertAuto` 新增可选 `items[{itemId, quantity}]`，不传 = 各行剩余量全转（旧行为不变）；超剩余量、越权行、重复行整体拒绝并点名行号与剩余量
- 状态机：本次转完仍有剩余 → 保持 `APPROVED` 可再转；全部转满 → `CONVERTED`；`converted_order_nos` 每次**追加去重**、`converted_order_id/no` 只记首张（兼容旧查询）
- 行并发靠 `updateById` 的 version 乐观锁，同一行两次并发转单后者失败，不会双倍转出
- 开放平台回查 `RequisitionProgressView` 增 `convertedQty` / `remainingQty`，MES 可显示「还剩多少没下单」
- 前端：转单弹窗改行级表格（物料/请购/已转/剩余/本次转数量，默认剩余、上限剩余），提示未转数量留在请购单；详情明细加「已转/剩余」列；自动转单确认文案说明只转剩余
- 坑：全部转满后状态是 `CONVERTED`，再转被状态机拦（30002）而不是报「没有可转的剩余数量」——状态机优先，测试断言按此口径
- 验收：ERP 66 个 `@Test` 全绿（`PurchaseRequisitionTest` +5 = 19 例）、前端 `npm run build` 通过；真机 `PR20261216-013` 转 8/20 → 仍 APPROVED、行已转 8，余额自动转出 `PO20261216-011/012`（12 + 10）后 CONVERTED 三单串，再转 30002；`PR-009` 转 0.4/1 后开放平台返回 `convertedQty=0.4 / remainingQty=0.6`；浏览器 15 条断言全 PASS

## 2026-12-16 · 采购订单记来源请购单（M12-H）

设计：`docs/purchase-order-source-pr-design.md`。拆单 + 部分转单之后，回链只存在请购单侧（`converted_order_nos`），采购订单不知道自己从哪来：采购员看 `PO20261216-019` 不知道是哪张请购单，想反查「这张请购买了什么价」只能逐个点开单号串。

- 迁移 `V26__purchase_order_source_pr.sql`：`purchase_order` 加 `source_pr_id` + `source_pr_no`（no 用于展示与筛选免 join，id 留给将来直接跳详情）+ 索引 `(tenant_id, source_pr_no)`
- 回填：老单来源只写在备注里，按 `remark = '由请购单 ' || pr.doc_no || ' 转入'` 精确匹配补齐；真机回填 `PO-002/010/011/012/013/014/015/016/017/018` 全部命中
- 写入：`PurchaseOrderService.create(req, sourcePrId, sourcePrNo)` 重载，转单时由内部传请购单 id/号；来源**不进** `PurchaseOrderRequest`，避免调用方伪造；手工/开放平台建单走空值重载，来源保持为空
- 查询：`GET /purchase/orders` 增 `sourcePrNo`（模糊），`page(...)` 同步加参
- 前端：工具栏「来源请购单」筛选（入 `useListQuery`，刷新可保持）、表格「来源请购单」列（有值成链接，点击跳 `/purchase/requisitions?keyword=<单号>`；无值显示 `-`）、CSV 加同名列
- 坑：「来源」这类关系字段塞进创建 DTO 等于开放伪造入口；靠 remark 传语义的历史数据一旦改文案就断链，新功能一律落列
- 验收：ERP 67 个 `@Test` 全绿（`PurchaseRequisitionTest` +1 覆盖来源写入/手工单为空/按来源筛选/拆单全指向同一请购单）、前端 `npm run build` 通过；真机 `PR20261216-016` 剩余 54 里再转 7 → `PO20261216-019` 直接带 `sourcePrNo=PR20261216-016`，按该单号筛出 2 张单、手工单 `PO20261216-009` 来源为空；浏览器 9 条断言全 PASS
## 2026-12-16 · 采购入库单可回溯采购订单（M12-I）

设计：`docs/receive-source-order-design.md`。M12-H 补上 PO→PR 之后，链条最后一环仍断：入库单列表看不出这批货是哪张 PO 来的，只能点开详情再人工去订单页搜。

- 零迁移：`purchase_receive.order_id`（头）/ `order_item_id`（行）从 V5 就在，审核回写 `received_qty` 也靠它，缺的只是展示
- 为什么不加 `source_order_no` 冗余列：入库单与订单 1:1，加冗余只多一个同步点；用 `@TableField(exist=false)` 展示字段 + 一次 `selectBatchIds` 批量回填（不 N+1）
- 筛选 `GET /purchase/receives?orderNo=`：两跳（先按 `doc_no like` 查订单拿 id，再 `in`）；**订单号查不到直接返回空页**，不退化成不筛
- 前端：工具栏「来源采购订单」输入、「入库单号」后加「采购订单」列（链接跳 `/purchase/orders?keyword=`）、详情抽屉补「采购订单」描述项
- 验收：ERP 68 个 `@Test` 全绿（`CoreBusinessFlowTest` +1：列表/详情回填 orderNo、按订单号筛到、不存在单号返回空页）、前端 `npm run build` 通过；真机 `RK20261216-001 → PO20261216-002`、`PO20261214-013` 一单两批（`RK-012/013`）都能筛到、`PO-NOPE` 返回 total 0；浏览器 10 条断言全 PASS
## 2026-12-16 · 销售出库单可回溯销售订单（M12-J）

设计：`docs/sales-delivery-source-order-design.md`。M12-H/I 把采购链打通后，销售侧是同一个形状的缺口：`sales_delivery.order_id` 从 V7 就有（审核回写 `delivered_qty` 靠它），但列表看不出这批货是哪张销售订单出的；再往下一环的发票反而是通的（`fin_invoice.source_no` 已展示）。

- 后端：`SalesDelivery` 加 `@TableField(exist=false) orderNo`；`page` 加 5 参重载（4 参委托），`orderNo` 两跳筛选（先 `like` 查 `sales_order` 拿 id，命中为空返回空页）；分页后一次 `selectBatchIds` 回填；`detail` 同填
- 前端：工具栏「来源销售订单」、出库单号后加「销售订单」列（链 `/sales/orders?keyword=`）、详情抽屉补描述项
- 顺带补齐测试底座：`schema.sql` 缺 `sales_delivery/sales_delivery_item`（V7 建的表）与 1122 应收账款科目——**销售出库链路此前完全没有 `@Test` 覆盖**，只有 shell e2e
- 测试：新增 `SalesTraceabilityTest`（建单→审核→分批出库 4/6，断言列表/详情回填、按订单号筛到两张、不存在单号空页）；ERP 69 个 `@Test` 全绿
- 真机：19 张历史出库单全部回填出 `SO20261214-xxx`；按 `SO20261214-003` 筛出 `SD20261214-003`、`SO-NOPE` 返回 total 0；详情带来源
- 浏览器 8 条断言全 PASS（列存在、行值、筛选、空态、详情、跳转带 keyword 并筛到、0 pageerror）
## 2026-12-16 · 测试底座从 H2 迁到真实 PostgreSQL（M13-A）

设计：`docs/test-db-testcontainers-design.md`。用户提出「不要使用 H2，我本地有 Docker，使用真实数据库」——此前 69 个 `@Test` 全跑 H2 内存库 + 手写 `schema.sql`，与生产 PG 18 不同源，已多次付出代价（`sales_delivery` 从 V7 就有但测试库一直没有，销售出库链路长期零覆盖）。

- 依赖：`yichen-erp-admin` 删 `com.h2database:h2`，加 `testcontainers:postgresql` / `junit-jupiter`；根 pom 用 `<testcontainers.version>1.21.4</testcontainers.version>` + **把 `testcontainers-bom` 排在 `spring-boot-dependencies` 之前**导入（Boot BOM 是嵌套 import，覆盖属性无效，否则拿到的还是 1.19.7）
- 为什么必须 ≥1.21：本机 Docker Desktop 4.101（Engine 29，MinAPIVersion 1.40）会对低版本 API 的 `GET /info` 直接返回 400 且 body 是空 DockerInfo，testcontainers 1.19.7 报 `Could not find a valid Docker environment`；1.21.4（docker-java 3.4.2）正常
- 基类 `com.yichen.support.PostgresIntegrationTest`：`@SpringBootTest + @ActiveProfiles("test")` + static 单例 `postgres:18-alpine` + `@DynamicPropertySource` 注入数据源；16 个测试类改为继承，删掉各自的 `@SpringBootTest`/`@ActiveProfiles` 与重复的 `JdbcTemplate` 字段
- 建表交给 Flyway：`application-test.yml` 去掉 datasource 与 `sql.init`，`flyway.enabled: true`；**删除 `schema.sql`**（连同它长期的两份维护负担）。26 个迁移在干净库上完整跑通，顺带验证了迁移链本身
- 隔离：`@BeforeEach` 查 `pg_tables`，保留 `flyway_schema_history`/`sys_tenant`/`sys_role`/`sys_permission`/`sys_user(_role)`/`sys_role_permission`/`fin_account`，其余 `TRUNCATE CASCADE`；非 admin 用户先删授权再删用户。**不用 `@Transactional` 回滚**——内层事务会参与外层事务，抛异常时数据不真回滚，"整单回滚"类断言会失效
- 验收：`mvn clean package` 全绿 69 tests（Flyway 26 个迁移 + 两次上下文启动），`docker ps` 可见 `label=org.testcontainers=true` 的 `postgres:18-alpine`；跑完按约定 `docker rm -f $(docker ps -a --filter "label=org.testcontainers=true" --format "{{.ID}}")` 清理，用户自己的 `yichen-*` / `yc-redis` 容器一个未动
- 遗留：MES 仓（`yichen-mes`）测试底座同样待迁，另开 M13-B

## 2026-12-16 · 一键部署基建（M13-C，ERP）

设计：`docs/deploy-design.md`。用户要求「做之前先检查这两个项目有没有部署脚本」——查完两个仓都没有：ERP 只有 `docker-compose.yml` 起 postgres/redis/minio，没有 Dockerfile、没有应用容器，`scripts/` 里 9 个 `.sh` 全是 e2e 测试；CI 触发分支写 `main/develop` 而实际是 `master`，从未触发过。

- 后端镜像：多阶段 `maven:3.9-eclipse-temurin-17` → `eclipse-temurin:17-jre`，非 root（uid 10001）、`JAVA_OPTS` 默认限堆 + 时区上海、`/dev/tcp` 探活；构建阶段 `-DskipTests`（测试要 Testcontainers，容器里没 Docker）
- 前端镜像：`node:22-alpine` 编译 → `nginx:alpine` 托管 dist，`/api/` 反代 `app:18080`、`/assets/` 30 天缓存、history 回退 `index.html`，顺带反代 `/doc.html`、`/v3/`、`/webjars/`
- compose 叠加：`docker-compose.prod.yml` 补 `app` + `web`，PG18 独立卷 `pgdata-prod`，端口全绑 127.0.0.1；`deploy.sh` 提供 `build/up/down/ps/logs/reset-db`，`up` 会检查 `.env`、轮询健康、打印地址
- 配置外置：`application.yml` 的数据源/Redis/JWT 改 `${ENV:默认值}`（默认值＝原本地值，本地 `spring-boot:run` 行为不变）；`.env.example` 给模板，`.env` 进 `.gitignore`
- CI 分支改 `master`
- 真机验收：`./deploy.sh up` 后 `/actuator/health` = `UP`、`8080` 返回前端 HTML、经 Nginx 走 `POST /api/v1/auth/login` 拿到 token（反代通）；`down` 再 `up` 数据仍在（Flyway 不重复迁移，admin 可登录）；开发库 `yichen-postgres` 数据 16 张请购单完好
- 踩坑（已写进设计文档）：① `ports`/`volumes` 在叠加层是**追加合并**，必须 `!override`，否则生产 PG 同时占 15432+25432；② 同名服务且不改 `container_name` 会把开发容器 `yichen-postgres`/`yichen-redis` 当成配置变更直接重建（开发库容器当场消失，卷里数据还在）→ 改 `-prod` 容器名 + `deploy.sh` 加 `-p yichen-erp-prod`；③ `dependency:go-offline` 在多模块 SNAPSHOT 项目里会长时间重试卡死，改为一次拷源码直接 `package` + BuildKit `--mount=type=cache,target=/root/.m2`；④ 容器里没有宿主 `~/.m2/settings.xml`，需 COPY 阿里云镜像配置，npm 同理设 `registry.npmmirror.com`
- 测试：M13-C 只改配置与部署文件，`mvn clean package` 仍 69 tests 全绿


## 2026-12-17 · 采购到开票追溯（M12-K-A，ERP，无迁移）

设计：`docs/purchase-invoice-trace-design.md`。背景是「采购订单付了多少钱、开了多少票」在系统里查不到——`purchase_order` 只有订单总额，发票只挂在应付单上，两张表之间隔了「应付单 → 入库单 → 采购订单」三跳。本次按金额级打通（行级「已开票数量」需要给发票加明细行，属发票校验/三单匹配范畴，不做）。

- 模块边界：`yichen-erp-purchase` 单向依赖 `finance`（入库审核调 `FinanceService`），finance 不能反向依赖 purchase。所以接口 `com.yichen.common.spi.PurchaseOrderTrace` 放 common，purchase 侧 `PurchaseOrderTraceImpl` 实现（`orderNoByReceiveIds` / `receiveIdsByOrderNo`），finance 侧 `ObjectProvider` 可选注入——trace 不在时按「无关联」降级成空页，不做强制依赖
- 发票 → 采购订单：`FinInvoice` 加 `@TableField(exist=false) purchaseOrderNo`，列表按「payable.id → payable.biz_id（入库单 id）→ 采购订单号」批量回填（两次 `in` 查询，无 N+1）；查询参数 `purchaseOrderNo` 走两跳（先按单号拿入库单 id，查不到直接空页），销项发票 + 订单号一定空页（销项不来自采购）
- 采购订单 → 开票进度：`PurchaseOrder` 加三个展示字段 `receivedAmount`/`invoicedAmount`/`invoiceStatus`，由 `fillInvoiceFields` 一次查入库单 + 两次应付汇总算出；口径 **分母是已入库金额（应付金额）不是订单总额**——没入库就没有应付，谈不上开票；`NOT_INVOICED`（已入库为 0 或已开票为 0）/ `PARTIAL` / `INVOICED`（开票 ≥ 入库且入库 > 0）
- 筛选：`invoiceStatus` 先按基础条件取候选再算状态，命中为空直接返回空页（沿用「两跳查不到不退化成全量」的约定），非空才 `in(id, 命中集合)`
- 前端：采购订单页加「已开票」列（状态标签 + 金额）、「开票状态」下拉、详情抽屉「开票进度（已入库 / 已开票 + 标签）」、CSV 三列（已入库金额 / 已开票金额 / 开票状态）；发票页进项时显示「来源采购订单号」筛选，表格加「采购订单」列可点到订单页，详情加来源项
- 验收：`mvn clean package` 72 tests 全绿（新增 `PurchaseInvoiceTraceTest` 3 用例）；真机用 `PO20261216-002`（已入库 320）+ `RK20261216-001` 应付造两张进项发票实测三态流转：0 → 部分开票 100/320 → 全额 320/320 已开票 → 作废第二张回退到 100/320 部分开票；发票列表 `purchaseOrderNo` 回填与筛选、销项+订单号空页均符合预期；浏览器回归（Edge headless）× 采购订单页/发票页：列、下拉、标签、抽屉、跳转全对，`pageerror` / `console.error` / 接口 `code≠0` 均为 0

## 2026-12-17 · 发票校验/行级三单匹配（M12-K-B，ERP，V27）

设计：`docs/invoice-verification-design.md`。M12-K-A 只做到金额级（发票总额 ≤ 应付余额），答不了「这张发票对应哪几次入库、开了多少数量」。本次补行级，对标 SAP MIRO/LIV、Oracle 2-way/3-way match、用友金蝶采购发票核销、Odoo Vendor Bill 的 `purchase_line_id`；**不做**价格容差、GR/IR 中间科目、税额换算、销项明细行、行级红冲。

- 数据模型（V27）：新表 `fin_invoice_item`（发票头 id / 行号 / `receive_item_id` / `order_item_id` / 物料 / 数量 / 单价 / 金额 / 状态），`CHECK (quantity > 0)`，两个索引按发票头与入库行；`purchase_receive_item` 加 `invoiced_qty DECIMAL(18,4) DEFAULT 0`。**行级已开票数量的真值是入库行**，订单行只是展示
- 模块边界：`common.spi.PurchaseReceiveTrace`（`receiveLines` / `orderItemInvoicedQty` / `incrementInvoicedQty`）+ `ReceiveLine` record（含 `openQty()` 计算剩余可开），purchase 侧 `PurchaseReceiveTraceImpl` 实现，finance 侧 `ObjectProvider` 可选注入——沿用 M12-K-A 的做法，保持 finance 不反向依赖 purchase
- 并发：`PurchaseReceiveItemMapper.addInvoicedQty` 用条件更新 `COALESCE(invoiced_qty,0)+#{delta} BETWEEN 0 AND quantity`，更新 0 行即抛 30002 并让整单回滚；同一请求内对同一入库行多次 delta 先 `merge` 再落库
- 服务：`InvoiceService.createWithItems` 校验行属于该应付的入库单、数量 > 0 且 ≤ 剩余、单价缺省取入库价、行金额 4 位 HALF_UP、头金额按行汇总（与传入 `req.amount` 差 > 0.01 直接拒绝），仍走 `ensureWithinLimit`；`issue` 累加、`void` 回退；新增 `GET /finance/invoices/receive-lines?payableId=`（`fin:invoice`）
- 前端：登记发票弹窗加「按入库行登记」开关（仅进项 + 已选应付时出现），打开后带出可开票行（物料 / 入库量 / 已开票 / 本次数量 / 单价 / 金额）+ 行合计；发票详情抽屉加「发票明细」表；采购订单详情明细加「已开票」列
- 验收：`mvn clean package` 76 tests 全绿（新增 `InvoiceVerificationTest` 4 用例：按行开票累加与作废回退 / 行级超开被拒 / 预置 98 再开 5 触发条件更新失败回滚 / 老总额流程仍可用且总额与明细不一致报错）；真机 `RK20261217-001`（50 件 @3.2 → 应付 160）按行开 30 → 96 元，订单行 `received 150 / invoiced 30`，超开 25 被拒「剩余 20.0000」，作废后行级归零
- 浏览器回归发现两个只看接口发现不了的前端 bug，均已修：① 登记弹窗根本打不开——`el-input-number` 的 `:max="selectedRemaining"` 在未选单据时为 0，`min=0.01 > max=0` 让 Element Plus 在渲染期抛错、整个 dialog 渲染中断；改为 `:max="x > 0 ? x : undefined"`（`Receivable`/`Payable` 同款一并修）。② 详情抽屉明细永不显示——`openDetail(row)` 只用列表行数据，`items` 一直是空；改为抽屉先开、再 `getInvoice(id)` 合并（失败静默丢明细）。顺带按行登记时弹窗加宽到 940px（5 列在 520px 里被裁）、采购订单详情抽屉 600→820px（8 列放不下）
- 回归结果：登记（带出已开 24 / 填 12 / 行合计 38.40）→ 草稿 `JX20261217-009` → 详情明细 1 行 → 界面开票成功 → 订单明细「已开票 48.00」、开票进度「已入库 ¥480.00 / 已开票 ¥253.60 部分开票」，`pageerror` / `console.error` / 接口 `code≠0` 全为 0

## 2026-12-17 · 库存状态维度（M14，ERP，V28）

设计：`docs/stock-status-design.md`。此前 `inv_transaction.quality_status`（V21）只是流水标记，不合格品照样进可用库存，出库照样能领走——等于「质检」只贴在记录上，没落到库存维度。本次把库存拆成 SAP 式三状态：**非限制使用 / 质检库存 / 冻结库存**，对标 SAP `MARD`（`LABST`/`INSME`/`SPEME` + `MBEW` 一份成本）、Oracle 的 locator/status、用友金蝶的「库存状态」。

- 建模范式的选择：**列式**而不是行式。`inv_stock` 仍是「物料 + 仓库 + 批次」一行，加 `qc_qty` / `blocked_qty` 两列，`quantity` 语义收窄为非限制使用。理由：SAP `MARD` 本身就是一行三列、成本在 `MBEW` 全局一份；列式天然保证「同一物料仓只有一份成本」，不用跨状态同步 `cost_price`（Odoo 那种 QC location 行式模型一旦漏同步就漂移）。代价是盘点到质检库存这类需求要另设计（列进「不做项」）
- V28：`inv_stock` + `qc_qty`/`blocked_qty`；`inv_transaction` + `stock_status`；`inv_stock_daily` + 两列；新表 `inv_status_transfer` / `inv_status_transfer_item`；权限 `inv:status`（122，parent 70）+ `:edit` / `:delete` / `:audit`（123–125，ADMIN 授权沿用 `MAX(id)+p.id` 幂等写法）
- `InventoryService`：`increase` 收敛成 10 参版本（QualityTag + stockStatus），只把 `UNQUALIFIED` 判进质检库存（`UNINSPECTED` 不隔离，否则采购入库、开放平台入库等既有调用点行为全变）；移动加权成本的分母改成三状态总量；`decrease` 仍只吃非限制，报错文案补「另有质检库存 X、冻结库存 Y 不可用，需先做库存状态转移」——比干巴巴的「库存不足」可操作
- 状态转移：`InvStockMapper.moveStatusQty` 一条 SQL 条件更新「源列减、目标列加、version+1」，`WHERE 源列 >= qty`，列名只来自白名单（`quantity`/`qc_qty`/`blocked_qty`），更新 0 行抛 30001；每个方向写两条镜像流水（`UN_TO_QC` 出 + 入），`balance_qty` 记「被变动那个状态变动后的余量」。方向白名单六向，同状态 30002
- 验收：`mvn clean package` **81 tests 全绿**（新增 `StockStatusTest` 5 用例：不合格入质检、混合入库共用成本、出库不可动用质检、QC→非限制对调数量且成本不变、方向/超量/并发守卫）
- 真机（18080 + 开发库）：V28 成功迁移；`ST20261217-001` 非限制 12 → 质检 2（台账 10/2）；`ST-002` 放行回 12/0；全量转质检后再 `stock/adjust OUT 1` 报「库存不足：可用 0，需要 1（另有质检库存 12、冻结库存 0 不可用，需先做库存状态转移）」；流水成对出现 `UN_TO_QC -12/+12`、`QC_TO_UN -12/+12`
- 浏览器回归（Edge headless）：台账 11 列（可用量/质检/冻结）＋「有质检库存」筛选命中 1 行＋行内「转移」带参跳到状态转移页并自动预填物料仓库＋保存草稿 `ST-010`＋审核生效＋详情抽屉＋回台账 qc 归零，`pageerror` / `console.error` / 接口 `code≠0` 全为 0
- 顺带修一个全站样式缺陷：`theme.css` 里 `.el-dialog__headerbtn { top: 50% }` 是相对 `.el-dialog`（不是 header）定位，关闭按钮一直浮在弹窗垂直中部；改成 `top: 8px` 后所有弹窗的 ✕ 回到页眉右侧

## 2026-12-17 · 质检判定自动放行（M15，ERP+MES，无迁移）

设计：`docs/stock-release-design.md`。M14 把质检库存做成库存维度后，放行还得人工开状态转移单——MES 已经判定合格了，ERP 还挂着一堆质检库存等人点按钮。本次补齐断点，对标 SAP QM 的 UD（使用决定）+ 移动类型 321/343/344、Oracle 的 quality status 变更、用友金蝶的「质检转可用」。**整批放行**（不按抽样数量拆分），自动单 `auditor_id` 留空靠 remark 追溯。

- 时序论证（设计文档第 3 章，前置依赖）：MES 完工回写 `WO_COMPLETED` 会调 `QualityFinishedGoodsPort.resolve` 取该工单最新 `CONFIRMED` 检验单（优先 `FINAL`）的判定，`PASS→QUALIFIED / CONCESSION / FAIL→UNQUALIFIED`，取不到才 `UNINSPECTED`。所以「先判定后完工」时 ERP 直接落非限制，UD 到达时接口 SKIP 是正确的；**谁把 `resolve` 改成固定返回 `UNINSPECTED`，SKIP 就变永久滞留**
- 接口：`POST /api/v1/open/v1/inventory/quality-release`（`SCOPE_inventory:write`），入参 `idempotencyKey / externalNo(工单号) / inspectionNo / decision(PASS|CONCESSION|FAIL) / remark`；返回 `bizNo(ST 单号) / fromStatus / toStatus / quantity / balanceQty / skipped / reason / idempotent`
- 定位与数量：按 `biz_no=externalNo AND trans_type='MES_IN' AND quantity>0` 取最近入库流水拿物料仓库，再 `getStock(materialId, warehouseId)` 取**该状态当前余量**整批搬（不搬入库流水数量）；目标状态 `FAIL→BLOCKED`，其余 `UNRESTRICTED`；源状态按 `QC → UNRESTRICTED → BLOCKED` 顺序取第一个有余量的
- 幂等：`UD:{检验单号}`；把原先长在 `OpenApiWriteService` 里的 ~60 行幂等逻辑抽成 `OpenApiIdempotencySupport`（`requireContext / validateKey / begin / isReplay / cachedAs / markSuccess / nextDocNo`），4 个写接口共用一份实现；`begin` 多一个 remark 参数（`OpenApiQualityTagTest` 断言幂等记录 remark 含「让步接收」，抽取时漏掉过一次）
- 跳过语义：无入库流水、已在目标状态 → `skipped=true` + reason，**并按成功写幂等缓存**，避免 MES 把它当失败重试到 DEAD
- 验收：`mvn clean package` **88 tests 全绿**（新增 `QualityReleaseTest` 7 用例：复检放行 QC→UN、判 FAIL 冻结、已在目标状态 skip、无流水 skip、幂等重放/改判定 40001/skip 也缓存、冻结后复检 BLOCK→UN、非法判定与空余量）
- 真机（18080 + 开发库，MES 18081 实时投递）：不合格入库 5 → 判 PASS → `ST20261217-011` QC→UN 5 件、台账 17/0/0、自动单 `auditor_id` 空 + 备注含检验单号；同键重放 `idempotent=true`；同键改判 FAIL 报 `40001`；合格入库后判 PASS 返回 `skipped=已处于非限制库存`；判 FAIL 得 `ST20261217-012` QC→BLOCKED 4 件。MES 全链路：检验单 `QI202612170001` 判定 PASS → 确认 → `sys_outbox` `INSPECTION_DECIDED` NEW → SENT（`bizNo=ST20261217-013, QC→UNRESTRICTED, qty=6.0`）→ ERP 台账 6/0/0
- 浏览器回归（Edge headless）：ERP 状态转移页三张自动单备注都带检验单号与判定、详情抽屉转出/转入状态正确；MES 事件投递页 `INSPECTION_DECIDED` 显示「已投递 / 0 次重试 / ST 单号」、详情含载荷；`pageerror` / `console.error` / 接口 `code≠0` 全为 0

## 2026-12-17 · 批次化库存写入（M16-A，ERP+MES，V29）

设计：`docs/batch-management-design.md`（三期路线：A 录入侧 → B 出库侧 → C 批次主数据与效期）。做之前先核了一遍前置事实：`inv_stock` 的唯一索引 `uk_inv_stock (tenant_id, material_id, warehouse_id, batch_no)` 从 V5 就有、`inv_transaction.batch_no` 与 `inv_stock_daily` 口径都兼容、`InvStockMapper.moveStatusQty` 第 3 个参数本来就是批次——**数据库层早就支持多批次，缺的是业务层**：`InventoryService` 全线写死 `DEFAULT`，采购入库、销售出库、调拨、盘点、开放平台 8 个调用点都没有批次入参。本次把「录入侧」的批次打通。

- V29：`purchase_receive_item` + `batch_no VARCHAR(64)`（可空，兼容历史单）、`inv_status_transfer_item` + `batch_no VARCHAR(64) DEFAULT 'DEFAULT'`、补索引 `idx_inv_stock_batch (tenant_id, material_id, warehouse_id, batch_no)`
- `InventoryService`：`BATCH_DEFAULT` / `BATCH_MAX_LENGTH`(64) 提为 public；`normalizeBatch` 统一归一（空/空白 → DEFAULT、trim、超长抛 10001——空批次**绝不写 null**，唯一索引对 null 是分开的，留 null 会造出重复行）；`getStock` / `getOrCreateStock` / `increase` / `decrease` / `transferStatus` 各加一个带 `batchNo` 的重载，旧签名全部委托 `DEFAULT`（8 个调用点不改也不变行为）；`writeTransaction` 签名加批次并在内部再归一
- 出库的报错必须可操作：`decrease` 在 DEFAULT 不足时调 `batchHint`，查「同物料同仓其它批次可用量前三」拼成「（同一物料其它批次尚有可用量：批次 B1 20、B2 5，请指定批次出库）」——只报「库存不足」等于让用户对着一个查不出原因的数字发呆
- 成本口径：**批次内独立移动加权**（同 SAP 的批次评估、Odoo 的 lot 成本）。开放平台入库未传价格时，沿用成本优先取该批次自己的结存成本，批次还没建账才退回 DEFAULT 桶——跨批次沿用会把 A 批的成本灌进 B 批，金额凭空变形
- 采购入库：`ReceiveRequest.Item.batchNo` → 建单时即 `normalizeBatch` 落库（不让空批次拖到审核阶段才发现），审核时按明细批次 `increase`
- 状态转移：去重键从 `物料#仓库` 改为 `物料#仓库#批次`（同物料不同批次必须分两行），明细落 `batch_no`，审核按明细批次 `transferStatus`；`fillDisplay` 的「源状态现有」也改成按明细批次取（否则展示的是 DEFAULT 桶，与提交后的 30001 对不上）
- 质检放行（M15 的落点修正）：`OpenApiQualityReleaseService` 从「按物料+仓库取台账」改为「按入库流水上的 `batch_no` 取台账」，转移明细带批次。整批放行的前提是「这一批」，跨批搬运会把别的批次的量算进来
- MES：`StockWriteRequest` 加 `batchNo`（与 ERP 同名 DTO 必须一一对应，否则 Jackson 静默丢字段、签名通过数据丢失），`WorkOrderCompletedHandler` 把工单的 `productBatchNo` 真正传过去（此前只写在 remark 里）
- 前端：台账加「批次号（模糊）」筛选并同步进 URL（`?batchNo=M16A`）、采购入库明细加「批次」输入列（不填则入默认批）、状态转移明细加「批次」列且「源状态现有」按批次取、转移单详情显示批次；`StatusTransfer.vue` 的 `refreshStockMap` 原来按「物料+仓库」把多批次**累加**，改成按「物料+仓库+批次」直接取行
- 验收：`mvn clean package` **96 tests 全绿**（新增 `BatchStockTest` 8 用例：入库带批建批次行且流水记批次、多批次共存互不串量与成本、采购入库明细带批、批次归一与超长 10001、转移只动目标批次、转移超批次余量 30001 点名批次、未指定批次出库时提示其它批次、放行按入库批次定位）
- 真机（18080 + 开发库）：V29 成功迁移；同一物料两批次入库 10@6.5 与 4@9 → 台账 `M16A-B001 10/6.5`、`M16A-B002 4/9` 各自一行、DEFAULT 桶未被动；按批转移 `ST20261217-014` 把 B001 的 4 件搬到质检 → 台账 6/4，B002 保持 4/0
- 浏览器回归（Edge headless）：台账 11 列含「批次」+ 批次筛选命中 2 行（金额 ¥65.00 / ¥36.00 与数量成本对得上）、状态转移新建明细「批次 / 源状态现有」、已审核单详情显示 `M16A-B001 / 源状态现有 6.00`、采购入库弹窗明细出现「批次」列，`pageerror` / `console.error` / 接口 `code≠0` 全为 0
- **已知限制（M16-B 必做，不是可选）**：调拨、盘点、销售出库、MES 领料出库仍不带批次，一律扣 DEFAULT 桶。DEFAULT 无货而其它批次有货时报 30001 并点名批次（不会静默算错账），但**功能上多批次物料暂时无法调拨/盘点/销售出库**——只要有一张入库单带了非 DEFAULT 批次，这条路径就会挡住。因此 M16-A 上线后应尽快做 M16-B，期间不要在采购入库里填批次做长期业务

## 2026-12-17 · 出库按批（M16-B，ERP，V30）

设计：`docs/batch-outbound-design.md`。M16-A 把「入口」打通后，出口（销售出库 / 调拨 / 盘点 / MES 领料）仍一律扣 `DEFAULT` 桶，只要有一张入库单填了真实批次，这些路径就会被 30001 挡住。本次把出口也按批打通，并定死分配策略：**指定批次只扣该批；未指定批次 → DEFAULT 优先 → 建账最早 → id 升序（FIFO），只做 FIFO 不做 FEFO**（效期字段 M16-C 才有）。

- V30：`sales_delivery_item` / `inv_transfer_item` / `inv_check_item` 各加 `batch_no VARCHAR(64)`。存 `null` 表示「审核时自动分配」，**不能存 DEFAULT**——存了就永远不触发 FIFO
- `InventoryService.issue(...) → IssueResult`：逐批扣减、每批一条 `inv_transaction`、各按批成本；`totalCostAmount` 是各批金额之和，`batchNos()` 给出实际动到的批次；不足抛 30001 并点名「跨 N 批可用 X」
- `lastOutCostAmount` → `outCostAmount`（**求和**而不是取最近一条）：跨批出库有多条流水，取最后一条等于按最后一批的单价结整单成本
- 销售出库：审核走 `issue`，成本分录直接吃 `totalCostAmount`，实际批次回写明细（审核后能看出「这单出的是哪几批」）
- 调拨：源仓 `issue` → 按 `allocations` 逐批 `increase` 到目标仓，批次随货走、成本按源批；明细回写批次串与加权价
- 盘点：账面按批次快照；**未指定批次而该物料在本仓有真实批次 → 10001**（否则账面 0、实盘 N，审完就是凭空盘盈）；审核 `adjustQty` 带批次
- 开放平台出库：走 `issue`（MES 领料没有批次概念，FIFO 兜底），响应加 `batchNos`，`balanceQty` 改为该物料在该仓的**总量**（跨批时「最后一批余量」没有业务含义）
- 前端：三张单明细加「批次」下拉（选项带余量/账面量，空值「自动（FIFO）」/「默认桶」）、详情抽屉显示批次；调拨可用量键改「仓库-物料-批次」；盘点选物料时如有真实批次弹提示、未填实盘时差异列显示「—」
- 验收：`mvn clean package` **106 tests 全绿**（新增 `BatchOutboundTest` 10 用例：指定批只动该批、FIFO 默认优先、跨批两条流水与成本求和、跨批不足整单回滚、开放平台响应带批次与总量结存、调拨同批/跨批、盘点必须指定批次（含 DEFAULT 行已存在的情况）、销售出库回写批次与凭证 6401=Σ）
- 真机（18080 + 开发库）：出库 25 件不传批次 → `DEFAULT -20 @130` + `M16A-B001 -5 @32.5`、`batchNos=DEFAULT,M16A-B001`、`balanceQty=11`；调拨跨批后在目标仓生成三个批次行、加权价 8.3125 与手算一致；盘点不指定批次 10001；销售出库凭证 6401/1405 = 40（5×8）
- 浏览器回归（Edge headless）：三张单明细表都有「批次」列，销售出库下拉出 `DEFAULT（余 118.00）`，盘点切主仓库后列出 5 个批次带账面量并弹出「该物料在本仓已按批次记账」，调拨详情抽屉显示 `M16A-B001,M16A-B002,M16B-B001`；`pageerror` / `console.error` / 接口 `code≠0` 全为 0
- 两个真机才暴露的问题已修：盘点守卫错判「DEFAULT 行在表里就是默认桶可盘」、开放平台 `balanceQty` 返回扣减总量

## 2026-12-17 · 批次主数据与效期（M16-C，ERP，V31）

设计：`docs/batch-master-design.md`。M16-A/B 只把批次当「编号」，无档案、无效期、无追溯：批次号是自由文本，没人管它生产于何时、还能不能用；出库只认 FIFO，效期形同虚设。本次把批次升级成主数据，并让效期真正参与出库决策。

- V31：新建 `base_batch`（`uk_base_batch (tenant_id, material_id, batch_no) WHERE deleted=false` + `idx_base_batch_expiry`）；`purchase_receive_item` 加 `supplier_batch_no / production_date / expiry_date`；权限种子 126 `base:batch`(MENU)、127 `:edit`、128 `:delete`
- base 模块 `BatchService`：`ensureBatch`（入库自动建档，**只补空缺不覆盖人工维护值**——自动建档拿到的效期是「接口传的」，人工改过的日期不能被下一次入库抹掉）、`effectiveStatus`（`EXPIRED` 查询时按 `expiry_date < 今天` 计算，不靠定时任务：定时任务没有租户上下文，本项目一贯绕开）、`assertUsableForOutbound`、`nextDocNo`（`BB`+日期+流水，走 `selectMaxDocNoIncludeDeleted`）
- inventory：`BatchInfo` 参数对象（避免 `increase` 继续长参数）、`BatchQueryService`（列表带跨仓结存与 `expiryStatus=EXPIRED|NEAR_EXPIRY|NORMAL` 筛选、`trace` 正反向流水）、`/api/v1/inventory/batches` + `/{id}/trace`
- `InventoryService`：`increase` 收口到 `BatchInfo` 重载（入库先 `ensureBatch` 再落台账）、`issue(..., strategy)` 支持 `FIFO`/`FEFO`，分配顺序改为**三档优先级**（效期内 → 无效期 → 过期/冻结垫底）
- purchase：入库明细三字段透传，批次空值存 `null`（不 normalize 成 `DEFAULT`，否则永远不触发 FIFO）
- openapi：`StockWriteRequest` 加 `supplierBatchNo/productionDate/expiryDate/strategy`，入库随货建档、出库可指定策略
- 前端：新页 `/base/batches`（列表 + 效期/状态/物料筛选 + 建档编辑抽屉 + 追溯抽屉 + 冻结解冻 + CSV 导出，`useListQuery` 接 URL）；台账批次列可点击跳档案、采购入库明细加三列
- 验收：`mvn clean package` **119 tests 全绿**（新增 `BatchMasterTest` 13 用例：自动建档幂等与只补空缺、过期禁出、冻结禁出、FEFO 挑早到期、**FEFO 不优先过期批**、FIFO 仍按建账顺序、追溯正反向、效期筛选、状态流转）
- 真机（18080 + 开发库）：开放平台三批入库自动建档 `BB20261217001/002/003`（`source_type=PRODUCTION`、`source_doc_no` 记 MES 工单号）；FEFO 出库 3 → `M16C-EARLY`（修前错扣 EXPIRED）；FIFO 出库 8 → `M16B-B002,M16C-LATE`；指定过期批 → `10001 已于 2026-12-01 过期`；冻结后指定出库 → `10001 已冻结`；采购收货带供应商批号 → 档案 `source_type=PURCHASE`、`source_doc_no=RK20261217-002`
- 浏览器回归（Edge headless）：20 项断言全 true、`problems: []`（列表批次与过期标签、过期筛选、追溯抽屉正反向、追溯/台账互相跳转并带筛选、采购入库三列、冻结二次确认与生效）
- 本轮踩坑：
  - **FEFO 首版把过期批排第一**：`COALESCE(expiry_date,'9999-12-31') ASC` 只是「无效期排最后」，过期日期越早排得越前，系统等于主动优先发过期料。真机出库 3 件、仓里 38 件正常货却选中过期批才发现。改成三档分组后补两个用例锁死
  - **批次列表 13 列 + `fixed="right"` 操作列会遮住金额列**（与 AGENTS.md 既有踩坑同因）：首版列宽合计超出可视区，`fixed` 列直接盖在「结存金额/来源」上，截图才看出来——「生产/失效日期」合并两行、砍掉独立「检验」「来源」列（信息移入追溯抽屉）、操作列压到 242px 并缩按钮间距后才放得下
  - **`IssueResult.batchNos()` 是方法不是字段**：`@Getter` 不会生成 `getBatchNos()`，前端/服务读批次串要用方法调用，写成 getter 编译不过

## 2026-12-17 · 物料保质期与 MES 完工带效期（M17，ERP V32 + MES 无迁移）

设计：`docs/batch-expiry-mes-design.md`。M16-C 把批次做成了档案，但效期只有「手工在采购入库里填」一个来源：MES 完工入库带过来的成品批次只有批次号，`production_date / expiry_date` 全空 —— 成品批次永远排在「无效期」档，FEFO 对它无效，过期也拦不住（因为不知道什么时候过期）。本次补上效期的**来源**。

- **V32**：`base_material.shelf_life_days INTEGER`（SAP MHDHB 总货架寿命；0/空 = 不按效期管控）
- **规则集中在一处**：`BatchService.ensureBatch` 里，调用方没给保质期时取物料主数据，再由 `normalizeDates` 按「生产日期 + 保质期」推算失效日期。MES / 采购 / 手工建档三个入口都只说「这批货是哪天生产的」，谁都不用知道物料保质期是 180 天还是 365 天
- **取值优先级**：调用方显式传的 `shelfLifeDays` → 物料主数据 → 都没有则不推算；显式给 `expiryDate` 时不推算（供方给的有效期更准）
- 开放平台 `StockWriteRequest` 补 `shelfLifeDays`（M17），入库构造 `BatchInfo` 时透传
- MES `StockWriteRequest` 补齐 `supplierBatchNo / productionDate / expiryDate / shelfLifeDays / strategy` 五个字段（与 ERP 一一对应；不补就是 M16-A 那个「签名通过、接口 200、字段静默丢失」）
- MES `WorkOrderCompletedPayload` 加 `completedDate`，`writeOutbox` 取 `actualEndTime` 的日期（**不用计划日期**：批次效期是事实记录，按计划日期算会把货架寿命算早），`actualEndTime` 为空时用当天兜底；`WorkOrderCompletedHandler` 透传为 `productionDate`
- 前端：物料页表单加「保质期(天)」+ 列表加「保质期」列（`BaseList` 的 `Column` 新增通用 `formatter` 支持）
- 验收（ERP `mvn clean package` **122 tests 全绿**；MES 180 tests 全绿）：
  - `BatchMasterTest` 新增 3 用例：只给生产日期时从物料主数据取保质期推算、物料无保质期时不推算、显式失效日期优先
  - MES `FinishedGoodsQualityTest` 新增 1 用例（完工载荷带 `completedDate`）、`OutboxDispatchTest` 新增 1 用例（payload → 请求体 `productionDate` 透传）
- 真机（MES 18081 带 ERP 集成 + ERP 18080 + 开发库）：
  - 物料 MAT-001 设保质期 180 天 → MES 建工单 `WO202612170001`（批次 `M17-EXP-001`）→ 下达（`force=true` 跳过缺料）→ 派工/开工/报工 5/完工
  - MES outbox payload：`"completedDate":"2026-12-17"`，状态 SENT
  - ERP 批次档案：`M17-EXP-001 / 生产 2026-12-17 / 失效 2027-06-15 / 保质期 180 / PRODUCTION / WO202612170001`（180 天推算正确）
  - 批次列表接口 `remainingDays=180`、`qty=5`
- 浏览器回归（Edge headless）：9 项断言全 true、`problems: []`（物料页「保质期」列与 180 天、编辑弹窗有保质期输入、批次页 M17-EXP-001 的生产/失效日期与剩余天数、追溯抽屉显示来源工单 `WO202612170001`、采购入库页未被破坏）

## M22-B 产成品成本重估（V33，2026-12-18）

设计：`docs/finished-goods-cost-revaluation-design.md`。M22-A 让完工入库按工单材料成本定价，但「成本没算出来」时只能按默认价暂估 —— 那是**错的金额已经落进存货**。M22-B 补齐纠正链路（对标 SAP MR22 / 用友成本调整单）。

- **V33**：新表 `inv_cost_adjust`（`doc_no` 唯一、`work_order_no` 索引），无草稿态：重估是纠正，不需要二次确认
- **两个分母不能混**：新单价 = 目标材料成本总额 ÷ **原入库数量**（单位成本是工单属性）；差额 = (新单价 − 旧单价) × **在手量**（已出库部分成本已结转并出凭证，按入库量重估等于改历史账，留给 M21-C）
- **不改历史流水**：原 `MES_IN` 行不动，另记 `trans_type=COST_ADJ / quantity=0 / cost_amount=差额`（`balance_qty` 不动）—— 账能对上，也能追溯
- **差额 < 0.01 落 `SKIPPED` 单不动账**：直接 return 会让「这条工单为什么没调整」无从回答
- **分层**：`InventoryService.adjustCost` 只碰台账与流水，`InvCostAdjustService` 只出单 —— 库存层不依赖单据表
- 开放平台 `POST /open/v1/inventory/cost-adjust`（scope `inventory:write`，幂等 `CA:{工单号}:{金额}`，命中回放首次结果，跳过也缓存）
- 管理端 `GET /api/v1/inventory/cost-adjusts`（只读，权限沿用 `inv:stock`）+ 前端新页「成本重估单」（列表 + 详情抽屉 + URL 同步筛选）
- 验收（ERP `mvn clean package` **135 tests 全绿**，MES 208 tests 全绿）：
  - `CostAdjustTest` 5 例：全量在手重估 / 只调在手量 / 差额 0 跳过 / 幂等重放 / 无流水 40004 与在手 0 30002
  - 真机：`WO202612180002`（批次 `M22B-TEST-001`）先把领料成本清零 → 完工按 10 暂估入账（`MI20261218-002`）→ 补回 3.20 → 重估 `CA20261218-001` `10.0000 → 3.2000`、差额 `-6.8`、`COST_ADJ` 流水、台账 3.2000；再调 30001
  - 浏览器（`/tmp/pw/browser-m22b.cjs`）：11 断言全绿，零 pageerror 零 4xx


## M22-C-1 产成品成本分项合价 + 重估口径修正（无迁移，2026-12-18）

设计：MES 侧 `docs/labor-overhead-cost-design.md`。成本从「只有材料」扩成「材料 + 人工 + 制造费用」三项，同时把 M22-B 遗留的重估数量口径纠回来。

- **ERP 侧只做一件事：合价**。`StockWriteRequest` 加 `laborCostAmount` / `overheadCostAmount`，金额 = 材料 + 人工 + 费用（各自 null 当 0），三项皆空才回退「沿用结存成本」；`remark` 输出「工单成本归集 材料 X + 人工 Y + 费用 Z」，空项不出现。分项是谁算的、能不能算清，是 MES 的事，ERP 不做判断
- **重估数量口径修正（真机暴露的 bug）**：M22-B 按「整批在手量 ×（新单价 − 结存均价）」调金额，同一 `(物料,仓库,批次)` 叠多张入库单时会把别人的成本一起改 —— 真机实测重估一张 1 件的单，同批 20 件全被按该单目标价重算成 1664。改为：调整数量 = `min(本单入库量, 在手量)`、原单价取**本单流水**的 `|cost_amount| / quantity`、台账金额按差额加减、**均价按新金额 / 在手量重算**。`CostAdjustResult` 增 `stockAvgPrice`
- 分层不变：`InventoryService.adjustCost` 只碰台账与流水，`InvCostAdjustService` 只出单
- 验收（ERP `mvn clean package` **138 tests 全绿**，MES 214 tests 全绿）：
  - `OpenApiProductionCostTest` 6 例：三项齐全 / 只有人工 / 皆空回退 / 部分缺省当 0 相加 / 材料 pending 由 MES 侧拦（ERP 侧不判断）
  - `CostAdjustTest` 6 例，新增 `multiInboundSameBatchOnlyOwnQty`：同批 A 1@20 + B 2@10，重估 A 到 26 → 差额只 +6、整批 45.9999、均价 15.3333（断言按移动平均尾差写 `39.9999 / 45.9999`）
  - 真机：`WO202612180005`（材料 3.2 + 人工 60）入库 `MI20261218-006` 单价 `63.2000`、remark 含分项 → 费率 30→40 → 重估 `CA20261218-002` 目标 83.2、本单 1 件、`63.2 → 83.2`、差额 `+20`、台账 `235.8 → 315.8`、均价 `15.79`（另 19 件未受影响）
  - 浏览器（`/tmp/pw/browser-m22c1.cjs`）：13 断言全绿，零 pageerror 零 4xx
- 口径变更对调用方的影响：MES 在「材料未归集」时**不再单独传人工**（整单走默认价暂估），因为 ERP 会把缺失分项按 0 相加，`材料 0 + 人工 60` 等于把成品成本系统性打低

## M22-C-3 成本重估分项化（V34，2026-12-18）

设计：MES 侧 `docs/labor-overhead-cost-design.md` §4.3。M22-B 的重估接口只有一个 `materialCostAmount`（实为总额），单据上看不出这个数是怎么来的；本段把它改成「一个总额 + 三个明细」。

- **表（V34）**：`inv_cost_adjust` 新增 `target_amount`（目标总成本，新单价的分母）与 `material_cost_amount` / `labor_cost_amount` / `overhead_cost_amount` 三个明细列。**旧表没有可改名的金额列**（M22-B/C-1 只把总额写进 `remark`），所以历史数据用 `new_amount` 回填 `target_amount`——数量就是原入库数量，两者天然相等
- **接口**：`targetAmount` 与三个分项并存；`targetAmount` 不传时退回 `materialCostAmount`（兼容 M22-B 调用方），两者都不传报 10001；有分项时三项和与总额容差 0.01，超出拒绝（分项自己算错时按总额入账会让单据金额与明细自相矛盾）
- **`materialCostAmount` 的语义分裂**：M22-B 里它就是总额。只有调用方另外给了 `targetAmount` 或人工 / 费用，才把它当材料明细落库，否则留空——否则老调用方单据上会多一句「（材料 12.6）」这种把总额说成材料的假明细（首版就是这么写的，被回归用例抓到）
- **分项不参与计算**：差额仍是「（新单价 − 本单原入库单价）× min(本单入库量, 在手量)」，与 C-1 口径一致；分项只决定单据和备注长什么样
- 分层不变：`InventoryService.adjustCost` 只碰台账与流水，`InvCostAdjustService` 只出单；`adjustByWorkOrder` 改 5 参，旧 2 参重载委托
- 验收（ERP `mvn clean package` **142 tests 全绿**，MES 219 tests 全绿）：
  - `CostAdjustTest` 6 → 10 例：分项落库 + 备注构成 / 老调用方只传总额（分项留空、备注无括号）/ 三项和偏差 0.1 拒绝且不动账 / 总额与分项皆不传报 10001
  - 真机：直接调接口 `CA20261218-004`（133.2 = 3.2 + 80 + 50，差额 +34）；MES 手工重估链路 `CA20261218-005`（费率改 60 → 147.2 = 3.2 + 120 + 24，差额 +48，台账 439.0008 → 520.9995、均价 24.8095）
  - 浏览器（`/tmp/pw/browser-m22c3.cjs`）：10 断言全绿（详情「目标总成本 133.20」「成本构成 材料 3.20 + 人工 80.00 + 费用 50.00」、历史单分项显示 `-`），零 pageerror
- 踩坑：**写 `ALTER TABLE ... RENAME COLUMN` 前必须先 `\d` 看一眼真表**。V34 首版本想「把漂移的 `material_cost_amount` 改名」，实际这列从来不存在，迁移在测试库直接 `column does not exist`

## M21-C-1 成本差异凭证（V35，2026-12-18）

设计：`docs/cost-variance-voucher-design.md`。M22-B/C 只把差异调进存货，总账上没有对应的「差异去了哪」；本段给每张重估单补一张凭证，并把「货已经卖掉那部分的差异」从存货里摘出来。

- **一张 CA 单拆两段差额**：`Δs = diffAmount`（还在手，进 `1405 库存商品`）、`Δr = (新单价 − 旧单价) × 已出库数量`（货已卖出，进 `6401 主营业务成本`），对方科目统一 `5001 生产成本差异`（记反向净额）。全部在手时就是两行，部分已出库时三行
- **「已实现差异」不是追溯已出库成本**：历史出库流水与已结转成本一律不改，只把单价差本身记进当期 6401 —— 与 M22-B「不追溯已出库」的口径不冲突
- **表（V35）**：`fin_account` 插 `5001 生产成本差异`（`id=6`，EXPENSE，`WHERE NOT EXISTS` 兜重复）；`inv_cost_adjust` 加 `realized_qty` / `realized_diff_amount`
- **模块边界**：`common.spi.CostAdjustVoucherPort` + finance 实现 `CostAdjustVoucherPoster`，inventory 用 `ObjectProvider` 可选注入——不让 inventory 反向依赖 finance
- **幂等与失败**：靠 `FinanceService.post` 的 `(biz_type, biz_id)` 唯一；凭证与 CA 单同事务，记账失败整单回滚（宁可重估失败，不留「存货动了、总账没动」的单）；`SKIPPED` 或差额为 0 不出凭证
- 开放平台响应 / `inv_cost_adjust` / 前端详情同步带出 `realizedQty`、`realizedDiffAmount`；详情提示补「已实现差额 = 单价差 × 已出库数量，进主营业务成本，不改历史出库流水」
- 验收（ERP `mvn clean package` **147 tests 全绿**，MES 219 tests 不变）：
  - `CostAdjustTest` 10 → 15 例：全部在手两行（贷 1405 / 借 5001）/ 入 2 出 1 三行（贷 1405 3.7、贷 6401 3.7、借 5001 7.4）/ 调高时方向相反（借 1405 / 贷 5001）/ `SKIPPED` 不出凭证 / 同一 adjustId 重复 `post` 仍一张凭证
  - 真机：入 2@10 → 出库 1 件 → 重估 12.6 → `CA20261218-006`（`newPrice 6.3`、`realizedQty 1`、`realizedDiff -3.7`）+ 凭证 `PZ20261218-001`（借 5001 7.4 / 贷 1405 3.7 / 贷 6401 3.7）；台账 1 件 6.3、原 `MES_IN` 流水不动另记 `COST_ADJ -3.7`；同 key 重放 `idempotent=true` 凭证不增；`CA20261218-007` 目标一致 → `SKIPPED` 无凭证
  - 浏览器（`/tmp/pw/browser-m21c1.cjs`）：11 断言全绿
- 踩坑：**「已实现差额」的乘数是「原入库量 − 在手量」，不是出库流水数量**。中途做过退料/调拨时两者不等，用出库流水求和会把别的单据的移动算进来；`realizedQty = quantity − revaluedQty`（下限 0）是唯一稳妥口径

## M24-A 销售订单交期与待交销售行读接口（V36，2026-12-19）

**背景**：MES 侧要做销售订单驱动的 MRP 毛需求，需求源是「已审核销售订单里还没交完的行」，并且要按**交期**筛窗口。ERP 的 `sales_order` 从 V7 起就没有交期字段，开放平台也只有订单头的 `/sales/orders`。

**改动**
- `V36__sales_order_delivery_date.sql`：`sales_order_item.delivery_date`、`sales_order.delivery_date` + 注释 + 两个索引；历史回填行取 `order_date`、头取行最早（`UPDATE … FROM (SELECT MIN(delivery_date) …)`）。
- 实体/DTO：`SalesOrderItem.deliveryDate`、`SalesOrder.deliveryDate`；`SalesOrderRequest.Item.deliveryDate`。**头交期不放进请求 DTO**——它是行交期的冗余派生值，允许外部传就等于允许伪造。
- `SalesOrderService`：`saveItems` 时行交期缺省取 `head.getOrderDate()`（再兜 `LocalDate.now()`）；`create` / `update` 之后调私有 `earliestDelivery(orderId)` 回写头冗余。
- `OpenApiQueryService.openSalesItems(pageNum, pageSize, from, to)`：先查 `APPROVED` 订单 → `in` 查明细 → `apply("COALESCE(delivered_qty,0) < quantity")` → 手工分页（`MAX_PAGE_SIZE=200`）；物料/客户 `selectBatchIds` 批量回填。
- `OpenSalesItemView` + `OpenApiController` `GET /api/v1/open/v1/sales/open-items`（`SCOPE_sales:read`，`from`/`to` 用 `@DateTimeFormat(iso=DATE)`，`to<from` 抛 10001）。
- 前端：销售订单列表「交期」列、明细行交期选择器（`value-format="YYYY-MM-DD"`、占位「默认订单日期」）、详情明细列、CSV 列。

**口径**
- 行交期是**唯一真值**，头交期只做筛选冗余；任何改单都走 service 重算，不做「只 UPDATE 头」。
- 只回 `APPROVED` 且未交完的行：没审核的单还没承诺交期，交完的行不再产生需求。

**踩坑**
- jdbc 直接给 `DATE`/`NUMERIC` 列传字符串参数会报 `column "order_date" is of type date but expression is of type character varying`，测试夹具要么 `CAST(? AS DATE)`，要么用 `LocalDate`/`BigDecimal` 参数。
- 测试夹具不要用 `docNo.hashCode()` 造 id（可负、可碰撞），显式传 id。
- ERP 分页响应的 `total` 是字符串（`Long` 序列化），MES 客户端翻页只看 `records`。

**验收**：`mvn test` 154 tests / 28 类全绿（+7：`OpenApiSalesItemsTest` 4、`SalesOrderDeliveryDateTest` 3）；真机 V36 迁移成功、签名 GET 回 2 行且 `dateFallback=false`、API 建单审核后头交期自动落最早 12-22；MES MRP 毛需求结果与手算一致（`MAT-001 25`、`MES-E2E-001 10`、`MAT-002 35`），浏览器 27 断言全绿。

## M24-B MRP 净需求抵减（ERP 侧，无迁移，2026-12-19）

**背景**：M24-A 出的毛需求只看「要多少」，计划员下单前还得自己翻库存和采购在途。M24-B 在 MES 侧把供给抵减掉，ERP 这边只补一个**按物料聚合的库存读数**（原 `/inventory/stocks` 是分页明细，按仓按批一行，调用方自己汇总既慢又容易算错口径）。

**改动**
- `OpenStockSummaryView`：`materialId / quantity / qcQty / blockedQty`（可用量只算非限制，质检与冻结单独透出）。
- `OpenApiQueryService.stockSummary(List<Long> materialIds)`：`in` 一次查 `inv_stock` 后在 Java 内按物料聚合（跨仓跨批求和），入参去重、上限 50（超了抛 10001），`nz()` 兜 null；**只返回有台账行的物料**——没返回即结存 0，与「查询失败」区分。
- `OpenApiController GET /api/v1/open/v1/inventory/stock-summary`（`SCOPE_inventory:read`）。
- 修 `OpenApiQueryService.purchaseInTransit` 的 PR 汇总口径（M12-B 遗留，见踩坑）。

**口径**
- 不扣 `locked_qty`：与库存台账「可用量」同口径（锁定量是业务占用，不是物理不可用），两处口径必须一致，否则计划员看到的可用量与净需求对不上。
- 质检 / 冻结不进可用：货在库里但发不出去，按可用抵减会让净需求偏小、到了领料才发现不能用。

**踩坑**
- **在途的「未转单请购量」必须扣 `converted_qty`**：M12-F 后请购行可部分转单，`quantity` 是原申请量、`converted_qty` 是已变成 PO 的量。按 `quantity` 求和会把已转部分在 PR 与 PO 差额里各算一次——真机 `MAT-002` 在途报 364（实际 327），MES 净需求因此被低估 37。凡「申请量 → 在途」的汇总一律 `quantity − converted_qty`，剩余 ≤ 0 的行不计。
- **只回有台账行的物料**：调用方靠「没返回」判断结存 0；补 0 行会让 50 条上限被无台账物料吃掉，反而查不到真正有货的。

**验收**：`mvn test` 159 tests / 29 类全绿（+5：`OpenApiStockSummaryTest` 4、`PurchaseInTransitTest` 补 1 例部分转单）；真机签名 GET `stock-summary` 回 `MES-E2E-001 112 / MAT-001 264 / MAT-002 244`，与库表逐行对账一致；`in-transit` 修后 `MAT-002` 回 327（270 PO 未收 + 57 PR 未转）；MES 净需求逐行与手算一致（87 / 761 / 964），浏览器 21 断言全绿。


## M24-D 物料安全库存（V37）

**范围**
- `base_material.safety_stock DECIMAL(18,4) NOT NULL DEFAULT 0` + 列注释（`V37__material_safety_stock.sql`）。
- `BaseMaterial` 加 `safetyStock`（`BigDecimal`）；开放平台 `/open/v1/base/materials` 直接回实体，无需改 Controller / Service。
- 前端物料页三处：列表加「安全库存」列（0 显示 `—`）、表单加数字输入（精度 4、最小 0）、`emptyForm` 补默认 0。

**口径**
- 真值只在 ERP：安全库存是物料主数据，与 `lead_time_days`（M12-D）、`shelf_life_days`（M17）同构；MES 只落只读镜像，避免采购侧与 MES 各维护一套。
- `NOT NULL DEFAULT 0`：不给「空」留语义，调用方不必区分 null / 0；MRP 侧因此不需要 `safetyStockUnknown` 标志。
- 不复用 `remark`、不建独立表：它是物料属性，不是一张业务单据。

**踩坑**
- **改物料不能只改库**：MES 物料同步按 `erp_updated_time` 水位增量拉，直接 `UPDATE base_material` 不会前移水位，MES 永远拉不到。真机验收必须走业务接口（`PUT /base/materials/{id}`）让 `updated_time` 自动更新。
- **物料页没有 `GET /{id}`**：编辑用的是列表行对象，写接口直接 `PUT` 整个实体；新增字段后前端 `emptyForm` 不补默认值会提交 `undefined`，被 MyBatis-Plus 跳过、库里留 0——看起来正常但编辑框是空的。

**验收**：`MaterialSafetyStockTest` 2 例（接口默认 0 不为 null、设 50 后精度不丢）；真机 `PUT` 后 `base_material.safety_stock=50.0000`，MES 同步 `updated 1` → `md_material.safety_stock=50.0000`，MES 净需求 `MAT-001` 由 0 抬到 50（详见 `yichen-mes/docs/mrp-safety-stock-fence-design.md` §11.1）。


## M24-F 请购行需求到货日 + 采购在途按交期分档（V38）

**范围**
- `pur_requisition_item.delivery_date DATE`（可空，V38）；`PurchaseRequisitionItem` 加 `deliveryDate`，`PurchaseRequisitionRequest.Item` / 开放平台 `RequisitionWriteRequest.Line` 同步。
- 两个入口落交期：手工建单/改单（`saveItems`）、开放平台推送（`OpenApiRequisitionService`）；`createOrder` 转采购订单时按行继承到 `purchase_order_item.delivery_date`。
- 列表：`PurchaseRequisition` 加 `@TableField(exist=false) earliestDeliveryDate`，`page()` 新增 `deliveryFrom/deliveryTo/noDelivery` 三参与 `fillEarliestDelivery()`（一次 `in` 批量回填，不做 N+1），`detail()` 同样回填。
- 新接口 `GET /api/v1/open/v1/purchase/in-transit/dated?materialIds=`（`SCOPE_purchase:read`，上限 500 个日期桶），返回 `materialId / dueDate(可空) / purchaseOrderQty / requisitionQty / qty`。
- 与 `/purchase/in-transit` 共用私有 `loadInTransit` + `InTransitRaw`，只是出口不同：**`Σ dated.qty` 恒等于汇总值**。
- 前端：列表「需求到货」列（空显示「未定」）、区间筛选 + 「只看无交期」互斥开关、编辑弹窗明细日期列、详情头级「需求到货（最早）」+ 明细列、CSV 加列。
- 顺带：`Material.vue` 的 `formatter` 返回 `number|string` 与 `Column.formatter` 不兼容（tsc 报错），改 `String(v)`。

**口径**
- 头级 `earliestDeliveryDate` 只做展示/筛选冗余，真值在行（与 M12-D 采购订单交期同构）；改交期只走 service，由明细回填，不直接 UPDATE 头。
- 在途的「未转单请购量」仍是 `quantity − converted_qty`（M12-B 口径不变），分档只是在它之上再按 `delivery_date` 切桶。
- 只回有量的桶与物料：调用方靠「没返回」判断 0，补 0 桶会吃掉 500 上限。

**踩坑**
- **去重键必须跟着单据维度走**：请购单按「物料」去重，MES 按需求日拆行后同物料多行必然被拒（真机 `40001 同一物料不能重复出现多条明细`）。改成 `materialId@deliveryDate`，采购订单同款改「物料 + 交期」，销售订单不动。
- **JDBC 读 `DATE` 是 `java.sql.Date`**，与 `LocalDate` 比较恒不等，测试里要 `.toLocalDate()`。
- **测试 SQL 漏 `deleted = FALSE` 会读出已删明细**（改单是先删后插）：`rowDeliveryDate` 补上过滤 + `ORDER BY line_no`。
- **开放平台推 PR 建单已是 `SUBMITTED`**，测试里再调一次 `submit` 会报「不允许提交」，直接 `approve` 即可。
- **Docker VM 内部磁盘满会让测试全 ERROR**（58.4G / 0 可用，报错藏在 `Migration ... could not extend file`）：`docker builder prune -f` + `docker image prune -f` 回收后恢复。
- **并行会话会互删测试容器**：另一个 agent 也在执行「IT 后清 `org.testcontainers=true`」，双方同时跑测试必然 `Connection refused` + 每例 30s 超时。规避：单类跑、错开窗口。

**验收**：ERP 12 例（`PurchaseInTransitDatedTest` 6 + `RequisitionWriteDeliveryDateTest` 6）、MES 11 例（`MrpDatedInTransitTest`）全绿；真机 `PR20261219-003` 同物料两行 30@12-25 + 1500@12-28 → `PO20261219-001` 交期继承一致；MES `net-demand` 分档 `12-25 行 transit 30 / later 1500`、`12-24 行 transit 2761 / later 1530`；浏览器 19 断言全绿（MES 后续到货列 + ERP 需求到货列/无交期筛选/编辑弹窗/详情）。

---

## M24-G 采购提前期被 MES 消费（2026-12-20，ERP 零改动）

**范围**：MES MRP 新增「建议下单日 = 需求日 − 采购提前期」，数据源是本仓 `base_material.lead_time_days`（V24，「0 = 未维护」）。ERP **没有代码、迁移、测试改动**，靠开放物料接口（实体直出）自动透出该字段。

**验收时核对的点**
- `GET /api/v1/open/v1/base/materials` 返回体含 `leadTimeDays`（M24-D 起「加字段即自动透出」，本轮再次确认）；
- 改了提前期必须走 `PUT /base/materials/{id}` 前移 `updated_time`，MES 的增量同步才会拉走；直改库不会同步（M24-D 已记）；
- 真机把 MAT-002 设 7、MAT-FAR-001 设 15、MAT-LT-005 设 5、MAT-LT-000 留 0，MES `md_material.lead_time_days` 与之一致，MRP 三态（OVERDUE / SOON / 未维护「—」）符合预期。

**为什么不在 ERP 算**：提前期偏移要跟「净需求」结合（已满足的行不标红），而净需求在 MES。ERP 侧的采购订单逾期提醒（M12-D `delivery-alerts`）管的是「已下单是否晚到」，两件事不重叠。

---

## M25 预测与独立需求（2026-12-20，ERP 零改动）

**范围**：MES 给 MRP 加第二需求源（预测 `FC` / 独立需求 `IR`），并按「同物料、需求日 ± 冲销窗口（默认 7 天）」用销售订单实时冲销预测。ERP **没有代码、迁移、测试改动**。

**ERP 侧为什么不用动**
- 冲销的输入只有两样：ERP 已审核销售订单的待交行（既有 `GET /api/v1/open/v1/sales/open-items`，M24-A）与 MES 自己的 `mrp_demand`；预测是 MES 计划域数据，不进 ERP。
- 本轮**再次核对** `open-items` 契约：`SO20261220-003`（MAT-002 120 件 @12-23，已审核）被 MES 正确读走，冲销结果 `forecastConsumedQty=120 / forecastRemainingQty=30` 与手工逐单核对一致。
- 销售退单/改交期不需要 ERP 通知 MES：MES 每次算 MRP 都实时重算冲销，下一次请求自然反映新状态（这是「冲销不落库」的直接收益）。

**未来若对接 SAP PIR / 用友预测单**：接口位在 MES 侧 `mrp_demand.external_no`（V40 已留），ERP 这边不需要新增表——预测口径的主数据在计划系统，与 `base_material.lead_time_days`「ERP 持有、MES 消费」的方向相反。

**验收**：MES 19 例新增 + 74 例 M24 回归全绿；真机 3 条需求单 + 1 张 ERP 销售订单核对通过；浏览器 25 断言全绿（详见 `yichen-mes/docs/mrp-forecast-demand-design.md` §13）。

## M26 粗能力计划 RCCP（2026-12-20，ERP 零改动）

**范围**：MES 新增「粗能力」页，按工位类型把未来 N 天的工序工时折算成日负荷，找出会超载的资源组与日期。ERP **没有代码、迁移、测试改动**。

**ERP 侧为什么不用动**
- 粗能力的两类需求源都在 MES：MRP 净需求（MES 自己算的）与未结工单（MES 自己的 `wo_order`/`wo_operation_task`）。ERP 不持有工艺路线与工位，产能口径只能来自 MES 主数据。
- 与 ERP 的关联只是**间接的供给口径**：净需求抵减用到 ERP 的 `stock-summary`（M24-B）与 `in-transit` / `in-transit/dated`（M24-B/M24-F）。本轮真机复验了一条：M25 的净需求全部落单后，供给被「已计划」抵掉，净需求侧归 0、负荷整体转入「已落单未排程」，三页互斥成立。ERP 侧接口行为与 M24 一致，无需调整。
- 采购在途按交期的 `Σ dated.qty == summary.inTransitQty` 恒等式在这条链路上继续被依赖：粗能力的净需求若少算在途，负荷会虚高；本轮真机 `inTransitQty` 与分桶求和一致，未发现偏差。

**未来若对接 SAP RCCP / 用友粗能力**：口径是「工作中心 × 日期 × 负荷分钟 + 产能分钟」，MES 的 `RcpCell`（`stationType/date/loadMinutes/capacityMinutes/utilization/overloaded`）就是它的瘦端子集；对外走开放平台 REST + Outbox 即可，ERP 不加表。

**验收**：MES 单测 9 例 + 集成 11 例 + 真机 7 条 + 浏览器 21 断言（详见 `yichen-mes/docs/mrp-rough-cut-capacity-design.md` §12）；ERP 侧 174 例 `@Test` 未受影响。

## M27 交期承诺 ATP/CTP（2026-12-20，ERP 零改动）

**范围**：MES 新增「交期承诺」页（`/execution/atp-check`），回答「客户问 12-30 要 243 件，我到底哪天能交」。ERP **没有代码、迁移、测试改动**。

**ERP 侧为什么不用动**
- 三个输入全是既有读接口：`stock-summary`（M24-B，跨仓跨批的非限制可用量）、`in-transit/dated`（M24-F，按到货日分桶）、`sales/open-items`（M24-A，已审核未交完的销售行）。ATP 只是把它们按日期滚成一条余额曲线，没有新的取数口径。
- 本轮真机复验：`MAT-001` 现有 264、无交期在途 53、未结工单 1000/20/1030，MES 投影出 `12-22 +741`、`12-24 +1030`、`12-25 +20` 与 ERP 单据逐笔对得上；承诺 10 件落在今天、文案「现有 264 已可满足，承诺后最低余额 244」。
- `sales/open-items` 的 `itemId` 被用来做「排除本单」，说明这个字段已经从「展示用」变成契约一部分，后续改接口不能删。

**三条跨仓口径（写进 MES 的坑，也可回看）**
- **无日期在途必须出现在分桶里**：MES 把 `dueDate=null` 归「无日期供给」，只点名不参与承诺。若 ERP 侧哪天把 null 桶过滤掉（M24-F 当初就是特意 `nullsLast` 保留的），MES 会静默少算在途——真机 M24-B 已经因此少算过 2761。
- **安全库存不参与承诺**：`base_material.safety_stock` 在 MES 已是第三处消费（MRP 净需求、ATP 提示、页面展示），语义始终是「不参与运算的保底线」。
- **CTP 的产能基线只取 B 源**（MES 已落单未排程），与 MRP 净需求不叠加；ERP 这边不提供任何产能数据，也不需要。

**未来若对接 SAP `CO09` / Odoo `forecasted_quantity`**：对接口径是「物料 × 日期 × 可用量曲线」，MES 的 `AtpProjectionPoint(date/supply/demand/balance)` 就是它的子集；对外仍走开放平台 REST + Outbox，ERP 不加表。

**验收**：MES 单测 8 例 + 集成 18 例 + M26 回归 20 例 + 全量 435 例、真机 5 组（现有够 / CTP 产能 / 缺料不可行 / ATP_ONLY / 参数校验）、浏览器 31 断言全绿（详见 `yichen-mes/docs/atp-ctp-design.md` §12）；ERP 侧 174 例 `@Test` 未受影响。

## M28 销售承诺日回写（V39，2026-12-20）

**范围**：MES 算出的承诺日要能落回 ERP 销售订单行——`sales_order_item` 加 `promised_date`，新增开放平台写接口 `POST /api/v1/open/v1/sales/promises`（`SCOPE_sales:write`），销售订单列表/详情/CSV 展示承诺日。

**四条口径**
- **承诺日与客户要求日并存**：写承诺只改 `promised_date`，`delivery_date` 一律不动（真机核对：承诺 12-27 后要求日仍是 12-23）。改要求日是商务动作、承诺日是计划动作，混在一个字段里就再也说不清「客户要的」和「我们能给的」。
- **承诺日不参与 MRP 需求日**：否则承诺一次就把需求往后推一次，缺口被自己的承诺抹平，越算越松。
- **算不出日期时不写 `null`**：`promised_date IS NULL` 固定表示「还没承诺过」；撤回承诺不做（需要「谁在何时为什么撤回」的记录才说得清，留到做承诺历史时一起做）。
- **批量 ≤50 且全成功或全失败**：这是「一次页面操作」，不是跨系统对账批次；部分成功会让页面上的已承诺/未承诺统计与 ERP 不一致。

**写服务为什么这么写**
- 前置校验分两层：形状（非空/≤50/缺 itemId/缺日期/重复 itemId）→ 业务（明细不存在 `10004`、订单非 `APPROVED` `30002`、已交完 `30002`、承诺日早于今天 `10001`）。先查明细与订单**批量**取，不做 N+1。
- 落库只带 `id + version + promisedDate` 的 patch 走 `updateById`：**乐观锁兜并发**，更新 0 行报「已被他人修改」。带整实体更新会把页面上的旧 `delivery_date` 一起写回去。
- 幂等键由 MES 生成（`MES-PROMISE-<yyyyMMddHHmm>-<内容指纹 8 位>`），ERP 侧沿用既有 `OpenApiIdempotencySupport`，同键同内容回放首次结果。

**读侧容易漏的一处**
`open-items` 是**手写映射**（不是实体直出），加字段必须显式 `v.setPromisedDate(...)`；漏了就是「库里写了、接口不返回」，页面永远显示未承诺。

**同批修掉的两个小问题**
- `ALLOWED_SCOPES` 此前漏登记 `purchase:write`（MES 推请购单用的就是它），新建应用勾不到这个 scope。
- MES 侧把 `SalesOpenItemView.materialId` 填成了 `md_material.id`，真机表现为「有 264 件现货却全部窗口内给不出」——**MES 全域 materialId 就是 ERP 物料 id**（`erp_material_id`），详见 `yichen-mes/docs/sales-promise-writeback-design.md` §12.5。

**验收**：`SalesPromiseWriteTest` 13 例 + 既有 `OpenApiSalesItemsTest`/`SalesOrderDeliveryDateTest`/`SalesTraceabilityTest` 8 例全绿；真机写成功 / 同键回放 / 过去日期 10001 / 不存在行 10004 / `open-items` 读回 / 订单列表 `latestPromiseDate` 六项通过；ERP 浏览器回归 10/10。

## M29 销售承诺达成率与承诺日预警（V40，2026-12-20）

**范围**：M28 解决了「承诺下去」，本段回答「守住了没有」。新增两个只读接口 + 承诺履约页 `/sales/promises`，销售订单列表加承诺状态筛选与逾期标记。不建表、不落快照、MES 零改动。

**两个口径的分界**（这是整个设计的地基）
- **达成率看已结案**：已交付（`delivered_qty >= quantity`）且能查出最后一批 APPROVED 出库日的行，进分母；`按期 / (按期 + 逾期完成)`。
- **预警看未结案**：`delivered < quantity AND promised_date < today` 是承诺逾期；`promised_date` 落在 `[today, today+N]` 是临期（N 默认 3）。
- 同一行只落在其中一边，所以 `closedLines + openLines + noDeliveryDateLines = promisedLines`。

**必须记住的五条口径**
- **区间按承诺日归集，不按出库日**：12-30 承诺、1-5 才发，属 12 月的履约表现。按出库日统计会让「把承诺往后拖」直接把逾期甩到下个月。
- **实际交付日取 `sales_delivery.delivery_date`**，不用 `audit_time`：仓库 12-31 发货、1-2 补录审核，用审核时间会判成 1 月逾期、责任人换成录单的人。同一行分批出库取**最后一批**。
- **没有结案行时 `attainmentRate = null`，不是 0**：`0%` 的意思是「一单都没守住」，与「区间内无可评行」完全相反；前端显示「—」。
- **数据异常单列 `noDeliveryDateLines`**：已交付却查不到 APPROVED 出库单（历史数据/直改库残留）既不能当按期（达成率虚高），也不能进分母（除零）。
- **只算 `sales_order.status = 'APPROVED'`**：`CLOSED` 是主动放弃履行，塞进达成率会把「主动放弃」判成「违约」；`DRAFT/SUBMITTED` 的承诺还没对外生效。

**实现上的两个决定**
- **不做 join**：租户拦截器会给 join 的每张表拼 `tenant_id`，两张表都有该列 → 列名歧义。统一「单表条件取行 → 按 id 批量取关联表 → 内存归集」，`IN` 列表按 500 分片。
- **`lines` 分页在内存做**：未结案的承诺行天然是少数（逾期未发 / N 天内到期 / 还早），先按 SQL 收窄再过滤订单状态与关键字；`orders` 列表则相反，必须先算出订单 id 集合再 `IN`（分页要在库上做），**id 集合为空直接返回空页**，不能退化成不筛。

**踩到的坑**
- **前端默认区间会漏掉远期承诺**：默认「今天−23 ~ 今天+7」，12-29 的承诺行不在区间，达成率只算 1 行显示 0.0%——这是正确行为。浏览器回归特意加了「改到整月后变 50.0%」的断言，否则很容易把正确结果当 bug 改错。
- **雪花 id 走 JSON 是字符串**：真机验收脚本用 `r["orderItemId"] == 2134474715115380738` 比较永远 false，`total` 也是 `"0"` 而不是 `0`。断言统一 `str()` / `int()` 转换。
- **承诺日列宽 150 → 185**：红色日期 + 「逾期N天」标签在 150px 下换行，加宽后单行。

**验收**：`SalesPromiseAttainmentTest` 14 例 + 既有销售回归 23 例全绿；真机 19 项（造两条真实出库——逾期 5 天与按期，另改两条承诺日造逾期/临期）+ 浏览器 17 断言全绿；截图归档 `docs/images/m29-promise-attainment.png`、`m29-promise-orders.png`。设计见 `docs/promise-attainment-design.md`。

## M30 单据审批流（Flowable）—— 步骤 1、2、3（2026-12-20）

**为什么是 Flowable**：第一版设计是自研轻量审批链（4 张表），用户否决——「后面肯定要做的，不如现在就开始」。改成 Flowable 7.0.0 只做执行引擎，三条约束锁死范围：① `ACT_*`（含 `flw_*`）交引擎 `database-schema-update=true` 自管，是「表结构只走 Flyway」的唯一例外；② 仍只做线性步骤链，规则配在我们的表里，提交时动态生成极简 BPMN，用户不画图；③ **单据状态机不动**，审批在途仍是 `SUBMITTED`。设计见 `docs/approval-workflow-design.md`（v2）。

**步骤 1（`ec1e2cc`）日志降噪**：`log-impl: StdOutImpl → Slf4jImpl`、`async-executor-activate=false`、`org.flowable: WARN`。真机启动日志从几万行降到 97 行，`ACT_RU_JOB` 出现 0 次（引擎原本每 10 秒空转查一次）。**过程中踩到测试基类的坑**：Flowable 7 的 event registry 是独立引擎，8 张表前缀是 `flw_` 不是 `act_`，且用 Liquibase 建（changelog 表 `flw_ev_databasechangelog`）；基类按「非 `act_` 就 TRUNCATE」清表时把 changelog 清了却留下实体表，第二个 Spring 上下文重放 changeset 报 `relation "flw_event_deployment" already exists`，表现为 **32 个测试类集体 error**。排除规则扩成 `act_ / flw_ / databasechangelog` 三前缀，200 例全绿。

**步骤 2（`6ba5921`）V41 建表**：`sys_approval_rule` / `sys_approval_step` / `sys_approval_link` 三张 + 3 个唯一索引 + 4 个普通索引 + 权限 `sys:approval`(id=129，写前先查真库 `max(id)`=128) + 菜单（系统管理 sort 6）。
- **两个索引必须有技巧**：`uk_sys_approval_rule_scope` 用表达式 `COALESCE(max_amount, 999999999999.9999)`，否则 NULL 上限在唯一索引里「各自独立」，能插出多条同区间规则；`uk_sys_approval_link_running` 是**部分索引** `WHERE status='RUNNING' AND deleted=FALSE`，一单只能有一个在途流程（Flowable 只知道流程实例，不知道哪个业务单已在审批，先查后插并发必漏）。
- **实测纠正了文档的一处错误认知**：唯一索引只挡「索引键完全相同」，**挡不住区间重叠**——`[0,NULL)` 和 `[5000,NULL)` 都能插进去（`min_amount` 不同 → 键不同），而一笔 8000 元的单两条规则都会命中。重叠必须应用层判 `max(a.min, b.min) < min(a.max, b.max)`（NULL 当 +∞），索引只作并发兜底。

**步骤 3（本次）引擎核心**：`common.spi` 六个接口/常量 + `system` 两个 Port 实现 + `workflow` 模块 20 个文件（实体/Mapper/DTO/BpmnBuilder/CallbackRegistry/ApprovalSupport/RuleService/EngineImpl/两个 Controller），`ApprovalEngineTest` 17 例全绿，全量 **217/217**。
- **依赖方向是这套设计的骨架**：业务模块 → `workflow` → `common`，绝不反向。所以「单据类型 / 回调 / 角色 / 用户名」全部沉到 `common.spi`：业务模块实现 `ApprovalCallback`，`workflow` 通过 `ApprovalCallbackRegistry` 反查；角色与用户显示名由 `system` 实现 Port，`workflow` 不 import `system`。
- **流程定义 key = 步骤链签名**：`APR_<bizType>_<steps>_<FNV1a8>`。规则改了 key 就变，在途实例继续跑旧定义，不需要迁移已部署定义。
- **待办箱不 join**：`taskCandidateGroupIn(roleCodes).taskTenantId(tid).taskUnassigned()` 拿任务，再按 `processInstanceId in (...)` 批量查 link 内存合并——`ACT_RU_TASK` 与 `sys_approval_link` 都有 `tenant_id`，join 必歧义。
- **禁止自审是硬规则**：不是配置项。提交人自己在待办里看不到这张单，直接调接口也是 10003。

**两条测试期踩的坑（已写进 `AGENTS.md` 26/27/28）**
- **本机 Java 25 上 `@MockBean` 会连上下文一起弄挂**：`Mockito cannot mock this class … Could not modify all classes [class java.lang.Object, …]`，17 例全 error，外层只报「上下文加载失败」。改用 `@TestConfiguration` + 真实现记录类。
- **`sys_role` 不在租户忽略清单**（清单里只有 `sys_user_role`/`sys_role_permission`），`selectById` 会被拼 `tenant_id=?`。测试造角色必须写 `tenant_id=1`，写 0 会「角色存在但查不到」，表象是「第 N 步角色不存在」。
- **测试里不能用真机雪花 id**：Testcontainers 空库只有 V2 种子 + DataInitializer 的 admin，id 每次建库都不同，业务角色（WAREHOUSE 等）根本不存在。

**步骤 4（本次）8 类单据接入审批链**：PR / PO / 采购入库 / SO / 销售出库 / 盘点 / 调拨 / 状态转移共 8 类接进审批链（发票不接），3 个业务模块各一个 `ApprovalCallback`（`bizTypes()` 一次声明、`switch` 分发），M15 质量放行改调 `markApproved`。`ApprovalIntegrationTest` 14 例全绿（含角色删除引用校验一例）。
- **接入形状分两类，不能一刀切**：PR/PO/SO 有独立 `submit`，`submit` 只调 `engine.start` 不判断返回值——**没规则时引擎什么也不做，单据停在 `SUBMITTED`**，由有 `audit` 权限的人点「通过」时走 `findRunning == null` 分支落地（这就是接入前的老路径）；入库/出库/盘点/调拨/状态转移老链路只有 `DRAFT→APPROVED` 一跳，**首次点「审核」既可能是发起也可能是落地**，所以按「在途流程 → 状态 → `start` 返回值」三级分流，`start` 返回 true 才把单据置 `SUBMITTED`。
- **C3 口径在这次被改了**：设计文档 v1 写「无匹配规则 = 直接通过（自动 markApproved）」，一编译就发现会同时破坏 200 例既有断言（全是 `submit → SUBMITTED`）和语义（「提交」与「审核」不该由一个人一步完成）。改为「无规则 = 不起流程、停 `SUBMITTED` 等人审」，文档 C3/§6/§7.2/§11 一并订正。
- **回调接口随真实接入扩了两处**：`ApprovalCallback.bizTypes()`（一个模块一个回调类，否则要写 8 个几乎一样的类）、`onApproved/onRejected` 首参加 `bizType`（多类型必须能区分）。
- **金额口径各自取「最能代表这张单」的数**：盘点 `Σ|差异|×单价`（盘盈盘亏都算浮亏浮盈）、调拨 `Σ数量×单价`、状态转移恒 0（C17：只能命中无金额门槛的规则）、入库/出库明细合计。

**步骤 4 踩到的坑（已写进 `AGENTS.md` 29/30/31）**
- **「引擎 → 回调注册表 → 回调 → 业务 Service → 引擎」是天然构造环**：注册表构造注入 `List<ApprovalCallback>` 直接 `BeanCurrentlyInCreationException`，13 例全挂、报错链 7 层长。改 `ObjectProvider` + 懒解析（第一次 `require()` 才 `orderedStream()`，即审批到最后一步）。这类「扩展点注册表」默认就该懒解析。
- **测试假回调必须换只存在于测试的 bizType**：8 类真实回调都注册后，`ApprovalEngineTest` 再用 `PURCHASE_ORDER` 会「重复注册」启动失败；改 `TEST_APPROVAL` + 权限码 `unmapped:TEST_APPROVAL`（谁也拿不到 = 未知类型谁也审不了）。
- **`approve` 的适用范围按单据形状分两档**：PR/PO/SO 的 `markApproved` 只接受 `SUBMITTED`（造数必须先 `submit`）；入库/出库/盘点/调拨/状态转移额外接受 `DRAFT`。测试写成「对 DRAFT 单直接 approve」会得到「单据状态为 DRAFT，不允许流转到 APPROVED」，看着像状态机被改坏了。
- **出库/入库「首次点审核＝发起」，所以发起人不能同时是审批人**：同一账号先点审核再审批，被 C7 拦成 10003。
- **库存状态是 `inv_stock` 上的列不是状态字段**：`quantity` 非限制 / `qc_qty` 质检 / `blocked_qty` 冻结（对标 SAP MARD），没有 `stock_status` 列。造假数据要搬列；`qc_qty` 不参与可用量，所以「QC→非限制」放行前后 `quantity` 从 0 变 5 才算真放行。

**同批补齐：角色删除引用校验**：`SysRoleServiceImpl.deleteRole` 取代 controller 的裸 `removeById`，`ObjectProvider<ApprovalRoleUsagePort>` 可选注入（workflow 未装则放行），仍被规则当审批人时 `10001`。**停用规则也算引用**——停用随时会启用，启用后同样让单据提交失败。role 逻辑删除前先清 `sys_role_permission`。用例「角色仍被规则当审批人时删不掉；规则删掉后可以删」用**专用临时角色**：借本类共用的 `roleId` 会把它删掉，而 `@BeforeEach` 的按 code 幂等插入遇到「已逻辑删除的行」会跳过，后续用例的角色就悬空（已写进 `AGENTS.md` 踩坑 32）。

**真机接口冒烟（18080，admin + `test_approver`，21 项全过）**：真机已有两条 PO 规则（≥5 万两级 / ≥8 万三步），冒烟账号绑 ADMIN + WAREHOUSE 双角色满足「非提交人 + 当前步骤角色」。A 无规则 1 千元单：提交停 `SUBMITTED`、无 link、点通过直接 `APPROVED` 且落 `auditor_id`；B 6 万元单：`RUNNING 1/2` → 提交人自审 `10003` → 一审后仍 `SUBMITTED` 且 `currentStep=2` → 二审 `APPROVED`、两步记录带步骤名与审批人姓名；C 驳回：无意见 `10001`、有意见 `REJECTED` 且 `rejectReason` 可读；D 作废：`CLOSED` + 实例被删 + link `CANCELLED`；E 待办箱回到历史遗留的 `SUBMITTED` 单。**两处接口形状**（写前端按此）：`GET /purchase/orders/{id}` 是 `data.order` + `data.items`；`state` 的逐级明细字段是 `records`，动作值 `APPROVED`/`REJECTED`/`PENDING`/`CANCELLED`（不带 `ACTION_` 前缀）。

**步骤 5（本次）前端**：新增 `api/workflow.ts`、`views/system/ApprovalRule.vue`（规则页）、`views/workflow/Todo.vue`（待办箱）、`components/ApprovalTrace.vue`（单据详情审批记录）；侧栏加「待办审批」（不挂 permission）与「审批规则」（`sys:approval`），顶栏加待办 `el-badge` 红点（切页自动刷）；三个 `reject*` API 加 `comment` 参数，PO/PR/SO 的「驳回」改弹意见输入；8 个单据页详情抽屉统一挂 `ApprovalTrace`。
- **`ElMessageBox.prompt` 取消会 reject**：不 `.catch` 就是 unhandled rejection（浏览器回归判红）；更隐蔽的是**不能继续用 `doAction(fn, row, '已成功')` 包装**——取消后照样弹「已驳回」。弹框类动作要独立的 `handleXxx`，`if (!r) return`。
- **`ApprovalTrace` 用 `watch([bizType, bizId], { immediate: true })` 而不是 `onMounted`**：抽屉复用时会显示上一张单的记录；拉取失败静默（`state = null`），审批记录 500 不该让详情打不开。
- **「列表审批列」刻意不做**：状态列已经表达「已提交 = 待审」，台账 11 列再加一列会被 `fixed=right` 操作列盖住（既有踩坑「新增列表列要先算总宽」）。
- **浏览器回归点 `el-select` 要挑可见的下拉**：Element Plus 下拉挂 body 下 popper，页面同时存在多个 `.el-select-dropdown`，全局取第一项会点到别的字段（报「每一级都要选择审批角色」）。用 `getBoundingClientRect().height > 0` 过滤。

**浏览器回归（CDP + 系统 Edge headless，21 项全过、0 JS 错误）**：待办箱渲染与红点 → 规则页 2 条真机规则 + 详情步骤链 → 采购订单详情「审批记录」与作废单「已中断」→ admin 造 6 万单提交后进 `test_approver` 待办 → 通过弹意见后进第二级、单据记录出现「通过 + 待审批」→ 新建规则（换单据类型避开区间重叠）保存/删除 → 驳回空意见被拦。截图归档 `docs/images/m30-approval-{rules,todo,trace,reject}.png`。

**M30 收尾**：`ApprovalEngineTest` 17 + `ApprovalIntegrationTest` 14 = 31 例、全量 231/231 绿；真机接口 21 项 + 浏览器 21 项全过。**唯一留给下次**：MES 真机联调时顺带核对「MES 推送单不被 `MANUAL` 规则拦」（单测级已覆盖来源过滤）。

---

## M31 采购申请审批回执（2026-12-21）

**为什么做**：M12-A 已有「MES 现查 ERP 请购进度」（`GET /open/v1/purchase/requisitions/status` → `RequisitionProgressView`），所以「被驳回」本身看得见。真正缺的是三件：① **一个真缺陷**——MES `findSameSnapshotToday` 命中「今天同快照已推成功」就复用，而 ERP 在途只认 `SUBMITTED/APPROVED`，单被驳回后不在途 → 净需求回升到原值 → 快照与驳回前完全一致 → 必然复用。页面报「复用批次 RP-…」，ERP 里那张单是 `REJECTED`，等于什么都没重新买；② 驳回原因看不到；③ 审批走到第几步、按哪条规则看不到。

**ERP 侧（无迁移、无新接口）**
- `RequisitionProgressView` +5 字段：`approvalStatus` / `ruleName` / `currentStep` / `totalSteps` / `rejectReason`。
- `common.spi.ApprovalTracePort`（`trace(bizType, bizIds)` → `Map<Long, ApprovalTraceInfo>` + 常量 `NONE`）+ `ApprovalTraceInfo` record；`workflow` 侧 `ApprovalTracePortImpl`：先批量查 `sys_approval_link`（`orderByAsc(id)`、后写覆盖 = 取最新），再 `historyService.createHistoricProcessInstanceQuery().processInstanceIds(...)` 一次取 `DELETE_REASON_`，剥「驳回：」前缀；查历史异常只 WARN。
- `OpenApiQueryService` 用 `ObjectProvider<ApprovalTracePort>` 可选注入 + `applyApprovalTrace`：先把所有行 `approvalStatus=NONE`，端口缺失/异常直接 return（openapi 不能 500）。

**三条口径**
1. **审批状态与单据状态分两个字段**：无规则停 `SUBMITTED` 与「审批中」在单据状态上完全相同，只有 `approvalStatus` 能区分。
2. **`NONE` 不等于通过**：三种来源（从未起流程 / 流程被作废连带取消 / 审批模块未安装），消费方必须结合 `status` 判断。
3. **进度只取 `sys_approval_link` 快照**，不查 Flowable 任务表；驳回原因与 `ApprovalStateView.rejectReason` 同源，不在出口再加工。

**MES 侧（无迁移）**
- `ErpRequisitionProgress` +5 字段、`RequisitionProgress` record +5 参数、adapter 14 参映射。
- 复用修复：`ALIVE_ERP_STATUSES = {SUBMITTED, APPROVED, CONVERTED}`，`findSameSnapshotToday` 改返 `List`（`LIMIT 10`）→ 新增 `firstAliveInErp`（无 `erpBizNo` 视为存活；回查异常/查不到一律不复用并 log）。**回查失败保守不复用**：错复用 = 静默丢需求，多建单至少可作废。
- `Requirement.vue`「ERP 状态」列加三类提示（`REJECTED` 红「驳回原因」tooltip 含「点上方生成请购单」/ `RUNNING`「审批中 x/y」/ `NONE`+`SUBMITTED`「未走审批」）。

**测试**
- ERP：`ApprovalIntegrationTest` +3 例（无流程报 `NONE` / 驳回带原因 / 三步规则审一级后 `2/3`），单类 20 例绿；全量 **234/234 绿**（`/tmp/m31-erp-full2.log`）。
- MES：`RequirementPushTest` +3 例（驳回不复用 / 回查异常不减推送 / 审批中仍复用），13 例绿。
- **全量第一次跑出现 `ApprovalIntegrationTest` 7 error + `BatchOutboundTest` 10 error，全是 `An I/O error occurred while sending to the backend` / `Failed to obtain JDBC Connection`**——Docker 瞬时抖动（同一镜像、同一批类单独跑全绿），清掉 `label=org.testcontainers=true` 容器重跑即 234/234。**这类「整类集体连接错」不要先怀疑代码**。

**真机验收（18080 + 18081，真 jar，9 项）**：建 PR 规则（`PURCHASE_REQUISITION` / ALL / [0,∞) / 单级）→ MES 推 `RP20261221-001 → PR20261221-001` → ERP `RUNNING 1/1` + `ruleName` → MES 读到 `RUNNING 1/1` → ERP 驳回（「数量需复核，纸箱按 10 个再报」）→ MES 读到 `REJECTED` + 原因原文 → 再推生成 `RP20261221-002 → PR20261221-002`（`idempotent=false`）→ 历史已审批单 `NONE`（不误当通过）→ 第三次推因在途覆盖净需求报「无需生成」（正常）。浏览器回归 MES `/execution/requirements`：新单「待审批 + 审批中 1/1」、驳回单「已驳回 + 红字驳回原因」、历史行无审批提示；截图 `docs/images/`（MES 侧归档）。

## M32 会计期间关账（V42，2026-12-21）

**为什么做**：M21-C-3「期间结账」一直挂起，而在这之前财务最缺的一步是「这个月关掉了，别再往里写账」。没有它，成本重估回填原日期、冲销老凭证都能静默改动已出报表的月份，账一旦被改就再也说不清哪一版才是报表数。

**核心事实（决定了这个功能到底拦谁）**：业务单据（采购入库/销售出库/发票/核销）记账时都不传凭证日期，`FinanceService.post` 取 `LocalDate.now()`；能落到历史月份的只有两处——成本重估（`CostAdjustVoucherPoster` 回填原凭证日期）与 `voidVoucher` 冲销。**本系统没有手工记账 HTTP 接口**（`FinanceController` 只有查询/冲销）。所以关账的价值是「不许事后改已关月份」，不是「拦上月单据在今天审核」。页面顶部提示条把这句话原样写出来。

**口径**：`fin_period` 只记被关掉的月份，**无行 = 未关账**；不在 `fin_voucher` 加 `period` 列（双份真值）；准入只有 `post` / `voidVoucher` 两处；关账三条前置校验（非未来月份、期间内无借贷不平衡凭证、不重复关）；反关只允许最近一个已关期间 + 必填原因 + 只改状态不删行；权限 `fin:period` / `fin:period:close` / `fin:period:reopen`；新增错误码 `30004 会计期间已关账`。成本重估落已关期间在 poster 里换成专门文案（「差异请走当期成本调整」），**不自动改到当期**。

**测试**：`FinPeriodCloseTest` 7 例（关账拦记账 / 反关后可记、重复关与重复反关 30002、未来期间 30002 与非法格式 10001、只能反最近一个、已关期间冲销 30004、列表统计与关账状态、反关必填原因 10001）。ERP 全量 **241/241 绿**。

> **过程中的环境问题（不是代码问题）**：全量首跑 15 个类集体 `Connection to localhost:xxxxx refused` / `Failed to obtain JDBC Connection`——当时用户本机同时起着 `yichen-mall-*` 一整套微服务 + `probe-ai-mysql`，Docker 内存吃紧，Testcontainers 的 PG 被挤掉。清容器后按 5 类一批分 3 批重跑，15 类全绿，合并统计 241/241。**整类集体连接错先看 Docker 内存，别怀疑代码**（M31 也是这个模式）。

**真机验收（18080 真 jar，V42 自动迁移，10 项）**
| # | 动作 | 结果 |
|---|---|---|
| 1 | 登录 + `GET /finance/periods` | 12 行（近 12 个月并集），2026-12 有 39 张、借=贷=3813.77 |
| 2 | 关账 2026-11 | `CLOSED` |
| 3 | 重复关账 2026-11 | `30002` 期间已关账 |
| 4 | 关未来 2027-01 | `30002` 不能关闭未来期间 |
| 5 | 反关 2026-11 不填原因 | `10001` 反关账必须填写原因 |
| 6 | 反关填原因 | `OPEN` |
| 7 | psql 造一张 2026-11 凭证后关账，再冲销 | `30004` 期间已关账，不能记账或冲销 |
| 8 | 反关后同一张凭证冲销 | 成功（口径前后一致） |
| 9 | 关 2026-12 → 审核一张采购入库单 | `30004`；单据仍 `DRAFT`、`inv_transaction` 0 条（整单回滚，没有「加了库存没记账」） |
| 10 | 反关 2026-12 → 同一张入库单再审核 | 成功，`PZ20261221-001` 凭证日期 2026-12-21，期末 40 张、借=贷=63813.77 |

**浏览器回归**（Playwright + Edge，`/finance/periods`）：12 行、关账确认框带「N 张已记账凭证 + 借方合计」、关账后 tag 变「已关账」、反关 prompt 填原因后回「未关账」且原因落列、无 `pageerror` / `console.error`。**回归中发现一个显示问题**：反关后 `closed_time` 仍留着，列表「有值就显示」让未关账行看着像已关账——改成未关账时显示灰色「曾于 X 关账」。截图 `docs/images/m32-period-close.png`、`m32-period-closed.png`、`m32-period-reopened.png`。

**没做**：结转损益（已由 M33 单独交付，见下）、期初余额录入、业务单据 ↔ 凭证的缺口对账清单、13 期调整期、自动/定时关账。

## M33 期末结转损益（V43，2026-12-21）

**为什么做**：M32 关账之后，损益科目（6001/6401/5001）的余额一直挂在账上，且没有「本年利润」这个归宿。财务每期结账的最后一步就是把收入与成本结平、把净利滚进本年利润——没有它，「利润表」永远只能按发生额看，科目余额表里 6001 会越滚越大。

**侦察出的三个缺口**（都决定了实现形状）：① 真机 `fin_account` 只有 6 个科目，**没有 4103**，`category` 枚举也没有 `EQUITY`；② 利润表 `ArapService.profitReport` 直接按 6001 贷减借、6401 借减贷算，**它不认识「结转」这回事**；③ 系统没有期初余额概念（`subjectBalance` 是区间发生额表）。

**口径（五条，改任一条都会错账）**
1. **结转额取「截至期末累计余额」不取本期发生额**——没有期初余额体系，本期法遇到「11 月漏结转」就把残额永久留在损益科目上；累计法第一次跑就把历史结清，且每期都结转时两者等价。
2. **`PERIOD_CLOSING` 是唯一允许往已关账期间记账的 bizType**——结转本来就在关账之后做，不豁免永远结不了账。豁免只认这一个 bizType，且系统没有手工记账 HTTP 入口，外部构造不出。
3. **利润表必须排除结转凭证**（`ne(bizType, PERIOD_CLOSING)`）——不排除的话结转一次 6001 被借平、6401 被贷平，收入与成本同时归零。第 3 条有专门测试锁死。
4. **反结转 = 逻辑删除结转凭证 + 分录，不是置 VOID**——`uk_fin_voucher_biz` 是 `WHERE deleted = FALSE` 的部分索引，VOID 会占位，重新结转直接撞索引。
5. **利润表排除结转凭证、余额表包含**——两张报表口径刻意不同，余额表看的是真实凭证。

**实现**：V43 种 4103 本年利润（EQUITY）+ 权限 `fin:period:closing`(133)；`ProfitTransferService`（transfer / rollback / status，取余额时先按单表取凭证 id 再用 `IN` 分片 500 取分录，**不做 join**，与 M29 同一教训）；`FinanceService` 两处准入加豁免；`FinPeriodService` 补 `requireClosed` / `findByPeriod` 公开 / `list()` 回填结转状态；`FinPeriodController` 加两个接口；`ArapService.profitReport` 排除结转 + `yearProfit`；前端「结转损益」列 + 结转/反结转按钮 + 利润表 5 张卡（改 CSS grid）+ `EQUITY` 中文名。

**测试**：`ProfitTransferTest` 8 例（分录方向与平衡、4103 余额 = 净利、利润表不受污染、重复结转 30002 + 反结转后重结、未关账 30002、无损益 30002 且不落空凭证、只能反最近一个、结转不改变关账状态 + 反结转后余额复原）。ERP 全量 **249/249 绿**（241 + 8）。

> **过程中修正的两处**（都是测试先炸出来的）：① 反结转原本打算置 `VOID`，`duplicateTransferRejectedAndRollbackAllowsRetry` 的「新凭证号不同」断言直接失败——暴露了「VOID 占住部分唯一索引」和「逻辑删除让 `max(doc_no)` 回退导致重号」两个问题；② 第二个问题按 AGENTS.md 已记录的坑改成 `FinVoucherMapper.selectMaxDocNoIncludeDeleted`（自定义 `@Select` 含已删行），改完 PZ 号从 002→003→004→005→006 递增，审计上不再出现两个同名凭证。

**真机验收（18080 真 jar，V43 自动迁移，10 项）**
| # | 动作 | 结果 |
|---|---|---|
| 1 | V43 迁移 | `fin_account` 新增 `4103 本年利润 EQUITY`；`sys_permission` 新增 133 并绑 ADMIN |
| 2 | 结转前余额（截至 12-31） | 6001 贷 1560、6401 借 737.3713、5001 借 7.4 → 净利 815.2287 |
| 3 | 关账 2026-12 后 `POST /finance/periods/2026-12/closing` | 生成 `PZ20261221-002`，4 条分录，借=贷=1560 |
| 4 | 分录核对 | 借 6001 1560 / 贷 6401 737.3713 / 贷 5001 7.4 / 贷 4103 815.2287 |
| 5 | 余额表 | 4103 贷 815.2287；5001/6001/6401 全归零 |
| 6 | 利润表（12 月） | 收入 1560、成本 737.3713、毛利 822.6287、毛利率 52.73%、本年利润 815.2287——**没被结转污染** |
| 7 | 期间行 | 凭证 40→41、借方合计 63813.7713→65373.7713、结转 `POSTED PZ…-002` |
| 8 | 重复结转 / 未关账期间结转 | `30002`「已存在结转凭证 PZ…-002（已记账）」/ `30002`「请先关账再结转损益：2026-11」 |
| 9 | 反结转 | 状态回 `NONE`、凭证 41→40、借回 63813.7713、4103 从余额表消失、6001/6401/5001 余额复原 |
| 10 | 重新结转 | 新凭证 `PZ…-003`（不重号）、金额 1560、分录 4 条不变 |

**浏览器回归**（Playwright + Edge，0 `pageerror` / `console.error`，0 错误提示）：表头出现「结转损益」列 → 2026-12 显示「已结转 PZ…-004」→ 点「反结转」确认框写明会删哪张凭证 → 变橙色「未结转」、凭证数 40、操作列出现「结转」→ 点「结转」→ 变「已结转 PZ…-005」→ `/finance/profit` 5 张卡（本年利润 ¥815.23）→ `/finance/balance` 里 4103 行类别「所有者权益」、余额 ¥815.23。**过程中修掉两处 UI**：两个 alert 合并成一个（第二段作 description）；表格 10 列总宽超容器导致「备注 / 反关原因」被固定操作列遮挡，按 110/90/80/130/130/66/130/150/150/160 压到约 1200px 后不再遮挡。截图 `docs/images/m33-period-closed.png`、`m33-period-rolledback.png`、`m33-profit-report.png`。

**没做**：年末「本年利润 → 未分配利润」（要先有会计年度概念与 4104 科目）、期初余额录入 / 期初建账、费用类科目扩充（6601/6602 等，与结转解耦）、批量结转多期、结转前自动关账。

## M34 期初余额录入（V44，2026-12-21）

**为什么做**：M33 结转损益时反复用「截至期末累计余额」而不是本期发生额——根因是系统**没有期初余额概念**，`subjectBalance` 只是一张区间发生额表。真实企业上线时必然有「启用前一天的资产 / 负债 / 权益余额」，没有这个入口，账套余额永远从零起，报表没法对上资产负债表。

**方案：不建表，期初就是一张普通凭证**。`biz_type='OPENING'`、`biz_id=0`（`biz_id` 是 `NOT NULL`，用 0 当账套级哨兵）、`biz_no='期初-{period}'`；`uk_fin_voucher_biz (tenant_id,biz_type,biz_id) WHERE deleted=FALSE` 天然保证「一期账套只有一张期初」。期初日期由后端按「启用期间首日 − 1 天」算，前端只选 `yyyy-MM`、传不了日期，并拒绝未来月份。

**口径（六条）**
1. **只允许 ASSET / LIABILITY / EQUITY，禁 INCOME/EXPENSE**——会计上期初的损益类余额必然为 0（上一年已结转完），能录就是错账；顺带让利润表免于被污染（期初里不可能出现 6001/6401，`profitReport` 不需要再加排除条件）。
2. **重建 = 先逻辑删除旧凭证 + 旧分录，再 `post`**——不置 `VOID`，`uk_fin_voucher_biz` 是部分索引，VOID 会占位让重录撞索引（M33 同款坑）。顺序反过来就是 `DuplicateKeyException`。
3. **`OPENING` 进关账豁免白名单**——期初日期通常是上月末，那个月很可能已经关账。白名单写成常量集合 `PERIOD_CLOSED_EXEMPT = Set.of(PERIOD_CLOSING, OPENING)`，第三个例外出现时只改一处。
4. **余额表改标准三段式**：`openingBalance`（`voucher_date < from` 的累计）+ `debitTotal`/`creditTotal` + `balance`（**语义从「本期净额」变成「期末余额」**）；`from = null` 时期初一律 0；行集合扩成「期初有余额 **或** 本期有发生额」——只有期初没本期发生的科目必须在表里。
5. **一行只填一边、同科目不得重复、合计必须平衡**——都在 service 层先校验并给中文文案（`post` 也校验，但报的是「每条分录借方或贷方必须有且仅有一个正数」，用户看不懂是期初哪一行）。
6. **期初之后已有凭证时只提示不拦**——`laterVoucherCount` 回给前端，页面写「改期初会改变这些月份的余额起点，但不会改动任何已有凭证」。

**实现**：V44（`1001 库存现金`、`1002 银行存款` 两科目 + 权限 `fin:opening`(134) / `fin:opening:write`(135) + ADMIN 绑定）；`OpeningBalanceService`（view / save / selectableSubjects / openingDateOf / validateLines）；`FinanceService` 加 `BIZ_TYPE_OPENING`、`PERIOD_CLOSED_EXEMPT`、`IN_CHUNK`，`subjectBalance` 重写为三段式 + 私有 `accumulate(target, from, to)`（先取凭证 id 再按 500 分片 `IN` 取分录，不做 join）；`FinanceController` 三个接口；前端新增 `Opening.vue`（未录入 = 编辑器，已录入 = 摘要 + 只读表 + 「重建期初」）、`SubjectBalance.vue` 加期初列并把「余额」改名「期末余额」。

**测试**：`OpeningBalanceTest` 8 例（生成凭证与分录、借贷不等 30003 带差额、损益类 10001、行级三种 10001、重建后只剩 1 张有效、三段式 1000+200−50=1150、期初不污染利润表、已关账月份仍可录）。设计计划 10 条，其中「借双填 / 同科目重复 / 全 0」合并进 `lineLevelValidation` 一个方法，断言口径未减。ERP 全量 **257/257 绿（39 个测试类）**——249 + 8。

> **测试首跑的那 1 个失败是自己写错的断言**：`resaveRebuilds` 报 `expected: <1> but was: <2>`，先怀疑「旧分录没删干净」，查了 Mapper 计数（1 张凭证）、SQL 日志（两条 `UPDATE ... deleted=true` 都执行了）都对，最后发现是**第二次请求本来就是 2 行**，`assertEquals(1, second.getLineCount())` 应写 2。教训：失败先看断言本身是否写错，别急着改业务代码。

**全量测试的环境问题**：一次跑 257 例时在 `StockStatusTest` / `PurchaseInTransitDatedTest` 处 `SQLSTATE(08006)` / `Failed to obtain JDBC Connection`——本机 Docker VM 被 22 个容器占满 15.61GB、free pages 只剩 6156（≈24MB），Testcontainers 起不来。分 8 批（每批 ≤5 类，每批前清 `label=org.testcontainers=true`）跑完，全绿。这是 M32/M33 同一模式的第三次复现，**批量测试每批最多 5 类**已作为固定做法。

**真机验收（18080 真 jar，V44 自动迁移，8 项）**
| # | 动作 | 结果 |
|---|---|---|
| 1 | V44 迁移 | 日志 `Migrating ... to version "44 - opening balance"`；`fin_account` 9 行；`sys_permission` 135 行 |
| 2 | 初始态 `GET /finance/opening` | `exists=false`、`lineCount=0` |
| 3 | 录 1122 借 5000 / 2202 贷 5000 | `PZ20261221-007`、期初日 `2026-11-30`、`laterVoucherCount=41` |
| 4 | 覆盖重建 6000/6000 | 新凭证 `PZ…-008`；库里 2 行（旧 `deleted=t`）；有效分录净额 6000（不是 11000） |
| 5 | 演示态 3 行 28000 | `PZ…-009`、3 行、借贷合计 28000 |
| 6 | 6 条规则 | 未来期间 / 不平衡（带差额）/ 损益类 / 借双填 / 同科目重复 / 全 0，文案逐条正确 |
| 7 | 余额表（2026-12） | 1002 期初 20000 期末 20000；1122 期初 8000 + 借 1560 = 9560；2202 期初 28000 + 贷 61505.30 = 89505.30；4103 期末 815.23 |
| 8 | 利润表 | 收入 1560 / 成本 737.37 / 本年利润 815.23，与 M33 完全一致 |

**真机数据保留**：验收后未清理期初，真库保留 2026-12 启用的期初（1002 借 20000 / 1122 借 8000 / 2202 贷 28000）。资产负债表口径因此比 M33 记录时**资产与负债各多 28000**（90320.53 = 89505.3 + 815.23），恒等关系不变。页面上没有「清空期初」入口是有意的：期初只能被重建，不能被删成「不存在」。

**浏览器回归**（Playwright + Edge，0 `pageerror` / `console.error` / 0 错误提示）：期初页摘要 4 项 + 41 张凭证警示 + 3 行明细 → 点「重建期初」回填 3 行、合计条「借贷平衡，可以保存」、期初日期提示「2026-11-30（期间首日 - 1 天）」→ 取消回只读态 → `/finance/balance` 表头 7 列、三科目数值与验收表一致。**回归修掉两处**：① 侧边菜单没有「期初余额」——菜单是 `layout/Index.vue` 里硬编码的 `menus` 数组，不是从 `sys_permission` 生成，只加路由等于「能进但看不见」，已补菜单项并写进 AGENTS.md 坑；② 脚本首轮把余额表路由写成 `/finance/reports/subject-balance`（实际是 `/finance/balance`）导致空表。截图 `docs/images/m34-opening-saved.png`、`m34-opening-edit.png`、`m34-subject-balance.png`。

**没做**：期初库存数量 / 批次（走库存期初单，与财务期初解耦）、期初往来账龄明细、会计年度与年结、完整科目表体系（多级科目、辅助核算）、多账套 / 多币种、期初录入审批流、期初「清空」入口（只能重建）。

## M35-A 资产负债表（V45，2026-12-21）

**范围**：ERP 单侧，MES 零改动。`GET /api/v1/finance/reports/balance-sheet?date=`（权限复用 `fin:report`），两列（期末 / 年初）+ 11 行 + `unmapped[]` + 平衡校验。设计见 `docs/balance-sheet-design.md`。

**改动 13 个文件**：V45 迁移（补 `4001`/`4104` 两个权益科目）；后端新增 `BalanceSheetRow` / `BalanceSheetView` / `BalanceSheetService`，`FinanceController` 加一个接口（+11 行）；测试 `BalanceSheetTest` 8 例；前端 `api/finance.ts`（+39 行）、`BalanceSheet.vue`（新增）、`router/index.ts` +1 行、`layout/Index.vue` +1 行（菜单）；文档 + 2 张截图。

**三条实现口径**（决定它能不能长期用）：
1. **数据来源复用 `FinanceService.subjectBalance(null, asOf)`**，年初列再调一次取上一年 12-31 —— 不新建取数 SQL、不建 FSV 模板表、不落快照。期初/方向/不分片 join 的口径全部继承 M34，报表和余额表永远同源。
2. **合计行按「整类科目求和」而不是「明细行相加」**：明细相加会让「新增科目忘配行」变成静默少算，报表却仍然显示「平」。额外回 `unmapped[]`（有余额但没配行）在页面上当 warning 提示。
3. **未结转的损益并入「本年利润」行**：已结转时损益净额为 0 不重复、反结转后 4103 归 0 仍正确、部分结转也正确。

**测试**：`BalanceSheetTest` 8 例一次全绿（24.19s）——空账套结构完整全 0 / 期初+业务恒等式 / 未结转损益并入 / 结转后不重复（仍 1000 不是 2000）/ 年初列只含上年度 / 资产贷方余额显示负数 / 0 余额行仍返回 / VOID 不计入。全量口径升到 **40 个测试类 265 例**。

**真机验收（报表日 2026-12-31）**：`balanced=true`、`diff=0`、资产 90320.5287（货币资金 20000 / 应收 9560 / 存货 60760.5287）= 负债 89505.3 + 权益 815.2287、`unmapped=[]`、年初列全 0（账套 2026 启用）。另验 2026-11-30（期初日）= 资产 28000 / 负债 28000 / 权益 0，省略 `date` 取今天且与 12-31 同值。

**浏览器回归**（Playwright + Edge headless，`e2e/m35-check.mjs`）：两栏标题、平衡标签「借贷平衡」、期间提示、左 4 行右 7 行数字逐项对上接口、切日期到 11-30 → 资产合计 `¥ 28,000.00`、0 错误提示 / 0 console 错。截图 `docs/images/m35-balance-sheet.png`、`m35-balance-sheet-asof.png`。本次**没有**再犯 M34 那个「只加路由忘了加菜单」的错——菜单项和路由同批改。

**环境侧排障**：本轮开始时 Docker 内存仅剩 ≈24MB，根因不只是容器多——还挂着两个**孤儿 surefire JVM**（`pid 22297`、`78238`，父进程 1，都是本项目的 `surefirebooter`）。`kill -9` 后 free pages 从 6156 回到 344661（≈1.4GB）。**以后跑批量测试前先 `ps aux | grep "[s]urefire"`**，之前 M32/M33/M34 那些「环境问题」有相当部分来自这里。

**没做**：FSV 报表模板配置化、现金流量表、所有者权益变动表、任意两期对比、应收/应付贷方余额重分类、外币折算、合并报表、报表导出 Excel/CSV、报表快照落库。**下一步建议 M35-B（会计年度 + 年末「本年利润 → 未分配利润」）**，但需要先有会计年度概念，用户尚未确认开工。

## M35-B 年度结转（V46，2026-12-21）

**范围**：ERP 单侧，MES 零改动。`GET /api/v1/finance/years`（`fin:period`）+ `POST /finance/years/{year}/closing`、`/closing/rollback`（`fin:period:year`，V46 权限 id=136）。把 4103 本年利润在年末结平到 4104 未分配利润。设计见 `docs/year-closing-design.md`。

**改动 12 个文件**：V46 权限迁移；后端新增 `YearClosingView` / `YearClosingService` / `FinYearController`，改 `FinanceService`（`BIZ_TYPE_YEAR_CLOSING` 进豁免集合）、`FinVoucherMapper`（`selectVoucherYears` / `countYearClosing`）、`FinPeriodService`（`reopen` 守卫）、`ProfitTransferService`（`rollback` 守卫）；测试 `YearClosingTest` 10 例；前端 `api/finance.ts`（+3 方法）、`Period.vue`（年度区块）；文档 + 2 张截图。**不新增页面**——挂在既有 `/finance/periods` 顶部，所以没动路由与菜单。

**四条实现口径**：
1. **不建会计年度表**：年度 = 自然年，从 `voucher_date` 现算，年度末恒等于 `{year}-12-31`（与 M32「期间不落列」同构）。年结状态就是一张凭证：`biz_type='YEAR_CLOSING'`、`biz_id={year}`、`biz_no='年结-{year}'`，`uk_fin_voucher_biz` 保证一年一张。
2. **结转额取 4103 在该年度末的时点余额**（不是当前余额），跨年按序补做也正确；代价是**必须禁逆序**——先结 2027 再补 2026 会让 4103 变借方，所以加前置 4「`{year}` 必须晚于所有已年结年度」。
3. **三道逆向守卫是本次唯一改动既有行为的地方**：反年结要求「12 月仍已关账 + 无更晚已年结年度」；`ProfitTransferService.rollback` 与 `FinPeriodService.reopen` 各加「该年度未年结」。三处都直查 `voucherMapper.countYearClosing(year)`，**不让 `YearClosingService` 与它们互相注入**（构造环，AGENTS.md 坑 29）。
4. **`YEAR_CLOSING` 进 `PERIOD_CLOSED_EXEMPT`**（与 `OPENING` / `PERIOD_CLOSING` 并列），否则年结凭证落 12-31 撞已关账的 12 月直接 `30004`。

**测试**：`YearClosingTest` **10 例全绿（35.37s）**。首跑 8/10，两例失败均为**测试自身断言**：零利润时 4103 无分录、反年结后 4104 无分录，`balance()` 抛「科目余额表缺少」——`subjectBalance` 只回「有发生额或期初」的科目。改 `balance()` 缺失返 `ZERO` 后全绿。回归 M32/M33/M34/M35-A 四类 **31 例全绿**。全量口径升到 **41 个测试类 275 例**。

**真机验收（11 项全过）**：年度列表（2026 `closable=true` `yearProfit=815.2287`；2025/2024 原因「请先关闭 20XX-12」）→ 年结生成 `PZ20261221-010`（借 4103 / 贷 4104 各 815.2287）→ 年结后 12-31 资产负债表本年利润 0、未分配利润 815.2287、合计 90320.5287 不变、`balanced=true` → 重复年结 `30002` 带凭证号 → 反关账被挡「请先反年结 2026」→ 反结转被挡 → 反年结后 4103 恢复 815.2287 / 4104 归 0 → 重新年结得 `PZ20261221-011`（库里 `-010 deleted=t`、`-011 deleted=f`，**未重号**）→ 补做 2024 被前置 1 挡 → 未来年度 2030 → `10001`。**真机终态保留「2026 已年结」**。

**浏览器回归**（`e2e/m35b-check.mjs`，7 项全过）：区块标题「年度结转」+ 3 张年度卡；2026 `已年结` / `¥ 815.23` / `PZ20261221-011` / 两圆点均亮 / 只有「反年结」；2025、2024 `未就绪` / 圆点均灭 / 「年结」按钮禁用 / 灰字原因正确；月度表格 12 行 11 列仍在；侧边菜单「会计期间」仍在；0 错误提示 / 0 console 错。截图 `docs/images/m35b-year-closing.png`、`m35b-balance-sheet-after.png`。

**一条已知现象（不是缺陷）**：年结凭证日期是 `{year}-12-31`，在 12-31 之前查「当天」的资产负债表**看不到年结效果**（仍显示本年利润 815.23、未分配利润 0），把报表日改成 2026-12-31 才显示 0 / 815.23。与 M33 期间末结转凭证同性质——未来日期的凭证不会出现在更早的报表日上。真实场景年结通常在次年 1 月做，不存在此困惑。

**刻意不做**：校验「该年度是否已过完」（前置 1「12 月已关账」已表达「这一年的账定了」，且 M32 允许关当月；系统不替用户判断日历，三道守卫保证能退回来）。

**没做**：自定义会计年度（4 月制）、年中/多次年结、未分配利润再分配（提取盈余公积 `4104 → 4105`、股利分配）、年结审批流、年结自动生成下年期初快照、年度报表（年度利润表汇总 / 多年对比）、年结与 `deploy.sh` / 开放平台联动。**下一步建议**：现金流量表、应收应付账龄表，或「利润分配」单据（4104 → 4105 提取盈余公积）。

## M36 现金流量表（V47，2026-12-21）

**范围**：ERP 单侧，MES 零改动。`GET /api/v1/finance/reports/cash-flow?from=&to=`（权限复用 `fin:report`），直接法三节 + 净增加额 + 期初期末现金 + 平衡校验。设计见 `docs/cash-flow-design.md`。

**改动 9 个文件**：V47 迁移（`fin_account` 加 `is_cash` / `cash_flow_category` / `cash_flow_item` + 11 个科目归类预置）；后端 `FinAccount` 加 3 字段、新增 `CashFlowRow` / `CashFlowSection` / `CashFlowView` / `CashFlowService`、`FinanceController` 加一个接口；测试 `CashFlowTest` 10 例；前端 `CashFlow.vue` + `api/finance.ts`（3 个 interface）+ 路由 + 菜单；文档 + 2 张截图。**不建表**——现金科目与现金流项目都是科目属性。

**五条实现口径**：
1. **现金流 = 含现金科目的凭证按「对方科目」归类**：`cashNet = Σ借 − Σ贷 over 现金分录`，为 0 整张跳过（账户内部划转不是现金流）。
2. **一笔现金流按非现金分录金额占比拆项目**，最后一行补差消除舍入——多借多贷时无法「逐行配对」，占比分摊是唯一有会计解释的做法。
3. **归类挂非现金科目**，没配的进 `unmapped[]` 但金额仍计入净增加额（不能静默丢，M35-A 同款教训）。
4. **`OPENING` 期初凭证不是现金流，但它的现金要算进期初**：期初现金 = `voucher_date < from` 的现金余额 + 日期落在区间内的 OPENING 现金净额。只按日期会让「区间覆盖期初日」时把期初算成流入；只特判类型会让期初丢失。
5. **恒等式自证**：三节净额 + unmapped == 期末 − 期初，不平照实返回 `diff`。

**测试**：`CashFlowTest` **10 例一次全绿（22.54s）**——空账套 / 经营流入 / 经营流出 / 无现金凭证忽略 / 账户划转忽略 / OPENING 边界（含「区间覆盖期初日」）/ 多行分摊合并 / 未归类进 unmapped / 投资筹资分节 / 参数校验。回归 M32+33+34+35-A+35-B 五类 **41 例全绿**。全量口径升到 **42 个测试类 285 例**。

**真机验收（8 项全过）**：V47 迁移成功、11 个科目归类逐行对上；12 月报表三节 0 / 期初 20000 / 期末 20000 / `balanced=true`；**11 月报表（区间覆盖期初日 11-30）期初仍 20000、流量仍 0**——C4 边界正确；不传 `from` 与日期格式错都回 `10001`（修前是 `10005 系统内部错误`）；`from > to` 回「起始日不能晚于截止日」。

**浏览器回归**（`e2e/m36-check.mjs`）：侧边菜单「现金流量表」存在且高亮；本月 / 11 月 / 本年三个区间都是「三节 + 本期无发生 + 净增加额 — + 期初期末 ¥ 20,000.00 + 口径自洽」；0 错误提示 / 0 console 错。截图 `docs/images/m36-cash-flow.png`、`m36-cash-flow-nov.png`。

**顺带修的框架 bug**：`GlobalExceptionHandler` 补 `MissingServletRequestParameterException` / `MethodArgumentTypeMismatchException` → `10001`。原先缺必填参数直接落到通用 `Exception` 分支变成 10005，调用方会以为服务端崩了。

**交付时发现的既有缺口（重要）**：`ArapService.settle()` **不生成凭证**——真机 15 条核销记录对应 0 张核销凭证，凭证里的 `1122` / `2202` 一分没动。后果：① 现金流量表三节恒为 0（没有现金流数据源）；② **资产负债表 / 利润表的应收应付是虚高的**（「已收款的应收」仍挂在账上）。这不是 M36 引入的，是一直存在。没在本轮一起补是因为 `settle` 记账要决定「核销日期→凭证日期、method→1001/1002/其他、一张核销单一张凭证的 bizType 与幂等键、核销作废如何冲销」四件事，属于独立组件。**建议 M37 = 收付款记账，优先于其他财务功能**。

**没做**：间接法（净利润调节表）、凭证级现金流项目覆盖（`fin_voucher_line.cash_flow_item` 预留位）、科目档案管理页、上期/去年同期对比列、汇率变动影响、现金流量表导出 Excel/CSV、快照落库、`fin_cash_flow_item` 项目主数据表。

## M37 收付款记账（无迁移，2026-12-21）

**范围**：ERP 单侧，MES 零改动。`ArapService.settle()` 核销时同一事务内生成凭证。设计见 `docs/settlement-voucher-design.md`。

**解决的问题**：M36 交付时发现真机 15 条核销对应 0 张凭证——`settle()` 只改 `settled_amount` + 插流水，不 `post`。后果是资产负债表 `1122`/`2202` 虚高、现金流量表三节恒为 0，而且**静默**（页面看着收款成功）。M37 把它补上。

**改动 9 个文件，无迁移**：`ArapService`（记账 + 补账 + 回填凭证号）、`FinSettlement`（+2 展示字段）、`BackfillResult`（新增 DTO）、`ArapController`（+补账接口）、`SettlementVoucherTest`（10 例）、`api/finance.ts`、`Receivable.vue`、`Payable.vue`、文档 + 3 张截图。**不写 V48**：`fin_settlement` 列齐了、`1001`/`1002` V44 已补、`is_cash` 与现金流归类 V47 已配、`post` 自带幂等与平衡校验。

**七条口径**：
1. **记账失败 = 整笔回滚**——含核销日期落在已关账期间（`30004`），`settled_amount` 不变、流水不留行。允许「核销成功但没记账」正是账实不符的成因。
2. 收款 借 `1001`/`1002` 贷 `1122`；付款 借 `2202` 贷 `1001`/`1002`。
3. `method` 映射：`CASH`→`1001`、`BANK`→`1002`、**`OTHER`→`1002`（暂时按银行存款，票据/第三方支付要先有 1121/1012 科目与结算方式主数据）**、非法值 `10001`。
4. `bizType` 分 `RECEIPT` / `PAYMENT`，`bizId = fin_settlement.id`，靠 `uk_fin_voucher_biz` + `post` 的 bizId 幂等保证「一张核销单一张凭证」。
5. **历史补账是独立接口** `POST /finance/settlements/backfill`，逐个提交、单条失败不影响其余，已关账期间单独计数跳过；凭证日期取**原核销日期**不是今天。
6. **不自动反关账**——反关账是财务决策。
7. 报表零改动，三张报表自动出数。

**测试**：`SettlementVoucherTest` **10 例一次全绿（38.94s）**。回归 `FinPeriodClose` 7 + `ProfitTransfer` 8 + `BalanceSheet` 8 + `YearClosing` 10 + `OpeningBalance` 8 + `CashFlow` 10 = **51 例全绿**。全量升到 **43 个测试类 295 例**。

**一次环境故障（非代码）**：首轮批量跑 5 类时三类的 26 例报 `FATAL: terminating connection due to unexpected postmaster exit`——测试容器 PG 被 OOM 杀（本机同跑三套栈）。清理残容器后单类串行重跑全过。

**真机验收（12 项全过）**：反年结 → 反结转 → 反关账（顺带验 M35-B 三道守卫）→ 补账 **15/15** → 再补 **0/15**（幂等）→ `RECEIPT` 5 张 250 / `PAYMENT` 10 张 157.5 → `1002` 20000→**20092.5**、`1122` 9560→**9310**、`2202` -89505.3→**-89347.8**（与预算值逐分对上）→ 资产负债表 **90163.0287 = 89347.8 + 815.2287**、`diff=0` → 现金流量表 销售收现 **250** / 购货付现 **-157.5** / 净增 **92.5** / 期初 20000 → 期末 **20092.5** → 核销记录带凭证号 `PZ20261221-014` → **关账后核销 `30004` 且 settled 仍 0、状态仍 OPEN、凭证仍 5 张（回滚成立）** → 重新关账/结转/年结恢复终态并复核。

**浏览器回归**（`e2e/m37-check.mjs`）：应收/应付页「历史补账」按钮存在；核销记录抽屉列新增「凭证号」且显示 `PZ20261221-026`、无「未记账」标签；核销弹窗有「核销日期决定凭证日期；落在已关账期间会被拒绝…」提示、方式三项；现金流量表 12 月显示 250 / -157.50 / 净增 92.50 / 期初期末 20,000 → 20,092.50；0 错误。截图 `docs/images/m37-settlement-history.png`、`m37-cashflow.png`、`m37-settle-dialog.png`。

**没做**：核销作废/红冲（要牵出「作废核销 → 冲销凭证 → 恢复 settled_amount」整套状态机，独立组件）、结算方式主数据（1121 应收票据 / 1012 其他货币资金）、多币种与汇兑损益、收付款单独立单据、银行对账、预收预付冲抵、把核销接入审批流。

## M38 往来账期与到期日（V48，2026-12-21）

**起因是一次自我纠偏**：M37 收尾后我建议「下一步做应收应付账龄表」，动手前核查发现**账龄表早已存在**（`AnalysisService.aging` + `GET /api/v1/reports/aging` + `Analysis.vue` 的页签，真机已有数据）。如实纠正后重新定位问题：**四档逾期恒为 0、所有金额落「未到期」**。根因是 `SalesDeliveryService:340` 与 `PurchaseReceiveService:327` 各写死一处 `plusDays(30)`——所有单据都当 30 天账期。于是 M38 重定义为「往来账期与到期日」。

**改动 16 个文件 + 1 张截图 + 1 个回归脚本**：`V48__payment_term.sql`（新增，4 列 + `COMMENT ON COLUMN`）、`BaseCustomer` / `BaseSupplier`（+`creditDays`）、两个 Controller（+`validateCreditDays`）、`SalesOrder` / `PurchaseOrder` / 两个 Request（+`paymentDays`）、`SalesOrderService` / `PurchaseOrderService`（透传 + 校验 + 显式 `set` null）、`SalesDeliveryService` / `PurchaseReceiveService`（注入 `customerMapper` / `supplierMapper` + 私有 `paymentTermDays`）、`PaymentTermTest`（新增 9 例）、`api/sales.ts` / `api/purchase.ts` / `Customer.vue` / `Supplier.vue` / `SalesOrder.vue` / `PurchaseOrder.vue` / `Analysis.vue`、`e2e/m38-check.mjs`、`docs/images/m38-aging.png`。

**七条口径**：
1. **不建付款条件表**——账期就是一个整数天数。SAP `T052` 的分期与 2-10 net 30 折扣对中小企业无价值（将来对接映射 `T052-ZTAG1`）。
2. 往来方 `credit_days` 用 `INT NOT NULL DEFAULT 30`，**迁移后不做任何操作、行为与改造前完全一致**（改造前写死就是 30）。
3. 单据 `payment_days` **可空**：NULL = 跟随往来方账期（客户改账期这张单跟着变）、`30` = 钉死、`0` = 现结。
4. **到期日在应收/应付生成时定格写 `due_date` 快照**，不在账龄查询时实时算——客户改账期不该改写已发出的对账单。历史 18 张应收 + 24 张应付一律不重算。
5. 优先级 `订单.paymentDays` → `往来方.creditDays` → 30，任一层查不到都不抛异常（软删的客户退 30）。
6. **账期解析放 sales / purchase，不进 finance**——finance 只依赖 common+framework，拿不到 `base_customer`；`ArapService` / `ArapCreateRequest` 零改动。
7. **账龄表后端代码零改动**（`aging` 本来就按 `due_date` 分档），只改前端说明文案。

**测试**：`PaymentTermTest` **9 例一次全绿（42.91s）**。关联回归 6 类 33 例全绿（`SalesTraceabilityTest` 1 / `InvoiceVerificationTest` 4 / `PurchaseInTransitTest` 3 / `PurchaseInTransitDatedTest` 6 / `SettlementVoucherTest` 10 + `PaymentTermTest` 9）。全量升到 **44 个测试类 304 例**。

**两次环境故障（都不是代码）**：
- 第一轮 8/1：`missingCustomerFallsBackToThirty` 报「只有草稿状态的出库单才能审核」——`newDelivery(...)` 内部已 `approve`，我又调了一次，删重复调用即修好。
- 第二轮 6/9 全 error 报 `could not extend file "base/16384/..."`——**Docker 虚拟磁盘满**（宿主还有 337GB）。`docker ps -aq --filter "label=org.testcontainers=true" | xargs -r docker rm -f` 删 2 个 + `docker builder prune -f` 回收 13.48GB 后全绿。
- 回归阶段 `PurchaseInTransitTest` 3 例 / `SettlementVoucherTest` 10 例报 `An I/O error occurred while sending to the backend` / `SQL State 08006`，栈顶装成 `Failed to load ApplicationContext` → `flywayInitializer`（**极易误判成迁移脚本坏了**），实为容器中途被 OOM 杀。单类串行重跑全过。

**真机验收（8 项关键链路 + 两侧账龄）**：Flyway v47→**v48**。为不动「2026 已年结 + 12 月已关账结转」的终态，单据日期刻意落在 2026-09（`OPEN`）。
- `CUST-001` 账期 30→**60**；传 400 返回 `{"code":10001,"message":"账期天数必须在 0~365 之间"}` 且库里仍是 60。
- 销售订单 A（不覆盖）→ 出库 2026-09-01 → 应收 `due 2026-10-31`（+60）；订单 B（`paymentDays=45`）→ `due 2026-10-16`（+45）。
- `SUP-001` 账期 30→**90**；采购订单 C（不覆盖）→ 入库 2026-09-01 → 应付 `due 2026-11-30`（+90）；订单 D（`paymentDays=20`）→ `due 2026-09-21`（+20）。
- **账龄表第一次出真数**：应收 `total 1610 / notDue 1110 / d31To60 300 / d61To90 200`；华东贸易一行「合计 550 / 未到期 50 / 31-60 **300** / 61-90 **200**」。应付 `total 62215.3 / notDue 61715.3 / d1To30 200 / over90 300`；鑫达五金厂「1-30 **200** / 90 天以上 **300**」。改造前这些数全部落在「未到期」。

**浏览器回归**（`e2e/m38-check.mjs`，18 项全 OK）：客户/供应商列表有「账期(天)」列且显示 60 / 90；客户表单回填 60；销售订单表单有账期输入 + 「出库日 + 客户账期 天，出库审核时写入应收」；placeholder `留空用客户账期，0=现结`；采购订单同构；应收账龄 31-60 有 300、61-90 有 200；应付账龄 1-30 有 200、90 天以上有 300；账龄说明改成账期口径；0 `.el-message--error` / 0 `pageerror`。截图 `docs/images/m38-aging.png`。

**回归中发现并修掉的一个显示缺陷**：首轮「客户表单账期回填」判 FAIL，实值是 `60.00`——`BaseList.vue` 的 `el-input-number` 默认 `:precision="f.precision ?? 2"`。已给四处输入统一加整数精度（`Customer.vue` / `Supplier.vue` 的 `formFields` 加 `precision: 0`，`SalesOrder.vue` / `PurchaseOrder.vue` 加 `:precision="0"`），改后 `vue-tsc --noEmit` 0 错误、回归重跑全 OK。**通用教训：任何「天数 / 件数 / 次数」类整数字段都要显式 `precision: 0`。**

**没做**：付款条件主数据表（`T052` 式分期与折扣）、预付款/预付冲抵应收、到期日的人工单据级调整、信用额度超限拦截下单、历史 `due_date` 重算、账龄分档细化到 91-180 / 180+。

---

## M39 固定资产（资产卡片 + 月度折旧 + 报废处置，V49）

**背景**：M37/M38 把「钱怎么进出」和「何时到期」补齐后，账上缺一块——**买设备只能记成费用或库存商品**。用友/金蝶小企业版标配固定资产模块，SAP 对应 FI-AA。本版只做「一张卡片 + 一条直线折旧 + 一次报废」，不追资产类别配置化与多折旧方法。

**改动 21 个文件 + 2 张截图 + 1 个回归脚本**：`V49__fixed_asset.sql`（新增，2 表 + 4 科目 + 4 权限）、`FinAsset` / `FinAssetDepreciation`、`FinAssetMapper` / `FinAssetDepreciationMapper`、5 个 DTO（`AssetRequest` / `AssetDetailView` / `DepreciationRunResult` / `DepreciationRollbackResult` / `AssetSummaryView`）、`FixedAssetService` / `FinAssetController`、`FixedAssetTest`（新增 17 例）、`FinanceService`（+3 常量）、`BalanceSheetService`（+固定资产行）、`BalanceSheetTest`（行数 11→12）、`api/finance.ts`（+11 方法 6 类型）、`FixedAsset.vue`（新增）、`router/index.ts` + `layout/Index.vue`（路由 + 菜单）。

**八条口径**：
1. **不建资产类别主数据表**——类别是枚举，折旧科目统一固定，`asset_category` 留作映射 SAP `ANLA-ANLKL`。
2. **只做年限平均法**，`depreciation_method` 只接受 `STRAIGHT_LINE`。
3. **月折旧额与残值在启用时定格落卡片**（同 M38 `due_date` 快照），启用后禁改原值/年限/残值率。
4. **折旧按月批次计提**：明细落子表、凭证只出一张汇总（借 6602 / 贷 1602），**`biz_id` 用 yyyyMM 整数**（`202611`）不是 `fin_period.id`——计提时期间通常还没关账，`fin_period` 无行拿不到 id。
5. **反计提 = 逻辑删除行 + 逻辑删除凭证**，不置 `VOID`（`uk_fin_voucher_biz` 是 `WHERE deleted=FALSE` 部分索引，同 M33）；只能反最近一期。
6. **处置只做报废**（借 1602 已提 + 借 6711 净值 / 贷 1601 原值），不做出售（要增值税销项 + 1606 清理）。
7. **资产负债表加「固定资产」行 = 1601 + 1602**，零特殊代码——1602 是 ASSET 类，贷方余额在 `subjectBalance` 里就是负数，相加即净值。
8. **只有「启用」才记购入凭证**（借 1601 贷 1002），草稿卡片可反复改、不产生凭证。

**实现中新发现并修掉的三个问题**：
- **尾差**：`min(月额, 剩余)` 提不满——1000/残值 100/7 期只提到 899.9998。改为末期直接取 `remaining`（`isLastPeriod` 判据），测试断言累计恰好 900.0000。
- **0 元分录被拒**：报废一台从未计提的资产时累计折旧为 0，第一版拼了「借 1602 0.00」→ `FinanceService.post` 报「每条分录的借方或贷方必须有且仅有一个正数金额」（16 例只挂这 1 例）。改为 `signum() > 0` 才加行。
- **反计提会让处置凭证失真**：真机验收时先报废再反计提，卡片累计折旧被清 0，而报废凭证里的 1602 仍是 475（真机数据当场不一致，已清库重跑）。追加守卫：该期折旧含已报废资产则拒绝反计提（`30002` 并点名资产编号），守卫放在删除任何行之前。

**测试**：`FixedAssetTest` **17 例全绿**（计划 14 + 反计提非最近一期 + 已报废期间反计提 + 台账汇总）。关联回归全绿：`BalanceSheetTest` 8（行数 11→12 是加行的预期变化）、`CashFlowTest` 10、`ProfitTransferTest` 8、`FinPeriodCloseTest` 7。全量升到 **45 个测试类 321 例**。

**真机验收（Flyway v48→v49，11 项）**：真机 2026-12 已关账+结转+年结，启用与计提都落在 **2026-11**。
- 建卡 A 数控车床 12000/5%/24 期 → `FA20261221-001` `DRAFT`、月额为空；启用（11-15）→ 残值 600、月额 475、净值 12000、`PZ20261221-033`（借 1601 12000 / 贷 1002 12000）。
- 建卡 B 办公电脑 6000/0/12 + 启用（11-10）→ 月额 500、`PZ20261221-034`。
- 计提 2026-11 → 2 台 975、`PZ20261221-035`（借 6602 / 贷 1602），`biz_id=202611`；重复计提 → 0 台、`skippedAlreadyDone=2`、凭证仍 1 张。
- 反计提 → 重提 → `PZ20261221-036` 正常生成，不撞部分唯一索引。
- 报废 A（11-28）→ `PZ20261221-037`：借 1602 475 + 借 6711 11525 / 贷 1601 12000，借贷平衡。
- 资产负债表 11-30 固定资产 **17025**（报废前）→ **5500**（报废后），`diff=0`、`balanced=true`。
- 12 月计提 → `30004`；直接提 2027-01 → `10001 缺 2026-12`；报废后再反计提 11 月 → `30002 该期折旧含已报废资产（FA20261221-001）`。

**浏览器回归**（`e2e/m39-check.mjs`，**36 项全 OK、0 控制台错误**）：侧边栏入口、4 个指标（1 台 / 6000 / 500 / 5500）、分类卡只统计在用、表格 2 行与状态标签、在用行「1 / 12 个月」进度、新建表单 5 个必填项与月额公式提示、折旧弹窗默认上月 2026-11 且 2 行合计 975、明细抽屉折旧记录与购入凭证、报废按钮只在在用行、状态下拉三项。截图 `docs/images/m39-assets.png` / `m39-depreciation.png`。

**回归中修的一个 UI 缺陷**：折旧弹窗 760px 装 7 列（合计 840px）时「凭证号」列被挤出可视区，拉到 880px 后凭证号仍折行，最后收窄期间/金额列、凭证号给 152px 才一行放下。

**没做**：双倍余额递减/年数总和/工作量法、资产出售、启用后改原值/年限/残值率、转移与盘点、减值准备（1603）、在建工程转固、按部门分摊折旧、卡片与采购订单/发票自动关联、税会差异两套台账、台账导出与条码打印、反做报废。

---

## M40 存货成本明细账与结存估值（2026-12-21，零迁移、MES 零改动）

**为什么做**：存货成本链「能算不能查」。三处空白：① 没有逐笔数量金额式明细账（SAP `MB51`/`MB5B` 的角色）；② 资产负债表「存货」是 1405 一个总数，答不出「这 6 万由哪些物料构成」；③ `inv_transaction.balance_qty` 有三种语义，没人敢当结存列用。

**做了什么**：两个只读接口 + 一个两 tab 页面。`/reports/inventory/cost-ledger`（物料 × 仓库 × 批次，期初 → 逐笔结存 → 期末 + 台账对账）、`/reports/inventory/valuation`（物料 × 仓库 × 批次结存估值 + 与 1405 对账）。数量与金额全部由 `inv_transaction` 回放，不读 `inv_stock` 实时表，所以能查任意历史日期。权限复用 `report:analysis`，不加迁移、不加权限码。

**真机验收（203 笔流水 / 28 个结存行 / 9 个物料）**：

| 指标 | 值 |
|---|---|
| 结存数量 / 金额 | 741.00 / 66,031.1788 |
| 已记账业务（PUR_IN + SALE_OUT + COST_ADJ） | 62,090.3352 |
| 未记账业务（MES 生产 + 盘点 + 修正） | 3,940.8436 |
| 1405 库存商品余额 | 61,194.1352 |
| 全口径差异 | −4,837.0436 |
| **真正对账差异** | **−896.2000** |

`−896.2` 完整分解：采购入库流水比 `PURCHASE_RECEIVE` 凭证多 1,039.5，销售出库流水比 `SALES_DELIVERY` 凭证多 262.5，成本重估流水 +115.5 与 `COST_ADJUST` 凭证 −3.7 差 119.2 → −1,039.5 + 262.5 − 119.2 = **−896.2**。恒等式三次核过（全表 `SUM(SIGNED_AMOUNT)` = 按组求和 = 报表 `totalAmount`）。

**验收中查出并修掉的 4 个真问题**：

- **对账只报一段，数字财务用不了**：设计只有 `1405 − 期初 − 流水`，真机一跑就是 −4,837。其中 3,941 是「MES 完工入库/领料出库、盘点、库存修正只改库存不改 1405」——是系统现状不是数据错误。拆成 `bookedAmount / unbookedAmount / bookedVariance`，判定只看最后一项；全口径 `variance` 仍返回供观察。**这是本次最有价值的改动**：把「不平几千」变成「差 896，其中采购 1039.5、销售 262.5、重估 119.2」。
- **`HAVING` 只过滤了行集、汇总却分了两套口径**：原本让 SQL `HAVING total_qty <> 0` 滤掉已发完批次，结果 `totalAmount`（全量）与 `bookedAmount`（只算表格行）差 146 元（已发完批次里「只出了货、没入库」的测试流水被漏掉）。改成 SQL 返回全部组、Java 里只挡展示、汇总一律全量。
- **成本重估的 `trans_type` 是 `COST_ADJ` 不是 `ADJUSTED`**：`InvCostAdjustService:127` 写 `COST_ADJ`，而名称表与测试沿用 `ADJUSTED`，真机明细账会显示原始码。名称表从 12 条扩到 24 条（补 `COST_ADJ`、`MES_OUT` 实际值、`TRANSFER_IN/OUT`、六个状态转移）。
- **前端两个**：账面只差 0.004 元（4 位单价舍入的厘级尾差）被 `0.0001` 阈值判成「账实不符」，而界面显示两位 → 弹「金额差 ¥0.00」的警告条，阈值改为 1 分钱；估值表 11 列定宽合计 1106px，最右「结存金额」被挤出可视区（与 M39 折旧弹窗同款），逐列收窄并给 5 个文本列加 `show-overflow-tooltip`。

**测试**：`InventoryCostLedgerTest` **14 例全绿**。回归 35 例全绿（`CostAdjustTest` 15 / `StockDailySnapshotTest` 3 / `BatchOutboundTest` 10 / `CoreBusinessFlowTest` 6 / `ContextLoadTest` 1）。全量升到 **46 个测试类 335 例**。

**浏览器回归**（`e2e/m40-check.mjs`，**20 项全 OK、0 控制台错误、0 接口错误**）：侧边栏入口、双 tab、6 个汇总块数字逐项核对、两条提示条（不平 / 未记账）、表格 28 行、最右列在可视区内、点行切 tab 带物料、明细账 6 个汇总块、账页 vs 台账「一致」、34 行流水、类型列无原始码。截图 `docs/images/m40-valuation.png` / `m40-ledger.png`。

**没做（明确）**：标准成本/计划成本与差异分摊、存货跌价准备（1603）、存货库龄、成本还原/卷积、出库已结转部分追溯、多币种、按仓库分账、流水写成会计凭证。

**留下的缝隙**：生产业务的存货成本没闭环——MES 完工入库/领料出库、盘点盈亏、手工库存修正只改库存不改 1405（真机累计 3,940.84，占结存 6.0%）。要补得给生产领料/完工记账，属独立里程碑；补之前 `unbookedAmount` 会一直挂着这份差额，补之后 `BOOKED_TRANS_TYPES` 必须同步加类型。

## M41 生产领料 / 完工入库记账（V50，已完成）

前面 M40 把存货成本从流水回放出来了，但只剩一条真缝隙：**生产业务的存货成本没闭合**。真机 `unbookedAmount = 3,940.84`（占结存 6.0%），按类型拆是 `MES_IN +3,936.92 / MES_OUT −3,254.07`（净 +682.84）+ 盘点/修正/调拨 3,258。后果是 1405 只是采购与销售的科目、5001 余额无法解释、毛利失真。

**交付内容**：`OpenApiWriteService` 在完工入库与领料出库之后统一调 `ProductionVoucherPort`（`common.spi` + finance 实现，openapi 不反向依赖）：领料借 `5001 生产成本` / 贷 `1405`，完工反向；退料（带 `sourceBizNo`）方向同完工但 bizType 独立。幂等键用 **MES 记录 id**（跨批 FIFO 领料会写多条流水，用流水 id 会记出多张凭证）。科目正名：`5001` 由「生产成本差异」改为「生产成本」，重估差额改由新增的 `5002 生产成本差异` 承接。配套 `POST /finance/production/backfill` 给上线前的历史流水补账。

**真机验收**：93 条 MES 流水 → 90 张凭证（+3 条零金额跳过）；`unbookedAmount` 3,940.8436 → **3,258.0000**，`glAmount` 61,194.1352 → 61,876.9788，而 **`bookedVariance` 恒为 −896.2**——这是本里程碑最重要的一条判据：补账让「已记账业务」与「1405」同步增长，真正差异里不含生产那一块，说明取数口径对。补完关账 12 月（154 张凭证 / 借贷各 85,481.9105）→ 结转 `PZ20261221-139`（结平 5001 849.5604）→ 年结 `PZ20261221-140` → 资产负债表 79,453.5956 平衡。

**验收中查出并修掉的真问题（最有价值的部分）**：

- **补账把带符号净额直接传给 poster，方向被翻两次**：poster 用 `signum() > 0` 判「借库存还是贷库存」，而补账 SQL 已经算出了带符号净额。真机症状是 `glAmount` 多涨 7,190.9912（正好等于 MES_IN/MES_OUT 两类绝对值之和）、`bookedVariance` 翻成 +5,611.95。修法：补账一律传 `abs()`，方向只由入库/出库语义决定，并用 `backfillIssueKeepsDirection` 锁死。
- **补账第二次跑显示 `posted 3`，像重复记账**：3 条 `MES_IN` 金额为 0（物料无成本价）被算成 `posted`。改为单列 `skippedZeroAmount` 跳过。
- **端到端脚本 1 项 FAIL 是脚本自身缺陷**：拿响应里的 ERP 内部单号去 grep 流水，而流水 `biz_no` 存的是外部单号。改查 `WO-$SUFFIX` 后 29 项全绿。

**测试**：新增 `ProductionVoucherTest` 12 例全绿；`CostAdjustTest` 3 例（5001→5002）、`InventoryCostLedgerTest` 2 例（MES 已记账，未记账样本改用盘点）按新口径修正后全绿；回归 61 例全绿。全量升到 **47 个测试类 347 例**。浏览器回归 `e2e/m41-check.mjs` 22 项 0 失败，截图 `docs/images/m41-valuation.png` / `m41-ledger.png`。

**没做（明确）**：盘点盈亏与手工库存修正记账（M42 候选，`unbookedAmount` 目标值就是 3,258.00）、调拨与状态转移记账（金额自动抵消）、人工成本/制造费用归集路径（5001 会留 C11 那种贷方余额，是真相不是 bug）、生产订单结算差异分摊（SAP `KO88`）、WIP 期末报表。设计见 `docs/production-cost-voucher-design.md`。


## M42 盘点盈亏 / 手工库存修正记账（零迁移，已完成）

M41 之后只剩一条缝：**盘点差异和手工库存修正只改台账、不进总账**。真机 `unbookedAmount = 3,258.00`，由 7 笔流水构成——`CHECK_IN` 2 笔 +2,085、`CHECK_OUT` 1 笔 −42、`OTHER_IN` 2 笔 +1,320、`OTHER_OUT` 2 笔 −105（调拨 12 笔与状态转移 28 笔成对自平，合计 0）。后果是：盘盈的货进了库存却没进 1405，盘亏的货从账面消失却没减少存货科目，管理费用被低估。

**交付内容**：`StockAdjustVoucherPort`（`common.spi`，finance 实现 `StockAdjustVoucherPoster`）+ 盘点审核与手工修正同事务记账。**一步进损益，不建 `1901 待处理财产损溢`**——盘盈借 `1405` / 贷 `6602 管理费用`，盘亏反向。对标结论：SAP `MI07`、Oracle 库存调整、Odoo 都是「差异直接进损益科目」；用友/金蝶的两段式前提是有核销单与核销审批流，本系统没有，只挂 1901 不核销比不做更糟；将来要对齐只需换对方科目 + 加核销单。幂等键：盘点用**盘点单 id**（同单多行按**净额**合并成一条凭证）、手工修正用**流水 id**（没有业务单据，一笔修正恰好一条流水）。为了让调用方拿到刚写入的流水，`InventoryService.writeTransaction` 改为返回 `InvTransaction`，并新增 `increaseTx / decreaseTx / adjustQtyTx`（原方法签名与返回语义不变）。配套 `POST /finance/stock-adjust/backfill` 给历史流水补账。

**真机验收（两道对照）**：

第一步专门验证「只改白名单会怎样」——只把 4 个类型加进 `BOOKED_TRANS_TYPES` 就重启，`unbookedAmount` 3,258.00 → 0.00，但 `bookedVariance` 从 −896.2 变成 **−4,154.2**（差额恰好 3,258）：历史流水被算成「已记账」而 1405 没多一分钱，**报表比改之前更不平**。跑补账后 7 张凭证入账，`glAmount` 62,051.0956 → 65,309.0956，`bookedVariance` 回到 **−896.2**。这条实证写进了 AGENTS.md 坑 47：白名单与补账必须同批上线。

第二步线上端到端：反年结、反关账后造一张真实盘点单 `CK20261221-001`（+3 @13.2787 / −2 @6.2，净额 +27.4361）→ 审核只出**一张**凭证 `PZ20261221-148`（净额合并生效）；手工修正增 2 @6.2 → `PZ20261221-149`；修正减 1 → `PZ20261221-150`。`bookedVariance` 在这三笔前后**纹丝不动**（仍 −896.2）——业务与凭证同步增长，判据成立。随后关账（164 张 / 借贷各 89,087.0253）→ 反结转 → 重结转 `PZ20261221-151`（12,328.7648，6602 由贷 975 转借 2,309.5574）→ 年结 `PZ20261221-152`（7,109.647）→ 资产负债表资产 82,738.1530 = 负债 89,847.8 + 权益 −7,109.6470，diff 0、unmapped 空；估值终值 `759 / 66,231.8530 / unbooked 0.00 / gl 65,335.6530`。

**验收中查出并修掉的真问题**：

- **补账 SQL 带 `HAVING SUM(...) <> 0`，让 `skippedZeroAmount` 成了死代码**：净额 0 的单元在取数层就被滤掉，Java 侧那段计数永远走不到，`total` 也少算。测试 `backfillSkipsZeroAmount` 断言拿到 0 才发现。去掉 `HAVING`，0 金额让行返回、由 Java 计数（坑 45 的反面：取数层不能提前过滤）。
- **账页把手工修正显示成「其他入库/其他出库」**：查了写入点，`OTHER_IN/OTHER_OUT` 目前只由手工修正写入，直接改名「库存修正增/减」，不再留空泛名字。
- **两个既有用例的「非白名单」造数类型失效**：`InventoryCostLedgerTest` 原本用 `CHECK_IN` 造「进库存不进总账」的数据，M42 后它进了白名单，两例分别失败于「期望 1000 实际 1400」「期望 −400 实际 0」；改用 `TRANSFER_IN`（唯一仍不记账的入库类）。只在实现里改造数，断言语义不动。

**测试**：新增 `StockAdjustVoucherTest` **15 例全绿**（盘盈/盘亏方向、净额合并、账实相符不建凭证、净额 0 不建凭证、关账整单回滚、手工修正增/减、0 金额不建凭证、补账盘点/修正/0 金额、估值计入已记账、调拨不记账）。`InventoryCostLedgerTest` 14 例按新口径修正后全绿。全量升到 **48 个测试类 362 例**。

**浏览器回归**（`e2e/m42-check.mjs`，**23 项全 OK、0 控制台错误、0 接口错误**）：汇总卡 6 块数字逐项核对（未进总账 ¥0.00 且常显「全部已记账」）、「还没进总账」提示条自动消失而「账面不平」仍在、表格 30 行、最右列在可视区内、点行进明细账「一致」、34 行流水、类型列全中文且实测出现「库存修正增/减 / 盘盈」、盘点台账查到 `CK20261221-001` 状态已审核。截图 `docs/images/m42-valuation.png` / `m42-ledger.png` / `m42-check.png`。

**没做（明确）**：调拨与状态转移记账（成对自平）、`1901` 两段式、盘亏责任认定与赔偿分摊（1221）、手工修正改造成正式单据（仍无单号，凭证 `biz_no` 为空如实记录）、按物料类别/仓库配置多套对方科目、盘点差异的税会差异两套台账。设计见 `docs/stock-adjust-voucher-design.md`。


## M43 采购退货单（V51 建表 + V52 权限补丁，已完成）

M42 补完存货记账后回头扫主流程，`grep -E "退货|RETURN"` 在 purchase / sales 两个模块**零命中**：来料不合格、错发、超发、价格谈崩只能走「手工库存修正减」，结果是**库存减了、应付没减、订单行仍显示收满、凭证也没有对方科目**。这是主流程级缺口，不是修修补补能绕过的。

**交付内容**：独立单据 `purchase_return` / `purchase_return_item`（单号 `PT{yyyyMMdd}-{seq}`），**必须引用原入库行**，`purchase_receive_item` 加 `returned_qty`。对标结论：SAP `MIGO 122` 退货、Oracle RTS、Odoo `stock.return`、用友/金蝶红字入库单都是「独立单据 + 引用原收货 + 按原价冲减」；唯一刻意偏离的是**不做红字发票与反核销**（本系统 `fin_settlement` 没有作废动作，反核销无从表达），改为在冲减应付时守卫「可冲减 = 应付金额 − 已核销 − 已开票」，超了直接拒绝并提示先红冲发票或反核销。价格**强制取原入库单价**（`ReturnCreateRequest` 只收 `receiveItemId + quantity`，前端传价一律忽略），出库走 `InventoryService.decreaseAtCost` 按原价减库存并重算结存均价，冲减走 `ArapService.reducePayable` 打在原入库单那一行应付上，凭证借 `2202` / 贷 `1405`，库存变动、应付冲减、凭证三者同事务。

**三条口径容易被改坏**：① **可退数量 = 已入库 − 已退**，`returned_qty` 的累加与 `received_qty` 的回减都用 `setSql` 走库内计算（先查再写在并发下会超退）；② **订单行 `received_qty` 要跟着回减**，否则退完货订单仍显示收满、再也收不进来（`orderCanReceiveAgainAfterReturn` 锁死这个语义）；③ **`PUR_RET` 是第七个进账类型**（`BOOKED_TRANS_TYPES`），`bookedVariance` 加业务前后必须**纹丝不动**。

**真机验收（11 步全对）**：反年结 2026 + 反关账 2026-12 后，MAT-002@MES 原料仓 150 件 @6.2、应付 `YF20261221-002` = 200 → 建 `PT20261221-001` 退 2 件 @50 金额 ¥100 → 审核：库存 **148**、均价 **5.6081**（按原价 50 出库，不是按 6.2）、入库行 `returned_qty=2`、应付 **100**、凭证 `PZ20261221-153`（借 2202 100 / 贷 1405 100）、流水 `PUR_RET −2 / 100.00`、订单行 4→2、估值 `757 / 66,131.8530 / booked 66,131.8530 / unbooked 0.00 / gl 65,235.6530 / bookedVariance −896.2 不变`。

**验收中查出并修掉的真问题**：

- **V51 的权限种子一条没插，迁移却报 success**：按「136 是最后一个权限 id」推算 137~140 是空号，实际 M39 固定资产已占用 137~140，四条 `INSERT ... WHERE NOT EXISTS (id=137...)` 全部命中已有行、静默 0 行。表现是 `/purchase/returns/returnable-lines` 返回 `10003 无权限`。V51 已执行不能改内容（checksum 冲突），新增 **`V52__purchase_return_permissions.sql`** 用 `MAX(id)+1` 逐条动态补号，真机落地 **141~144**。写进 AGENTS.md 坑 48。
- **侧栏没有采购退货入口**：页面路由可达、权限也给了，但用户点不到——侧栏菜单是 `views/layout/Index.vue` 里手写的 `menus` 数组，不是从 `sys_permission` 渲染的。浏览器回归第一跑就是这条 FAIL。写进坑 49：新增菜单必须同时改 `sys_permission` + `router/index.ts` + `layout/Index.vue`。
- **前端三处把 `trans_type` 写成 `PUR_RETURN`**：真值是 `PUR_RET`（坑 39 的翻版），`Stock.vue` / `Batch.vue` / 凭证页筛选按类型分支的地方会静默显示原始码。三处已纠正。

**测试**：新增 `PurchaseReturnTest` **16 例全绿**（全链退货、价格强制继承、超退拒绝、二次退货按剩余量、重复入库行拒绝、跨供应商拒绝、仓库不一致拒绝、草稿入库拒绝、已核销应付拒绝、已开票应付拒绝、库存不足回滚、关账回滚、0 金额不建凭证、只能删草稿/驳回、退货后订单可再收、草稿不能驳回）。首跑 6 例失败全是测试写法问题（未设 `receiveItemId`、删除断言用 `COUNT(*)` 而逻辑删除行仍在、断言文案与实现不符、0 金额入库本就没有应付行），逐条对齐实现后转绿。全量升到 **49 个测试类 378 例**，最终一次全量收敛为 **378 例全绿（0 失败 0 错误）**。注：本轮全量回归撞上「同机另一个会话在跑 `yichen-pay` 的 testcontainers 测试」，对方的清理脚本会 `docker rm -f` 掉 label 为 `org.testcontainers=true` 的**所有**容器（含本项目的 PG），表现为整类报 `CannotGetJdbcConnection` / 30s 超时 / `postmaster exit`，与代码无关；最后按 5 类一批 + 失败重跑收敛，写进 AGENTS.md 坑 50。

**浏览器回归**（`e2e/m43-check.mjs`，**16 项全 OK、0 控制台错误、0 接口错误**）：列表 `PT20261221-001` / 来源 `RK20261221-002` / 已审核 / 质量不合格 / ¥100.00 逐项核对、详情抽屉含来源入库单与明细、新建弹窗提示「不同仓库必须拆单」、4 条可退行（`RK-003` 可退 6、`RK-002` 已退 2 可退 2、`RK-001` ¥60,000、`RK1216-002` ¥0.50）、凭证页来源筛选含「采购退货」、侧栏有入口。截图 `docs/images/m43-returns.png` / `m43-create.png`。

**没做（明确）**：红字发票与退款、反核销（`fin_settlement` 无作废动作）、退到待检/不合格品库、退货原因主数据表（现为常量 `QUALITY/OVER_DELIVERY/WRONG_ITEM/PRICE/OTHER`）、跨入库单合并数量、退货损失与索赔、自动重开已关闭采购订单、无来源的直接退货。设计见 `docs/purchase-return-design.md`。

## M44 销售退货单（V53 建表，已完成）

M43 补完采购退货后，同一条缺口在销售侧还开着：`grep -E "退货|RETURN"` 在 `yichen-erp-sales` 零命中。客户退货只能走「手工库存修正增」，代价比采购侧更大——**三本账同时错**：① 库存回来了、应收仍挂原出库金额（业务上已经不可能收回）；② 出库时已确认的收入（借 1122 / 贷 6001）与已结转的成本（借 6401 / 贷 1405）原样留着 → **毛利虚增**；③ 订单行 `delivered_qty` 还是原数量，补发被超发校验拦死，只能改订单数量绕。

**交付内容**：独立单据 `sales_return` / `sales_return_item`（单号 `XT{yyyyMMdd}-{seq}`），**必须引用原出库行**，`sales_delivery_item` 加 `returned_qty` / `cost_amount`，头多一列 `total_cost`（售价口径与成本口径分开记）。对标结论：SAP 退货订单（RE）+ 退货交货（651）+ 贷项凭证、Oracle RMA、Odoo `stock.return`、用友/金蝶红字发货单都是「独立单据 + 引用原发货 + 原价冲减 + 原成本回冲」；同样刻意不做红字发票与反核销，改为在冲减应收时守卫「可冲减 = 应收金额 − 已核销 − 已开票」，超了直接拒并提示先红冲发票或反核销。审核一次做完五件事：按原出库成本回库存（`SALE_RET`，批次按原 `SALE_OUT` 流水数量比例摊回原批次、尾差给最后一批）→ 回写出库行 `returned_qty` → 冲减原出库单应收（`ArapService.reduceReceivable`）→ 四行凭证（借 1405 / 贷 6401 成本回冲；借 6001 / 贷 1122 收入与应收回冲）→ 置 `APPROVED`，库存、应收、凭证同事务。

**三条口径容易被改坏**：① **售价与成本是两个口径**，售价强制取原出库售价（DTO 只收 `deliveryItemId + quantity`，前端传价一律忽略），成本优先取 `sales_delivery_item.cost_amount`、为 NULL 时按 `SALE_OUT` 流水兜底并回写——M44 之前的历史出库行这一列都是 NULL，只认列会让所有老单退货成本算成 0；② **四行凭证必须分组拼**，成本 > 0 才加 1405/6401 两行、收入 > 0 才加 6001/1122 两行（`FinanceService.post` 拒 0 金额分录，坑 35）；③ **`SALE_RET` 是第八个进账类型**（`BOOKED_TRANS_TYPES`），`bookedVariance` 加业务前后必须**纹丝不动**。

**真机验收（11 步全对）**：真机库原为 V52，启动后 Flyway 自动执行 **V53**，权限落 **145~148** 并授 ADMIN(role_id=1) 四条。出库单 `SD20261221-002`（2 件 × ¥100，应收 `YS20261221-002` = 200）→ 建 `XT20261222-001` 退 1 件 → 审核：售价 **100.00** / 成本 **13.2787**（该出库流水 26.5574 ÷ 2）、库存 115 → **116**（均价 13.2787 不动）、流水 `SALE_RET +1 / 13.2787 / biz_no XT20261222-001 / balance_qty 116`、出库行 `returned_qty 0 → 1` 且 `cost_amount` 由 NULL **兜底回写 26.5574**、应收 **200 → 100**、凭证 `PZ20261222-001`（1405/6401 13.2787 + 6001/1122 100）、可退行由 2 变 1、估值 `758 / 66,145.1317 / booked 66,145.1317 / unbooked 0.00 / gl 65,248.9317 / bookedVariance −896.2 不变`。

**验收中想清楚的两件事**：

- **「可发数量」不能靠回减 `delivered_qty`**：退货后订单行 `delivered_qty` 原样留着（历史、快照、报表都依赖这个「实发累计」事实），改在 `SalesDeliveryService.allowableToDeliver = quantity − delivered_qty + SUM(returned_qty)` 里认已退量，`create` 与 `markApproved` 两处统一改用它、报错文案改成「可发数量」。这样「退 1 件能补发 1 件」成立，而「已发」仍是真实实发累计。写进 AGENTS.md 坑 51（凡「累计量 + 冲减量」字段对，一律保留累计量、净额算在读取侧）。
- **作废（`CLOSED`）只置状态**，不回滚已发生的库存 / 应收 / 凭证（坑 18）。测试 `deleteOnlyDraftOrRejected` 锁死「作废后库存仍是 92」——第一版断言写成 90 是把「退 2 件」当成「退 10 件」算错了期望值，实现是对的。

**测试**：新增 `SalesReturnTest` **17 例全绿**（全链退货、价格强制继承、超退拒绝、跨出库单拒绝、跨客户/跨仓拒绝、草稿出库拒绝、已核销应收拒绝、已开票应收拒绝、库存不足回滚、关账回滚、多批按原流水摊分、作废不回滚、只能删草稿/驳回、草稿不能驳回等）。首跑 16/17，唯一失败是上面那条期望值笔误；期间另撞一次「同机 jxf-boot 在跑 IT、其清理脚本删掉本项目 PG 容器」（坑 50 复现，等对方跑完即恢复，与代码无关）。全量 **395 例 / 48 类**收敛全绿（378 + 17）。

**浏览器回归**（`e2e/m44-check.mjs`，**21 项全 OK、0 控制台错误、0 接口错误**）：侧栏「销售退货单」入口 → 列表（`XT20261222-001` / 来源 `SD20261221-002` / 质量不合格 / 退货金额 ¥100.00 / 退货成本 ¥13.28 / 已审核 / 作废按钮）→ 详情抽屉（来源出库单字段、「退货金额（冲应收）」与「退货成本（回冲 COGS）」分开、明细 `MAT-001` 成本单价 13.28）→ 新建弹窗（选出库单后 1 条可退行、已退 1.00 / 可退 1.00、原售价只读、客户与仓库由出库单只读带出）→ 凭证页来源筛选含「销售退货」并能筛出 `PZ20261222-001`（¥113.28）→ 库存台账页正常。截图 `docs/images/m44-returns.png` / `m44-create.png`。

**没做（明确）**：红字发票与贷项凭证、退款单与换货单、反核销、退到待检/不合格品库、退货原因主数据表（现为常量 `QUALITY/WRONG_ITEM/OVER_DELIVERY/PRICE/OTHER`）、跨出库单合并数量（一张退货单只挂一张出库单）、退货计划与 RMA 号、退货损失与索赔、运费/保险分摊、自动重开已关闭销售订单、无来源的直接退货。设计见 `docs/sales-return-design.md`。

## M45 核销作废 / 红冲（零迁移，已完成）

M37 把核销做成了「流水 + 凭证同事务」，但只给了「加」没给「减」：收款金额填错、银行退票、客户临时撤销付款时，`fin_settlement` 是账面上不可逆的一笔——`settled_amount` 只加不减，应收/应付只能一直显示「已部分核销」或「已核销」，而钱其实没到。绕路的两个办法都不成立：再记一笔反向核销（`ArapService.settle` 只会把数加得更大）、直接改库（核销单、应收/应付、凭证三处同时改，漏一处就账实不符）。M45 补上正规动作 `POST /api/v1/finance/settlements/{id}/reverse`，权限复用 `fin:settle`。

**口径是「红冲」而不是「void 抹除」**（与 SAP `FB08` 反向凭证同思路）：

- **原核销凭证保持 `POSTED` 不动**，另生成 `bizType = SETTLE_REVERSAL`、`bizId = 核销单 id` 的反向凭证。不用 `FinanceService.voidVoucher` 的两个理由：① `voidVoucher` 要求原日期所在期间**开放**，而核销常落在已关账的月份，物理上冲不了；② void 会让凭证从账页里消失，而「作废」这个动作本身是要留痕的。
- **红冲凭证日期取作废当天**，与原核销日期无关。这与 M37 补账「凭证日期取原核销日期」是刻意相反的两套逻辑：补账补的是历史，红冲记的是今天。
- **结算科目取原核销的 `method`**（`CASH → 1001`、`BANK/OTHER → 1002`），不取当天默认科目，否则作废一笔现金收款会出现「1001 少了、1002 多了」。
- **应收/应付回退**：`settled_amount -= amount`，状态重算（0 → `OPEN`、满 → `SETTLED`、否则 `PARTIAL`），金额与状态必须一起回。
- **守卫**：`status` 必须 `NORMAL`（防重复作废）、原凭证必须仍 `POSTED`（凭证已被手工 void 时账簿里这笔钱本就没了，再回退应收是双重否定）、红冲日期所在期间必须开放、`settled` 不允许变负。
- **红冲凭证 + 核销状态 + 应收应付回退同事务**，任一失败整笔回滚。

**自审推翻的一处设计假设（本组件唯一的真问题）**：原设计认为并发靠 `uk_fin_voucher_biz` 抛 `DuplicateKeyException` 挡住。读完代码发现两处都不成立——`FinanceService.post` 是「查到既有凭证就原样返回」的**幂等语义**，根本不抛异常；MyBatis-Plus 的 `updateById` 更新 0 行**只返回 0、不抛**。两者合起来意味着两个并发作废请求什么都没挡住，会把 `settled_amount` 回退两次。补了 `ArapService.requireUpdated(rows, label)` 显式检查返回行数，0 行抛 `10005` 让前端刷新重试。这条写成 AGENTS.md 坑 52（凡「读实体 → 改字段 → `updateById`」的并发敏感路径都要自己检查行数）。

**零迁移**：`fin_settlement.status` 列 V12 就有（默认 `NORMAL`），红冲凭证靠 `bizType + bizId` 反查，不需要新列（`reversalDocNo` 是 `@TableField(exist=false)` 展示字段，由 `fillVoucherInfo` 一次 `in` 查 `RECEIPT`/`PAYMENT`/`SETTLE_REVERSAL` 三类凭证回填）。权限复用 `fin:settle`（`sys_permission.id = 107`），ERP 迁移仍停在 **V53**。

**真机验收（10 步全对）**：基线应收 `YS20261221-002`（100 元，M44 退货冲减后 `OPEN`）。

| 步骤 | 动作 | 结果 |
|---|---|---|
| 1 | 核销 60（BANK） | `HX20261222-001`、凭证 `PZ20261222-002` 借 1002 60 / 贷 1122 60、应收 `PARTIAL` |
| 2 | 核销 40（CASH） | `HX20261222-002`、凭证 `PZ20261222-003` 借 1001 40 / 贷 1122 40、应收 **`SETTLED` 100** |
| 3 | 作废第二笔 | 核销 `REVERSED`、应收回 **60 / `PARTIAL`**、红冲 `PZ20261222-004` **借 1122 40 / 贷 1001 40**（证明结算科目取原 `method`） |
| 4 | 查原凭证 | `PZ20261222-003` 仍 `POSTED`（未被 void） |
| 5 | 重复作废 | `{"code":30002,"message":"该核销已作废，请勿重复操作"}` |
| 6 | 核销记录接口 | `status=REVERSED`、`voucherDocNo=PZ20261222-003`、`voucherStatus=POSTED`、`reversalDocNo=PZ20261222-004` |
| 7 | 科目余额（12-01~12-22） | 1001 借 40 / 贷 40 → 期末 **0** |
| 8 | 资产负债表（12-22） | assets 82,551.4317 / liab 89,747.8 / equity −7,196.3683 / **diff 0 / balanced** |
| 9 | 存货估值 | `758 / 66,145.1317 / booked 66,145.1317 / unbooked 0.00 / gl 65,248.9317 / bookedVariance −896.2`（不被影响） |
| 10 | 浏览器侧作废剩下那笔 60 | `PZ20261222-005`，应收回到「未核销 ¥0.00」 |

**测试**：新增 `SettlementReversalTest` **10 例全绿**（首跑即绿）：全额作废回 `OPEN`、部分作废回 `OPEN`、两笔只撤一笔保 `PARTIAL`、`CASH` 走 1001、付款作废借 1002 贷 2202、重复作废 `30002`、原凭证 `VOID` 时拒绝、关账整笔回滚、作废后 `backfill` 不重复补账、科目余额净额归零。

**浏览器回归**（`e2e/m45-check.mjs`，**21 项全 OK**、0 `pageerror`、0 `console.error`、0 接口 `code≠0`）：侧栏进应收/应付 → 核销记录抽屉（`status` 标签「已作废」、红冲凭证号列、作废按钮在 `REVERSED` 行消失）→ 点「作废」弹二次确认（文案含「红字冲销凭证」「不可撤销」）→ 确认后行变「已作废」+ 红冲凭证号 → 应收页金额回退 → 凭证页来源筛选「核销冲销」能筛出 `PZ20261222-004` / `PZ20261222-005`。脚本首跑 20/21，唯一失败是脚本自身断言（用 `hasText:'作废'` 数行数被「已作废」标签命中），改成 `getByRole('button', { name: '作废', exact: true })` 后 21/21。

**没做（明确）**：反核销单（现在不生成独立的「作废单」单据，只有核销单本身的状态）、物理删除核销行、作废红冲凭证本身、部分作废（一笔核销只能整体作废）、作废审批流、银行退票单据、多币种、现金流量表的「冲销匹配剔除」（当前净额正确，但「流入 + 流出」双增，这是红冲的固有代价，SAP `FB08` 同理）。设计见 `docs/settlement-reversal-design.md`。

## M46 红字发票（V54，已完成）

**缺口**：M43/M44 冲减应收/应付的守卫文案「需先红冲发票或反核销」指向一个不存在的功能；`voidInvoice` 又没有任何时间约束，跨月也能作废、并释放税局号码供复用，与税务口径（当月作废、跨月红冲）相反。M46 补上红冲入口，并把作废限制在当月。

**口径**（详见 `docs/credit-note-design.md` §5）

1. 红字金额存正数 + `direction='RED'`，保留 `amount > 0` 约束；净额一律 `SUM(CASE WHEN direction='RED' THEN -amount ELSE amount END)`，不引入负数金额。
2. 红字必须引用原票、原票必须仍 `ISSUED`；红字不能再生红字。
3. 上限 = 原票金额 − 已开票红字累计（`DRAFT`/`VOID` 不占额度）；行级按 `fin_invoice_item.original_item_id` 汇总已红冲数量。
4. `issue` 按方向分支：正常票 `invoiced_amount += / invoiced_qty +=`，红字票 `-=`（销项发票没有 `receive_item_id`，行级天然空转）。
5. **`voidInvoice` 必须按 direction 分支**：作废红字要把冲掉的额度加回来——最容易写反的一行，真机连做三次作废验证额度每次都精确回到 100。
6. **跨月禁止作废**：判据取 `invoice_date` 的 `YearMonth`（不是 `issued_time`、不是会计期间），文案引导「请改为开具红字发票」。
7. 原票已开红字时拒作废原票，否则「原票没了、红字还挂着」，已开票额会变负。
8. 红字不生成凭证、不改原票状态、不动退货单 → M43/M44 守卫自然放行，上游零改动。
9. 不做价税分离（系统至今没有税率字段）。

**迁移 V54**：`fin_invoice` 加 `direction` / `original_invoice_id` / `source_biz_type` / `source_biz_id`，`fin_invoice_item` 加 `original_item_id`；2 个 CHECK（`ck_fin_invoice_direction`、`ck_fin_invoice_red_original`）、3 个索引（含部分唯一索引 `uk_fin_invoice_red_biz`，保证「同一退货单 + 同一原票只红冲一次」）；权限 `fin:invoice:red` 用动态取号（落到 **149**），ADMIN 授权 1 条。

**真机验收**（库 `yichen_erp`，2026-12-22）

| # | 步骤 | 结果 |
|---|---|---|
| 1 | 从 `YF20261221-002`（100 元）按入库行开 2 件 × 50 的进项票，开票日期填 **2026-11-15** | `JX20261222-001` ISSUED；应付 `invoiced_amount` 100；入库行 `invoiced_qty` 2 |
| 2 | 浏览器：该行「作废」按钮禁用（tooltip「跨月发票只能红冲」）、「红冲」可用 | 截图 `docs/images/m46-cross-month.png` |
| 3 | 红冲弹窗把数量 2 → 1 | 「本次红冲」实时变 ¥50.00，截图 `docs/images/m46-red-dialog.png` |
| 4 | 生成红字草稿 | `HZ20261222-001` DRAFT / -¥50 / 「原发票」列回填原票号 |
| 5 | 开票 | ISSUED → 应付 100→**50**、入库行 2→**1**、原票仍 ISSUED |
| 6 | 方向筛选 | 「红字票」只剩 HZ 行、「正常票」不含 HZ 行 |
| 7 | 作废红字（当月） | 成功 → 应付 50→**100**、入库行 1→**2**（方向分支正确） |
| 8 | 再重复两轮「红冲 → 开票 → 作废」 | 每轮额度都精确回到 100，累计 3 张 VOID 红字 |
| 9 | 末轮留一张 ISSUED 红字 `HZ20261222-004`（50） | 终态：应付 **50**、入库行 **1**、原票 ISSUED、可继续部分红冲 |

**测试**：`CreditNoteTest` **13 例全绿**（23.56 s）：跨月全额红冲 / 部分红冲冲完 / 超额度被拒且不落库 / 原票 VOID 后拒红冲 + 红字不可再红冲 / 原票有红字时拒作废 / 当月作废成功 / 跨月作废拒（`30002` + 引导红冲）/ 红字作废加回额度 / 部分红冲后重开可开票行 / 同退货单同原票重复红冲拒 / 红字超退货单金额拒 / 端到端「全额开票占满可冲减 → 退货审核被拒 → 红冲 20 后审核通过」/ 销项总额票红冲回退应收。累计 **50 类 / 418 例**。

**浏览器回归**（`e2e/m46-check.mjs`，**25 项全 OK**、0 `pageerror`、0 `console.error`、0 接口 `code≠0`）：3 个筛选、表头「方向」「原发票」、跨月作废禁用、「红冲」弹窗与实时金额、生成草稿、列表红字行（红色 -¥、原票号）、方向双筛、红字开票、红冲后原票仍 ISSUED 且仍可红冲。

**交付中遇到的三个真问题**

1. `ObjectProvider.getIfAvailable()` 在 SPI 有多个实现时抛 `NoUniqueBeanDefinitionException`（purchase/sales 各一个 `ReturnAmountTrace`）→ 改 `orderedStream()` 遍历取第一个非 null（已记 AGENTS 坑 53）。
2. 总额开票（无明细行）的原票红冲算不出金额 → 明细为空时沿用原票 `amount`。
3. 回归脚本自身两处误判：红字行「原发票」列本就带原单号，不能按「不含原单号」判断；`el-table` 的 `fixed="right"` 会额外渲染一份只有固定列的表体，`allInnerTexts()` 必须只取主体 `.el-table__body` 第一份。

**行为变更**：存量往月发票的作废入口全部关闭（两个老测试都以 `LocalDate.now()` 开票，不受影响）。

**没做（明确）**：价税分离（税率/税额/不含税金额）、金税或电子发票平台对接与红字信息表、红字审批流、反核销（M45 已交付）、红字与凭证联动、作废号码重新启用、行级「已红冲量」物化列。

## M47 客户信用额度与逾期管控（V55，已完成）

**缺口**：`base_customer.credit_limit` 从 V3 就存在，全项目零引用——M37–M46 把财务闭环（核销、红冲、红字发票）补齐后，销售侧仍可以给一个客户无限挂账。信用管控属于「事前拦」，和已交付的「事后核销」是两半。选它而不是销售报价单：报价单是流程前移（可后补），信用是风险敞口（越晚越贵）。

**八条口径**

1. **额度 0 = 不控**，`credit_check` ∈ {`WARN` 放行, `BLOCK` 拒绝}——与 SAP「未维护额度即不检查」一致，也让既有 418 例（客户默认额度 0）零影响。
2. **敞口 = 未结应收 + 已审核未交订单**（`Σ(amount−settled_amount)` + `Σ(quantity−delivered_qty)×price`）。只算应收则下单阶段敞口恒 0，等于没有闸。
3. **订单审核排除自身、出库审核不加本单**：订单校验传 `excludeOrderId`（否则改数量会把自己的占用算进去）；出库时本单金额已体现在「未交订单余量」里，再加一次就是双算——症状是「额度刚好够却被拒」。
4. **退货释放额度**：信用侧 `remaining = quantity − delivered_qty`，**不认 `returned_qty`**（与 M44 履行口径刻意不同，见 AGENTS 坑 54）。原设计照抄 M44，实测「退货后应收降 40、订单余量回升 40」，合计不变 = 额度没释放。
5. **逾期规则独立于 WARN/BLOCK**：`credit_overdue_days > 0` 时最长逾期 ≥ 阈值直接拒（不控额度的客户也拦）；阈值 0 = 不启用；`due_date IS NULL` 按不逾期。
6. **三个检查点、两次语义**：订单 `submit` 预检（WARN 放行并提示）、订单 `markApproved` 硬校验、出库 `markApproved` 硬校验。草稿不查、`SUBMITTED` 在审不占额度（否则两单在审互相挤占，谁也别想过）。
7. **校验在写操作之前**：拒单时单据状态、库存、`delivered_qty` 三者一个都不许动（出库被拒若先扣了库存，就得靠事务回滚兜）。
8. **软校验不加锁**：并发最多超一张单，换零锁开销；真要做强一致再引入额度行锁。

**V55 明细**：`base_customer` 加 `credit_check VARCHAR(8) NOT NULL DEFAULT 'BLOCK'`、`credit_overdue_days INT NOT NULL DEFAULT 0` + 两条 CHECK；权限 `sales:credit`(MENU `/sales/credit`) 与 `sales:credit:edit`(BUTTON) **动态取号**（坑 48），真机落地 **150 / 151**，ADMIN 自动授权。

**接口**：`GET /sales/credit`（视图，客户扫描上限 2000、`truncated` 提示收窄）、`GET /sales/credit/check`（预检，`hasAnyAuthority('sales:credit','sales:order','sales:delivery')`）、`GET /sales/credit/{customerId}`（明细）、`PUT /base/customers/{id}/credit`（唯一写入口，只改三列、不碰 `creditDays`）。错误码 `CREDIT_LIMIT_EXCEEDED(30005)`。

**真机验收**（客户 CUS-AN `2132283859067236354`，初始额度 0 / 敞口 360）

| # | 动作 | 结果 |
|---|------|------|
| 1 | 视图 | 额度 0 → 占用率/可用 `null`、标「不控」、敞口 360.00 |
| 2 | 设额度 1000 / BLOCK / 阈值 0 | `available=640` |
| 3 | 预检 500 / 700 | `OK`「可用 ¥640.00」/ `BLOCK`「额度 1000、已占用 360、本单 700、超出 60」 |
| 4 | `SO20261222-001`（600）提交+审核 | 通过，敞口 960 |
| 5 | `SO20261222-002`（700）提交 | **30005**，单仍 DRAFT |
| 6 | `SD20261222-001` 出库 10 件审核 | 通过（出库不加本单），生成应收 `YS20261222-001` 600 |
| 7 | 额度调 2000 → `SO20261222-003`（10）提交+审核 | 通过，敞口 1060 |
| 8 | 额度调回 1000 → `SD20261222-002` 出库审核 | **30005**「本单 ¥0.00、超出 ¥60.00」；库存 242 未变、`delivered_qty` 仍 0 |
| 9 | 造逾期应收 500（−40 天）+ 阈值 30 | **30005**「1 笔逾期应收、¥500.00、最长逾期 40 天，已达阻断阈值 30 天」 |
| 10 | 阈值 0 + 额度 0 再下单 | 放行（逾期不拦、额度不控） |
| 11 | 明细抽屉 | 5 笔未结应收（逾期那笔标 40 天）+ 1 张未交订单（剩余 100 / 1 行） |

**测试**：`CreditLimitTest` **15 例全绿**（37.56 s）。定向回归 57 例（`SalesPromiseWriteTest` 13 / `SalesPromiseAttainmentTest` 14 / `SalesReturnTest` 17 / `CreditNoteTest` 13）全绿。累计 **51 类 / 433 例**。

**浏览器回归**（`e2e/m47-check.mjs`，**32 项全 OK**）：侧栏折叠分组下「客户信用」入口、视图 8 个列头、只看超限过滤、明细抽屉三段、改额度写库后列表刷新为 ¥3,000.00 / 52.0%、订单弹窗信用条两态（绿「额度充足」→ 红「额度不足」+ 四个数）、客户页两列两字段、超限处理下拉两项；0 `pageerror`、0 接口 `code≠0`。

**交付中的四个真问题**

1. **口径推翻**：退货不释放额度（见上文口径 4），删掉 `SalesDeliveryItemMapper.sumReturnedByOrderItems` 与 `OrderItemReturnedQty`，同步改设计文档 §5③/公式/Q4/测试 #9。
2. 预检接口权限只给 `sales:credit`，订单页用户是 `sales:order` 画不出额度条（403）→ 放宽为三权限任一。
3. 信用视图 10 列定宽合计约 1580px，「逾期金额」「超限处理」被 fixed 操作列盖住（坑 43 同类）→ 逾期天数 + 金额合成一列，定宽降到 955px。
4. 测试首轮 4 例失败全在断言而非代码：铺货写成 1000（应 100）、`as()` 少给写权限导致 `AccessDeniedException`、WARN 用例在订单已审核后才预检（此时本单已占额度，返回 OK）。

**没做（明确）**：SAP 式信用控制范围/风险类别、超额特批审批流、自动冻结/解冻订单、供应商侧对称管控、强一致并发锁、额度变更历史表、MES 联动、客户停用联动。

---

## M48 销售报价单（V56，已完成）

**缺口**：销售链路从「下单」开始，报价这一层完全缺失——客户问「这个价能不能做」时系统里没有任何单据可出，业务只能线下报，报价单与订单之间也没有可追溯的链路（SAP 的 `VA21` 报价单 / Odoo `sale.order` 的 quotation 阶段）。

**三条规则（设计文档 §2）**
- **R1 报价不产生任何业务副作用**：不占信用额度、不进 MRP 待交行（`open-items`）、不碰库存、不出应收/凭证。
- **R2 有有效期**：`valid_until` NULL = 长期有效；过期**不允许提交、不允许转单**，判定按日期动态比较，不引定时任务、不落状态。
- **R3 转单只一次、整单转**：生成一张 `DRAFT` 销售订单，明细与账期全继承，还需在订单页提交并经审批才成立合同。

**状态机**：`DRAFT → SUBMITTED → APPROVED → CONVERTED`，旁支 `REJECTED`（可 reopen 回草稿）、`CLOSED`。

**金额算法（定稿）**：`unitPrice = price × (100 − discountRate) / 100`（4 位 HALF_UP），`amount = unitPrice × quantity`（4 位 HALF_UP）。转单把 `unitPrice` 原样写进订单行 `price`，于是**报价单金额 ≡ 转单后订单金额**恒等。示例：`price=10, discount=33.33, qty=3 → unitPrice=6.6670, amount=20.0010`。

**十条口径（最容易被改坏的）**
1. 报价**不占额度**，页面照调 `/sales/credit/check` 但只作提示（文案明写「报价不占用信用额度」）。
2. 明细**物料级去重**——与 `SalesOrderService.validateRequest` 一致，否则转单必然被拒。
3. `valid_until >= quotation_date`，否则建单即过期。
4. 过期不落状态，`expired/expiredDays` 是查询期算出的展示字段。
5. `onlyOpen` = 状态不在 `(CONVERTED, CLOSED)`；`onlyExpired` = `valid_until < today AND status IN (DRAFT,SUBMITTED,APPROVED,REJECTED)`。
6. 转单用 `LambdaUpdateWrapper` 条件更新 `eq(status,'APPROVED')` + 检查影响行数做 CAS（坑 52），并显式补 `updated_time/updated_by`（坑 37）。
7. 转单只接受 `APPROVED`，`orderDate` 可指定（默认今天），`remark` 覆盖订单备注。
8. `converted_order_id` 供跳转、`converted_order_no` 供审计（字符串快照，订单被删也不失真，Q12 已接受这个瑕疵）。
9. 报价行 `status` 列必须存在（`BaseEntity` 有 `status`，缺列会 `Unknown column`，坑 15）。
10. 报价单不进 `open-items`、不参与 MRP/ATP/承诺履约（Q7）。

**接口**（`/api/v1/sales/quotations`，11 个端点）：列表（`keyword/status/onlyOpen/onlyExpired/customerId`）、详情、新建、修改、删除、提交、批准、驳回、回草稿、关闭、转订单。权限 `sales:quotation` + 6 个 BUTTON 码（152~158）。

**真机验收 11 步全通过**：迁移 → 金额 6.6670/20.0010/220.0010 → 有效期早于报价日被拒 → 同物料两行被拒 → 提交/批准 → 转单生成 `SO20261222-007`（`DRAFT`、来源报价回填、账期 30 继承）→ 订单行 `price=6.6670` 与报价行恒等 → 二次转单 `30002` → 过期草稿提交 `30002`「已于 2026-12-15 过期」 → 两个布尔筛选各只回目标行。信用敞口仍是 ¥1,560.00（报价与草稿单都不占额度）。

**测试**：`QuotationTest` **18 例全绿**（1 min 05 s）。累计 **52 类 / 451 例**。首轮 3 例 ERROR 是同机并发（坑 50），等对方结束后原样重跑即绿。

**浏览器回归**（`e2e/m48-check.mjs`，**43 项全 OK**）：侧栏入口、9 个列头、过期红标签、两个布尔筛选、详情抽屉、新建（信用软提示 + 22.5000/¥90.00 自动算）、保存→提交→批准→转单全链路、二次转单按钮消失、订单页「来源报价」列。0 `pageerror`、0 接口 `code≠0`。

**交付中的真问题**
1. **设计期**：明细去重键照抄采购侧 `materialId@deliveryDate`，会与销售订单的物料级校验冲突——转单第一步就断。已改物料级并写进 AGENTS.md 坑 57。
2. **设计期**：`ApprovalBizType.ALL`（规则白名单）与回调分支必须同批上线，否则「规则页配不到」或「审批到最后一步抛没有回调」（坑 55）。
3. **实现期**：6 条权限种子写成一条 `INSERT ... SELECT FROM (VALUES ...)`，`MAX(id)+1` 每行重复求值全撞主键（坑 56）。
4. **回归期 4 处列宽**（坑 38/43 同款）：表单原价 104px 裁掉 `25.0000` 末位、折扣 88px 显示 `10.0C`、交期 128px 显示 `2026-12-2:`；抽屉 620px 把「金额」整列挤出可视区且三列换行 → 抽屉 780px + 列宽重排 718px。
5. **回归脚本 3 处断言错**：抽屉显示客户名非编码、确认按钮是「确认转单」、「转订单」子串命中状态标签「已转订单」（须 `exact: true`）。

**明确不做**：部分转单 / 按行按量转、头级整单折扣、数量阶梯价与客户协议价（SAP `KONV`）、报价单打印 PDF / 邮件发送、报价版本历史、过期自动通知/自动关闭、报价→订单价格差异报表、报价参与 MRP/ATP/信用、从订单复制报价、`ensureReceivable` 的 0 金额缺陷（另开单）。

设计见 `docs/quotation-design.md`。

---

## M49 采购报价单（2026-12-22）

销售侧 M48 是「报出去」，采购侧 M49 是「问进来」——同一套报价骨架，但业务内核完全不同：**报价单是采购的比价工具，不是订单的草稿**。一张报价单 = 一个供应商 + 一批物料，选定后整单转成草稿采购订单。

**与 M48 三处刻意不同（不是照抄）**
1. **明细去重键是 `materialId@deliveryDate`**（销售侧是物料级）。坑 57 是「转单的去重键必须是目标单据校验键的超集」，采购订单本来就按「物料 + 交期」校验，报价侧照抄销售侧的物料级会把「同一物料分两批到货」直接堵死。
2. **维度是供应商不是客户**，供应商名用 `fillSupplierNames` 一次 `selectBatchIds` 回填（前端不做字典映射）。
3. **多一个 `compare` 只读接口**——横向比价才是采购报价单存在的理由，没有它这个单据就只是「手工录一遍订单」。

**另两处实现差异**：行交期留空**不兜底**（M48 兜底成报价日期；采购侧交给 `PurchaseOrderService.resolveDeliveryDate` 按 `leadTimeDays` 推算——报价单不该替订单决定到货日）；`update` 对 `validUntil` + `paymentDays` **双字段显式 set**（M48 只 set 了 `paymentDays`，`validUntil` 靠 `updateById` 把「有日期 → 空」静默改不动，坑 16 的活标本，已列入 M49-B 收尾）。

**三条规则**
- **R1 报价不产生业务副作用**：不进在途（在途 = 已审核未收 PO 差额 + 未转单 PR 量）、不碰库存、不出应付/凭证、不占供应商额度。
- **R2 有有效期**：`valid_until` NULL = 长期有效；过期**不允许提交、不允许转单**，按日期动态判定，不引定时任务、不落状态。
- **R3 转单只一次、整单转**：生成 `DRAFT` 采购订单，明细（折后单价）与账期全继承，还需在订单页提交并审批。

**与 M48 一致的部分**：金额算法 `unitPrice = price × (100 − discountRate) / 100`、`amount = unitPrice × quantity`（均 4 位 HALF_UP）；状态机 `DRAFT → SUBMITTED → APPROVED → CONVERTED`（旁支 `REJECTED` 可 reopen、`CLOSED`）；转单用 `LambdaUpdateWrapper` 条件更新 + 检查影响行数做 CAS（坑 52）。

**接口**（`/api/v1/purchase/quotations`，12 个端点）：列表（`keyword/status/onlyOpen/onlyExpired/supplierId`）、详情、新建、修改、删除、提交、批准、驳回、回草稿、关闭、转单、**`GET /compare?materialId=&validOnly=`**。权限 `purchase:quotation` + 6 个 BUTTON 码（159~165，逐条 `INSERT` 动态取号，坑 48/56）。

**比价口径**：终态（`CONVERTED`/`CLOSED`）永不参与；`validOnly=true`（默认）只回已批准且未过期的，`false` 放宽到草稿与在审；按 `unitPrice` 升序。前端「比价」抽屉里最低价绿色加粗置顶。

**真机验收**：V57 落库（权限 159~165）→ 6 张报价（含 2 行明细 425 元、20.9 元、28 元已过期、长期有效草稿）→ 转单生成 `PO20261222-001`，**订单行落的是折后价 `22.5000`（不是原价 25）**、行交期逐行继承、`payment_days=60` 继承、`source_quotation_no` 回填 → 比价 `20.9 → 22.5 → 28.0`（过期 003 与已转单 001 被排除）→ 过期单 `expiredDays=7`。

**测试**：`PurchaseQuotationTest` **23 例全绿**（45.5s）。累计 **53 类 / 474 例**。首轮 22 绿 1 红是测试自身算错（`3×10+5×9=75` 写成 85），非代码缺陷。

**浏览器回归**（`e2e/m49-check.mjs`，**49 项全 OK**）：侧栏入口、列表 8 列、两个布尔筛选、比价抽屉（`validOnly` 行数差异 + 最低价置顶）、详情抽屉、新建（`40×87.5% = 35.0000` / ¥105）、提交→批准→转单、订单页「来源单号」列、0 `pageerror`、0 接口 `code≠0`。

**交付中的真问题（4 个，都是真缺陷或真踩坑）**
1. **详情接口漏回填供应商名**：`page` 调了 `fillSupplierNames`、`detail` 忘了，抽屉里显示 `2132283858350010369`。修法：`detail` 同样回填。**凡在实体上挂 `@TableField(exist=false)` 的展示字段，每个出口（page / detail / 导出）都要过一遍**。
2. **过期报价仍渲染「转采购订单」按钮**（`disabled` 但存在，用户会反复点）：改成过期不渲染，只留「请回到草稿改有效期或重新报价」。与 `canClose` 一脉相承——**不渲染点了必被拒的按钮**。
3. **比价抽屉 720px 装 9 列，最后三列被挤出可视区**（坑 43）：抽屉 1000px + 列宽按总和反算。中途两次栽在「按表头宽度算列宽」：折扣 64px 让 `5.00%` 的 `%` 掉第二行、原价 74px 把 `22.0000` 折成 `22.000/0`——**定宽列要按最长值算**。
4. **采购订单页加「来源报价」列把「已开票」挤成「已开」**：两列来源并存占 296px。改成**一列「来源单号」150px**（一张订单只有一个来源，PR 可点击跳转、PQ 灰色显示），合并后总宽比加列前还省 84px。

**明确不做**：RFQ 两层结构（一张报价单 = 一个供应商）、税率/含税价（采购订单是不含税模型）、数量阶梯价与供应商协议价、MOQ/装箱率、部分转单、报价参与 MRP/在途、降本分析报表、打印 PDF/邮件、版本历史、过期自动通知/关闭、从 PO 复制报价、开放平台读写接口、供应商信用/黑名单校验。

设计见 `docs/purchase-quotation-design.md`。

## M49-B 收尾小修（2026-12-22）

M49 交付时列出的三处已确认缺陷，全部修掉并各带回归。

**① 可空字段清空在 `updateById` 下静默失效（坑 16 的两个新活标本）**
- `SalesQuotationService.update`（M48）只对 `paymentDays` 显式 set，`validUntil` 从「有日期」改成「长期有效」、`remark` 从有值改成空，都改不动。
- `PurchaseQuotationService.update`（M49）漏了 `sourceRequisitionId/No` 与 `remark`——「选了来源请购→清掉」「备注清空」同样无效。
- 修法：两处都把全部可空列写进 `LambdaUpdateWrapper` 显式 set（M49 那条还顺带补了 `updatedTime/updatedBy`，坑 37）。
- **判据**：写完 `entity.setXxx(req.getXxx())` 后要问一句「这个字段用户能不能改成空」；能，就必须再进 wrapper。

**② 库存流水类型名两处各自维护，都缺 `COST_ADJ` 与六个状态转移（坑 39 同源）**
- `views/inventory/Stock.vue`（`TRANS_LABELS`）与 `views/base/Batch.vue`（`TRANS`）各有一份 12 项映射，真机 `COST_ADJ` 6 笔、`QC_TO_UN` 14 笔、`UN_TO_QC` 12 笔、`QC_TO_BLOCK` 2 笔全部显示成原始码。
- 修法：抽出 `src/utils/inventoryTrans.ts`（19 项全集 + `transLabel()` 兜底），两页改为引用。**同一张字典在两个页面各写一份，迟早各缺一半**——新增流水类型只改这一处。

**③ 售价 0 的销售出库审核必失败（0 元应收）**
- `SalesDeliveryService.markApproved` 把「生成应收」嵌在「有凭证分录」分支里；售价 0、成本 > 0 时成本分录照记，`arapService.ensureReceivable(amount=0)` 以 `10001 应收客户或金额无效` 抛错，**整单审核回滚**——赠品/样品/零价补发永远发不出去。
- 修法：凭证照记（成本必须结转），应收**只在 `revenueTotal.signum() > 0` 时生成**。0 元应收既还不了款，也会让账龄表长期挂零（与坑 45「0 金额不要塞给下游」同源）。
- 真机复验：`SO20261222-017`（2 × ¥0，成本 ¥9）→ `SD20261222-003` 审核通过 → `PZ20261222-007` 只有 `借 6401 18 / 贷 1405 18`，无 1122/6001，`fin_receivable` 0 行，库存照减 2。

**测试**：`QuotationTest` 18→19 例（新增「可空字段清空生效」，同时锁 `validUntil`/`paymentDays`/`remark` 三个字段）、`PurchaseQuotationTest` 23 例（原用例扩到来源请购 + 备注四个字段）、新增 `ZeroPriceDeliveryTest` 2 例（0 售价 → 只有成本分录、无应收；正价 → 应收 + 两组分录不变）。三批 **44 例全绿**。累计 **54 类 / 477 例**。

**浏览器回归**（`e2e/m49b-check.mjs`，**11 项全 OK**）：库存流水抽屉显示「成本重估」、显示「非限制转质检/质检转非限制」、两处都不再出现原始码；采购报价单 `PQ20261222-004` 设 `2027-01-31` → 列表显示日期 → 清空 → 列表回「长期有效」且无残留。截图 `docs/images/m49b-trans-label.png`。

## M50 应收应付账龄表（2026-12-22）

**先说结论：这不是「补一张缺失的报表」，而是「把一张早就存在但三处口径全错的报表改对」。**
写设计时 grep 才发现 `yichen-erp-report` 早就有 `AnalysisService.aging` + `GET /api/v1/reports/aging` + 前端 `Analysis.vue` 第一个 tab。

**三处口径错（每一处都能让报表看起来对、数字全错）**
1. `WHERE status IN ('OPEN','PARTIAL')` + `amount − settled_amount`（**当前值**）→ 传任何历史截止日，返回的都是「今天没结的部分按历史日期分档」，时点重放根本不存在；
2. 按**逾期天数**（`asOf − dueDate`）分档，而账龄表该按**账龄天数**（`asOf − bizDate`）分档，这是用友/金蝶/SAP 的共同语义；到期日为空的单据直接落「未到期」；
3. 只有 `created_time`、没有业务日期 → 月末出库、次月审核的单据凭空少 30 天。

**方案：不新建页面，把那张表做对**
- 口径全部搬进 finance 的新 `AgingService`（`yichen-erp-finance`），report 侧 `AnalysisService.aging/agingDetail` 变成薄委托，删掉 report 的 `AgingResponse`/`AgingRow` 两个 DTO 与全部旧实现（含 `newRow`/`addBucket`/`customerNames`/`supplierNames` 及随之无用的 4 个 mapper 字段）；
- 接口仍是 `GET /api/v1/reports/aging`（扩展 7 个参数）+ 新增 `GET /api/v1/reports/aging/detail`，权限仍用 **`report:analysis`**——不换权限码，就避开了「改路由 + 改手写侧栏菜单 + 补角色授权」三处（坑 49）；
- 前端**不新建页面**，重写 `Analysis.vue` 的账龄 tab。
- 中途一度在 `ArapController` 里加了 `/finance/aging`、`/finance/aging/detail`，随即判定「两套端点 = 两个页面两个数字」而删除；`AgingService` 保留。

**八条口径（最容易被改坏，已写进设计 §6）**
1. **账龄天数与逾期天数是两个数**：分档用账龄、逾期单列（`maxOverdueDays` 取未结行最大值）；
2. 只统计 asOf 时点**未结清**的行；
3. 已核销靠**核销流水重放**：`settle_date <= asOf AND (status <> 'REVERSED' OR COALESCE(reversed_date, updated_time::date) > asOf)`，**不能读 `settled_amount`**；
4. `amount` 无历史，历史时点显示当前金额（已知近似，§10 风险 1）；
5. `biz_date` 为 NULL 回退 `created_time::date`；
6. 分档边界含上界（30/31/60/61/90/91），**四档之和恒等于未结合计**；
7. **不做 join**（租户拦截器给 join 每张表拼 `tenant_id` 会歧义），一律「单表取行 → 按 id 批量取关联 → 内存归集」，`IN` 按 500 分片；
8. 合计是**当前筛选结果的合计**（被 keyword/minOutstanding/onlyOverdue 滤掉的行不计入）——这条与 M40「汇总一律全量」**相反**，接口注释里写明防止后人按坑 41 改坏。

**迁移 `V58__ar_ap_aging.sql`**：`fin_receivable.biz_date` / `fin_payable.biz_date` / `fin_settlement.reversed_date` 三列 + 2 个索引 + 历史用 `created_time::date` 回填。写入侧同批改：`ArapService.ensureReceivable/ensurePayable` 落 `bizDate`（缺省 `now()`），`SalesDeliveryService` 传 `delivery_date`、`PurchaseReceiveService` 传 `receive_date`，`reverseSettlement` 同一次 update 写 `reversed_date`，`ArapCreateRequest` 加 `bizDate`。

**新增 SPI**：`common.spi.PartnerDirectory` + `PartnerRef`（`TYPE_CUSTOMER`/`TYPE_SUPPLIER`、`load(type, ids)` 批量回填、`search(type, keyword, limit)` 服务端过滤），base 侧 `PartnerDirectoryImpl` 实现。finance 不依赖 base，符合模块间不互相依赖；写法按「多实现要遍历」（坑 53）用 `ObjectProvider.orderedStream()`。

**顺带修掉一个既有缺陷（不是本次引入）**：跑 `PaymentTermTest` 时 `missingCustomerFallsBackToThirty` 报「客户不存在」——M47 的 `SalesCreditService.assertAllowed` 无条件 `requireCustomer`，把 M38 要求的「客户已归档 → 账期退 30 天、出库照常」彻底堵死（`SalesDeliveryService:261` 无条件调它）。修法：`assertAllowed` 先查客户，查不到记 info 日志并 return（跳过信用管控）；预检 `check()` 仍要求客户存在。**这说明 M47/M48/M49 三轮回归都没覆盖 `PaymentTermTest`。**

**真机验收（全部通过）**
- `V58` 执行成功（`now at version v58`，0.089s）；
- 应收 `outstanding = 2610` 与 `SELECT SUM(amount - settled_amount) ... status<>'SETTLED'` 的 **2610.0000 / 17 行**完全一致；应付 `62115.3` 与 SQL **62115.3000 / 21 行**一致；
- 四档和恒等于未结合计（两边都是 2610 / 62115.3）；
- `keyword=鑫达` → 只回鑫达五金厂（60406）；`basis=DUE_DATE` → 应收分档变成 `0-30 1710 / 31-60 800 / 61-90 100 / 90+ 0`，四档和仍 2610；
- `asOf=2026-12-01` → 0 行（那些单 `biz_date` 都晚于 12-01）；`asOf=2027-01-01` → `10001 截止日不能晚于今天`；
- 明细 `CUST-001` 返回 3 行，可见「账龄 1 天 / 逾期 52 天」「账龄 1 天 / 逾期 67 天」——**正是「账龄≠逾期」的真实样本**。
- 注意：真机历史行的 `biz_date` 是 V58 用 `created_time::date` 回填的，所以全挤在 0-30 档（回填失真，§10 风险 2 已声明），验收时不要据此判断分档逻辑错。

**测试**：新增 `ArapAgingTest` **13 例**（时点重放 / 账龄≠逾期 / 四档边界 / basis 切换 / keyword / minOutstanding / onlyOverdue / 已核销重放 / REVERSED 作废日 / 空到期日 / 空 bizDate 回退 / 合计随筛选 / 四档和守恒）；改造 `PaymentTermTest` 9 例（断言锚点从「逾期 45 天落 31-60 档」改为「逾期 45 天（不是 75 天）、账龄 105 天落 90+ 档」）。本次复跑 4 类 **39 例全绿**（`ArapAgingTest` 13 + `PaymentTermTest` 9 + `CreditLimitTest` 15 + `ZeroPriceDeliveryTest` 2）。累计 **55 类 / 490 例**。

**浏览器回归**（`e2e/m50-check.mjs`，**19 项全 OK**）：表头四档 + 「未结合计/其中逾期/最长逾期」、「四档之和 = 未结合计」（解析合计条，2610 vs 2610）、明细抽屉（含账龄/逾期/原始金额/已核销/未结、有业务日期与到期日）、切「按到期日」分档变化且请求带 `basis=DUE_DATE`、应付侧显示供应商 `SUP-*`、`keyword=鑫达` 只剩 1 行、「只看逾期」4 行→1 行且每行逾期 > 0、0 `pageerror`、0 接口 `code≠0`。

**回归脚本踩到的两个坑（写脚本时才暴露）**
- `el-radio-button` / `el-checkbox` 点 `input` 会被 `span.el-radio-button__inner` 拦成 `intercepts pointer events`，必须点 `__inner`；
- `Analysis.vue` 三个 tab 的表体**都在 DOM 里**（`v-show`），`.el-table__body tbody tr` 会数到别 tab 的行（「关键字只剩一家」数出 12 行、「只看逾期」里混进别的列），必须 `.el-table__body:visible`——这是坑 33 的同族问题。

**明确不做**：分档区间可配置、坏账准备、净额抵扣、按业务员/项目分组、快照表、与 1122 科目对账、CSV 导出、快捷区间。

设计见 `docs/ar-ap-aging-design.md`。

---

## M51 利润表（损益表）（2026-12-22）

**动机**：三大报表里资产负债表（M35）、现金流量表（M36）都有，唯独利润表是半成品——`/finance/reports/profit` 只算 `6001 − 6401` 毛利 + 读 `4103` 本年利润，4 张卡、没有表格；而 `6602 管理费用`（17 笔折旧凭证）、`6711 营业外支出`（报废）已经记账却不进报表，**「毛利」不是利润**。

**三个决策（升级而非新建）**：① 升级现有页面/接口，不新增路由、菜单、权限码（避免坑 62 两套数字并存）；② V59 补 10 个准则常用损益科目，让报表行不再永远「科目不存在」；③ 未映射损益科目合并成一行「其他损益（未映射）」**计入营业利润**并返回明细 + 黄条。

**报表结构（21 行固定，缺科目显示 0）**：营业收入（6001+6051）→ 其中主营/其他 → 减营业成本（6401+6402）→ 其中主营/其他 → 税金及附加 6403 → 销售 6601 → 管理 6602 → 研发 6603 → 财务 6604 → 加其他收益 6117 → 投资收益 6111 → 资产处置收益 6115 → 其他损益（未映射）→ **二、营业利润** → 加营业外收入 6301 → 减营业外支出 6711 → **三、利润总额** → 减所得税费用 6801 → **四、净利润**。

**八条口径（设计 §6，最容易被改坏）**：① 期间**发生额**表不是余额表（收入贷−借、费用借−贷，红字天然扣减）；② **必须排除 `PERIOD_CLOSING` 结转凭证**，且 `FinanceService.subjectBalance()` **不排除**它（资负表余额口径需要），所以新服务自己查凭证行、**不复用 `subjectBalance`**；③ 「本期」`[from,to]` 与「本年累计」`[1/1,to]` 是两个独立查询，共用私有 `sumByRange`；④ 三个小计**由行项目加总**，不各算一遍；⑤ 营业收入 = 6001+6051、营业成本 = 6401+6402；⑥ 行数固定 21；⑦ 未映射兜底并计入净利润（否则和 4103 对不上）；⑧ `4103` 不参与计算，只作测试交叉校验。

**实现中自主发现并同批修掉的两个真缺陷（比报表本身更重要）**

- **结转损益会把在制品转走**：`ProfitTransferService` 范围是 `category IN ('INCOME','EXPENSE')`，而 5001/5002 生产成本**也是 EXPENSE**。月末结转会把在制品余额结进 4103 → 5001 归零、下期完工入库贷方变负、资负表不平。改成**判据「科目编码 6 开头」**，`ProfitTransferTest` 断言同步改为「5001 保留 100、4103 = 400」。
- **资负表的在制品被并进本年利润、存货行又不含在制品**：只要有在制品，资负表必不平（差额=在制品余额）。`BalanceSheetService` 改为「存货 = 1405+5001+5002」「损益判据 = 编码 6 开头」「新增 `isCostSubject` 并在资产合计补加」。

**真机验收**
- `V59` 执行成功（`now at version v59`，0.041s），科目表 16 → 26 条；
- `?from=2026-12-01&to=2026-12-22`：21 行齐全，收入 2060 / 成本 798.1736 / 管理费用 −3284.5574 / 净利润 4546.3838 / `balanced=true`；
- **净利润累计 −7520.0097 与 SQL 全损益「贷−借」−7520.0097 完全一致**；
- **排除结转的必要性实证**：同一 SQL 截至 12-31，排除结转 = −7520.0097，**不排除 = +439.1977**（结转一次把损益全部撞歪）；
- 4103 贷方净额 −7109.647 与净利润差 **410.3627**，查明为「12-31 结转凭证创建于 12-21 18:02，12-22 又发生销售出库/退回」，属"先结转后补业务"而非缺陷——反而印证利润表读发生额永远实时、4103 只在结转那刻定格。

**测试**：新增 `ProfitStatementTest` **13 例**（空账套结构 / 毛利 / 管理费用进营业利润 / 营业外支出到利润总额 / 本期与累计两区间 / **结转前后逐行不变** / 红字冲销 / 主营+其他业务 / 未映射兜底 / 小计=明细加总 / 净利润=4103（干净库）/ 参数校验 / **在制品不进利润表且资负表仍平**）；改造 `ProfitTransferTest` 4 处、`OpeningBalanceTest` 1 处（顺带修掉「截止日取月末 → 被新校验拒」）。本次复跑 **13 类 148 例全绿**。累计 **56 类 / 503 例**。

**浏览器回归**（`e2e/m51-check.mjs`，**20 项全 OK**）：21 行、三个小计行有高亮背景、「其中」缩进 18px、5 张指标卡含毛利率/净利率、卡片与行值自证一致（毛利=收入−成本、净利润行=卡片）、切「本年」后本期列=累计列且请求带 `from=2026-01-01`、无未映射时不显示黄条、页脚写明排除结转口径、日期框自动填本月。

**两个前端坑（只有真跑浏览器才发现）**
- `el-date-picker` 挂载时用 `v-model` 回写一次，会把代码里刚设好的区间清成 `null` → 首屏请求丢 `from/to`。修法：`quick()` 算出区间后**显式传给 `load(next)`**，不依赖当前 `v-model` 值。
- 快捷区间取「月末/年末」会晚于今天，被后端「截止日不能晚于今天」直接拒 → **一进页面就报 10001**。修法：`cap()` 把区间上界截断到今天。

**真机两个数不是缺陷（避免误判）**：管理费用 −3284.5574 是 12 月盘点盘盈/库存修正都记在 6602（盘盈远大于盘亏，M42 的科目选择）；净利率 220.70% 是分母 2060 太小所致，算式无误。

**明确不做**：行项目可配置/模板表、上年同期与环比、按部门/项目/产品线出损益（COPA）、每股收益与其他综合收益、持续经营/终止经营分层、导出 Excel/PDF、新增权限码/菜单/路由。

设计见 `docs/profit-statement-design.md`。

---

## M52 现金流量表（间接法 / 净利润调节表）

**动机**：M36 只有直接法。准则要求主表用直接法、附注用间接法（《企业会计准则第 31 号》），SAP / Oracle / 用友 / 金蝶 / Odoo 都是两种并存。而且间接法能把「净利润为什么没有变成现金」逐项拆开，正好补上 M51 利润表的另一半。

**做法**：不新建页面、不新建接口、不加权限码——`GET /reports/cash-flow` 的返回体加一段 `indirect`，前端 `CashFlow.vue` 加「直接法 / 间接法」双 tab，路径与 `fin:report` 权限都不变（避开坑 49 的三处改动）。

**核心公式（不倒挤）**
```
经营活动净额 = 净利润 + Σ(经营类、非现金、非损益科目的 贷−借)
```
推导：一张凭证 `Σ借 = Σ贷`，科目分「现金 / 损益(6 开头) / 其他」→ `Δ现金 = 净利润 + Σ其他(贷−借)`；再把「其他」拆成经营类 K 与投资筹资类 I，利用「含现金凭证里投资筹资净额 = −Σ_I(贷−借)」，即得 `经营净额 = 净利润 + Σ_K`。因为不靠「直接法净额 − 已列项」倒挤，`diff` 才有真实校验含义。

**三组取数规则（最容易写错的地方）**
- **营运资本（存货 1403/1405/1406/5001/5002、应收 1122/1123/1221、应付 2202/2203/2211/2221/2241）：取全部凭证**。赊销（无现金）与收款（有现金）都是应收的真实变动，只看无现金凭证会漏掉收款，经营净额直接算错。
- **长期资产（1601/1602/1701/1702/1801）：只取无现金凭证**。现金购建与赊购设备都在 1601 借方，但前者是投资现金流、后者不是。
- **折旧行只认贷方发生额、处置行只认「1601 贷 − 1602 借」**。用 1601 净借方会把「赊购 1000 设备」算成「处置亏损 1000」，把经营净额打成负数。

**八行结构**：净利润 → 折旧摊销 → 处置净损失 → 存货减少 → 经营性应收减少 → 经营性应付增加 → 其他经营性项目 → 经营活动净额。行数固定，「本期没发生」也显示 0。

**`diff` 是诊断信息不是 bug**：`buyEquipmentOnCredit` 用例（赊购设备记进应付账款）断言 `diff = 1000`、`reconciled = false`——应付账款在经营活动清单里，设备款混进去必然把经营净额抬高。准则上要靠 `2202-01 货款 / 2202-02 设备款` 明细科目区分（本次不做）。抹平它才是错的。

**顺手修掉一个分层错误**：`ProfitStatementService.build()` 里写着「截止日不能晚于今天」。间接法复用它取净利润时，第一次跑测试 **12 例全挂在 10001**。这是接口层的业务规则误放进服务层。改成 `build(from,to,checkFuture)` 重载：接口传 `true`（行为不变），间接法传 `false`。

**真机验收**（2026-12-01 ~ 12-22）
```
一、净利润                       4,546.3838
  加：折旧摊销                        0.0000
  加：处置长期资产净损失                 0.0000
  存货的减少                    −63,891.6838
  经营性应收的减少                 −1,810.0000
  经营性应付的增加                 61,247.8000
  其他经营性项目的变动                  0.0000
经营活动产生的现金流量净额               92.5000
```
直接法经营净额 **92.5000**、间接法 **92.5000**、`diff = 0.0000`、`reconciled = true`、`otherDetail = []`。
**注意存货/应付比手工 SQL 少 514.5**：手工 SQL 忘了排除 `OPENING` 期初凭证，服务排除了——期初灌余额不是本期业务，服务的结果才对。

**测试**：新增 `CashFlowIndirectTest` **12 例**（空账套结构 / 纯现销 / 赊销未收款 / 赊销+收款 / 采购未付款 / 现购 / 计提折旧 / 报废资产 / **赊购设备锁定 diff** / 现金购建 / 排除结转 / 排除期初）；回归 `CashFlowTest` 10、`ProfitStatementTest` 13（`paramValidation` 增一条 `checkFuture=false` 放行）、`OpeningBalanceTest` 8、`ProfitTransferTest` 8、`BalanceSheetTest` 8、`YearClosingTest` 10——**本次 7 类 69 例全绿**。累计 **57 类 / 515 例**。

首次跑 12 例全 `CannotGetJdbcConnection`，是同机 `jxf-cloud` 并发跑 surefire（坑 50），等对方退出重跑即全绿。

**浏览器回归**（`e2e/m52-check.mjs`，**18 项全 OK**）：两 tab 都在、间接法固定 8 行、8 个关键行名命中、小计行 `grand-row`、净利润 4546.38、经营净额 92.50、勾稽条「¥92.50 · ¥92.50 · 差额 ¥0.00」、绿标「与直接法一致」、黄条 0 个、页脚「不做倒挤」、切回直接法仍有三节。

**顺手修掉的前端隐患**：`setThisMonth()` 原来只设 `range` 再 `load()` 读 `range`，与 M51 撞过的「date-picker 挂载回写 v-model 把初值清空」同型。改成先算出区间、赋值后再**显式传给 `load(next)`**。

**明确不做**：行项目可配置、按部门/项目出间接法、应付账款按货款/设备款拆明细科目、上年同期与环比、导 Excel/PDF、新增权限码/路由/侧栏菜单、独立接口或独立页面。

设计见 `docs/cash-flow-indirect-design.md`。

## M53 会计科目体系补全（V60，2026-12-22）

**为什么做**：M52 收尾时给了两个候选（科目体系补全 / 期初余额按科目细化），选前者——先补科目再动期初，否则「补了科目但期初灌不进去」要返工。

**真机现状（动手前）**：只有 **26 个科目**。资产端**连 `1403 原材料` 都没有**（只有 1405 库存商品），而 MES 清单生产的采购/领料/退料必须让原材料和库存商品分开挂；负债端只有 2202 应付账款，缺 2211 应付职工薪酬 / 2221 应交税费；权益缺 4002 资本公积 / 4101 盈余公积。资产负债表 `ROWS` 也只有 8 行明细，准则格式是流动 8 + 非流动 6 + 流动负债 8 + 非流动负债 3 + 权益 5。

**范围（D1）**：只补「科目 + 报表映射」，**不补业务写入方**。新科目余额恒 0，要动余额得手工凭证或期初录入；业务侧接预付/工资计提是独立需求（否则「补科目」会膨胀成一次全面业务改造）。

**不做多级科目（D2）**：父子科目要同步动唯一索引、余额逐级汇总、报表前缀匹配、下拉分组四处，且本项目没有科目管理页面。`code` 是 `VARCHAR(32)`，将来要分层可用 `1002.01` 表达。

**三段 `section` 不动（D3）**：`section`（ASSET/LIABILITY/EQUITY）承载左右分栏、`signed()` 方向计算与 `sumByCategory` 合计口径，只加纯展示字段 `subSection`（CURRENT / NON_CURRENT / EQUITY）。

**落地**
- `V60__chart_of_accounts.sql`：补 **22 个科目**到 **48 个**（资产 17 / 负债 9 / 权益 5 / 收入 5 / 支出 12；5 开头成本类 3 个在 EXPENSE 内，见坑 66）。照 V59 范式：动态取号 `(SELECT COALESCE(MAX(id),0)+1)`、一行一条 `INSERT ... WHERE NOT EXISTS(code)` 幂等。
- `BalanceSheetService.ROWS` 重写为 **25 行明细 + 4 小计 + 4 总计 = 33 行**（资产流动 7 / 非流动 4、负债流动 7 / 非流动 2、权益 5）；`RowDef` 四字段 `(section, subSection, name, codes, withProfitAndLoss)`；分组结束插 `summary=true` 小计行（权益段不插，避免与总计同名）；新增 `subSectionsOf` / `subSummaryName`。
- `BalanceSheetRow` 只加 `subSection`（`summary` / `total` / `level` 原本就有，`summary` 的注释本来就写着「保留给『流动资产』这类分组」——复用它，不新造 `kind`）。
- 前端 `BalanceSheet.vue`：`withGroups()` 返回 `Block[]`（`kind: 'group' | 'row'`），三档 class `tr.group` / `tr.summary` / `tr.total`，`SUB_TITLE` 映射 CURRENT→流动资产 / NON_CURRENT→非流动资产。

**现金流归类（D6，最容易配错的地方）**：`CashFlowService.classify` 是「单一 item + 带符号金额」，**双向科目配单项一定把一边算反**（借入与偿还准则要求分行列示）。所以 2001 短期借款 / 2201 应付票据 / 1121 应收票据 / 1221 其他应收款 / 2241 其他应付款 / 2501 长期借款**只配 `cash_flow_category`、`item` 留空** → 进直接法 `unmapped` 提示（余额恒 0，正常碰不到）。方向单一的才配 item：1123 / 1403 → 购买商品接受劳务支付的现金，2211 → 支付给职工，2221 → 支付的各项税费，2203 → 销售商品收到的现金，1604 / 1701 / 1702 → 购建固定资产…，4002 → 吸收投资收到的现金，5101 → 购买商品…

**三条测试守卫**（`ChartOfAccountsTest` 10 例）
1. **种子科目全集 ⊆ ROWS 覆盖集**（`unmapped` 为空）；
2. **每段明细之和 == 该段分类合计**；
3. **双向科目不得配单一 item**。

②能成立的原因是**全量覆盖而非算法相同**：`sumByCategory` 是全量口径、`diff` 用两个全量值相减，所以「V60 加了科目却没同批改 ROWS」的后果不是报错，而是**表不报错但钱不知道在哪一行**（`unmapped` 还会立刻列出 22 个 0.00 的未归集科目，看起来像故障——这就是 D4/D5 必须同批落地的理由）。

**实现中由测试暴露的三个真实缺陷**
1. **行数算错**：`emptyLedgerStillReturnsStructure` 断言 28 行、实际 33 行。资产明细是 11 个（流动 7 + 非流动 4）不是 8 个。设计文档 §5.3 同步改对。
2. **V60 的 UPDATE 0 行命中**：第一版写 `WHERE cash_flow_category='OPERATING' AND cash_flow_item IS NULL`，但 **V59 只种了 `category`，没种 `cash_flow_category`**（真机 6601/6602/6603 该列是 NULL），条件不满足。改成一起设两列，只保留 `cash_flow_item IS NULL` 做幂等判据。
3. **流动资产合计算错**：断言 11000、实际 8000（忘了 1002 的贷方 3000 是负数）：`−3000 + 3000 + 8000 = 8000`。

**回归时踩到的隔离缺陷（已记坑 74）**：单跑 `ChartOfAccountsTest+BalanceSheetTest` 全绿，8 类批量跑报 `expected: <48> but was: <49>`。多出来的 1 个是 `ProfitStatementTest` 造的 `6999 测试未映射费用`，而 `fin_account` 在 `KEEP_TABLES` 里跨类不清。修法是断言前排除 `TEST_ONLY_CODES`（**用精确编码，不用前缀 `69`**——会误伤将来可能种的 6901），并用 `-Dsurefire.runOrder=reversealphabetical` 让 `ProfitStatementTest` 先跑，真正验证污染修复。

**真机验收**（2026-12-22）
```
33 行 = 25 明细 + 4 小计 + 4 总计        unmapped = 0        diff = 0.0    balanced = true
资产合计      82,227.7903
负债合计      89,747.8000
权益合计      −7,520.0097    （= M51 利润表净利润，一致）
负债+权益     82,227.7903
流动资产       76,727.7903 （货币资金 2,092.5 + 存货 10,310 + 应收 64,325.2903）
非流动资产      5,500.0000
流动负债      89,747.8000        非流动负债 0
```

**浏览器回归**：`e2e/m53-check.mjs` **55 项全 OK**。首次 51/4，4 个 FAIL 是**脚本自己的行数统计 bug**（用文本过滤 `!t.match(/合计/)` 把分组标题行算进了明细）——改成按 class 四类计数（`group` / `summary` / `total` / `detail`）后全绿。关键断言：5 个分组标题、4 个小计行、资产 11 明细 / 负债权益 14 明细、三向勾稽（流动+非流动=合计）、存货行 codes 含 1403/5101、资产合计 82,227.79、本年利润 −7,520.01、无 pageerror/console error/api 非 0。

**明确不做**：多级科目（父子）、业务侧接入预付/工资/税费自动记账、现金流 item 按借贷方向拆两列、科目管理页面、期初余额下拉按 category 分组、辅助核算（部门/项目/客户）、外币核算、数量金额式明细账、以前年度损益调整（7101）、现金流量表按季对比。

设计见 `docs/chart-of-accounts-design.md`。

## M54 库存期初单（V61，2026-12-22）

**为什么做**：M34 期初余额只覆盖「科目级余额」，`docs/opening-balance-design.md` §7 把两块留给后续：期初库存数量/批次、期初往来明细。其中期初库存是**阻塞性缺口**——新账套灌不进库存，第一张出库单/领料单直接 `30001 库存不足`，唯一入口是 M42 的手工修正（单条、会记「借 1405 / 贷 6602」把期初当损益吃掉利润、明细账分不清期初与业务）。期初往来明细不阻塞，缓做。

**核心决策（D1–D12，详见 `docs/stock-opening-design.md`）**

| # | 决策 | 为什么重要 |
|---|------|-----------|
| D1 | 不建表：期初 = 一批 `inv_transaction`（`trans_type=OPENING_IN`、`biz_type=STOCK_OPENING`、`biz_no=期初-yyyy-MM`），台账由 `InventoryService.increaseTx` 累加；一个账套一张期初单，重复保存 = 全量重建 | 期初不是「另一种库存」，它就是库存的来源之一；建独立表会让台账、明细账、估值表三处都要认第二套数据源 |
| D2 | 期初单**不出凭证** | 对方科目可能是实收资本 / 股东投入 / 其他应付款，只能用户在期初凭证里定；推论：`OPENING_IN` **绝不进** `BOOKED_TRANS_TYPES`，否则与期初凭证双计 |
| D3 | 对账只看总额：`Σ期初单金额` vs 期初凭证 1403+1405 借方净额，差额只提示不阻止 | `base_material.category` 是中文自由文本（真机只有「原材料」「耗材」+ 大量空值），做不了物料→科目自动映射 |
| D4 | 期初日 = 启用期间首日 − 1 天 | 与 M34 期初凭证同一天，两边才是同一时点 |
| D5 | 单价空 → `purchase_price`，再空按 0；金额 = 数量×单价 HALF_UP 4 位 | 期初不该逼用户填单价，也不该因缺成本价拒绝 |
| D6 | 批次空 → `DEFAULT` | 与 `InventoryService.BATCH_DEFAULT` 一致 |
| D7 | 期初日之后该物料已有业务 → 拒绝重建（`30002`，点名笔数） | 重建会改写这些物料的成本起算点 |
| D8 | 明细唯一键 `(materialId, warehouseId, batchNo)` | 与 `uk_inv_stock` 同键，否则重建时同一桶会被加两次 |
| D9 | `InventoryCostService` 存货科目改集合 `{1403,1405}` | M53 补了 1403 后，单认 1405 会让原材料期初显示「莫名不平」（坑 66 同源） |
| D10 | 权限 `inv:opening` + `inv:opening:write`，菜单/路由/手写侧栏三处同批（坑 49） | — |
| D11 | 跨模块走 SPI + `common/OpeningPeriod` | inventory 不依赖 finance；期间换算只留一处 |
| D12 | 期初日单独补一条日结快照 | `capture(date, m)` 写的是**当前台账值**，`backfill` 按 `created_time` 回放——期初两条都不适用，只能落库后按「此刻台账=期初值」直接 capture |

**实现期三个真实缺陷（都是真机/测试才暴露的）**

1. **对账恒等式要两侧都扣期初**：`selectValuation` 不按流水类型过滤，期初流水会进 `totalAmount`；只在总账侧扣 `openingGlBalance`，`variance` 会凭空多出期初金额。真机实证：灌 1500 期初后 `variance` 从 −896.2 变 −2396.2。修法：`selectValuation` 加 `opening_amount` 列 → 单列 `openingInvAmount` → `variance` / `unbookedAmount` 都按「本期业务净额」算。修完真机仍是 −896.2，与加期初前逐位一致。
2. **「今天」的快照是副作用**：`increaseTx` 会 `capture(now())`，期初落库后快照表会出现「期初日 + 今天、中间全空」。新增 `StockDailyService.clearSnapshots(date, materials, keep)` 清掉。
3. **D7 守卫不能数全库**：第一版按 `transTime > openingDate` 统计全库，真机首次保存 `laterTxCount = 219`，「重建期初」按钮对任何账套永久禁用。改成按「期初涉及的物料」限定 → 真机 0，并补用例 `otherMaterialBusinessDoesNotBlockRebuild`。

**落地文件**：见 `docs/stock-opening-design.md` §10.1（17 个文件）。要点：`V61__stock_opening.sql`（动态取号，落地 id 166/167）、`common/OpeningPeriod`、`common/spi/StockOpeningGlPort`、`finance/StockOpeningGlAdapter`（`STOCK_SUBJECTS` 单一来源）、`report/InventoryCostService`（存货科目集合 + `OPENING_IN→期初入库` 中文名，坑 39）、`inventory/StockOpeningService`（`view` / `save` / 重建守卫 / `retroactTransTime`）、`ui/views/inventory/Opening.vue`。

**真机验收（2026-12-22）**：测试物料 `M54-QC-MAT`（采购价 10）+ 仓 `M54-QC-WH`，两行 → `totalQty 150` / `totalAmount 1500`（第二行单价留空回退 10、批次落 `DEFAULT`）、`laterTxCount 0`、台账 2 桶、流水 2 条 `trans_time=2026-11-30 00:00:00`、快照只有 `2026-11-30` 一条、明细账两行「期初入库」、期初单 0 张凭证、估值表 `totalAmount` 66071.05→67571.05 而 `bookedAmount` 不变、`openingInvAmount=1500`、`unbookedAmount=0`、`variance=bookedVariance=−896.2`。验收后清理测试物料/仓库，回到基线。

**测试**：`StockOpeningTest` **16 例**全绿；受影响的 8 类 84 例全绿（`StockOpeningTest` / `InventoryCostLedgerTest` / `StockAdjustVoucherTest` / `StockDailySnapshotTest` / `ProductionVoucherTest` / `CostAdjustTest` / `OpenApiCostTest` / `OpenApiProductionCostTest`）。

**浏览器回归**：`e2e/m54-check.mjs` **30 项**全绿（侧栏入口、顶部文案、只读 5 个数字、差额警示、批次显示、重建按钮、编辑回填（批次/数量/单价必须读 `inputValue`）、增删行、原值重存、无前端错误）。

**明确不做**（设计 §9）：期初往来明细、期初固定资产卡片、期初在制品/工序级、物料→科目自动映射、QC/冻结状态数量期初、期初单审批流、期初单头表/并发唯一、多账套多币种、Excel 导入。

## M55 期初往来明细（零 DDL，2026-12-22）

**为什么做**：M34 只录「科目级余额」，M54 补了期初库存，期初往来一直空着。只要期初凭证里写了 `借 1122 8,000`，就出现**三个自相矛盾的数字**：资产负债表应收账款 8,000、账龄表合计 0（读 `fin_receivable`）、客户信用敞口 0（读未清应收），而且应收页是空的、无法收款核销。老账套迁入必踩。

**核心决策（D1–D13，详见 `docs/opening-arap-design.md`）**

| # | 决策 | 为什么重要 |
|---|------|-----------|
| D1 | 期初应收落 `fin_receivable`、期初应付落 `fin_payable`，`biz_type='ARAP_OPENING'`；**不建新表** | 账龄（读 `fin_receivable`，按 `COALESCE(biz_date, created_time)` 且无类型过滤）、信用敞口（`status<>'SETTLED'`）、核销（按 `id` 取行）三处取数**零改动**就能认出期初行；建表会重犯坑 62「两套账龄给两个数字」 |
| D2 | `biz_id = 该行自身 id`（插入前 `IdWorker.getId()` 同时设 `id` 与 `bizId`） | `uk_fin_receivable_biz(tenant_id,biz_type,biz_id)` 是**行级**唯一，一账套多行期初若 `biz_id` 都填 0 会全撞 |
| D3 | **不出凭证** | 对方科目（实收资本 / 以前年度损益调整）只能用户在期初凭证里定，与 M54 D2 同构 |
| D4 | 对账按总额：`Σ期初应收` vs 期初凭证 `1122` 借方净额、`Σ期初应付` vs `2202` 贷方净额，差额只提示 | 明细与总额天然可能不一致（用户还没录对方的期初） |
| D5 | `biz_date` 可填原发票日期（不能晚于期初日），缺省期初日 | 老账套迁入不填原日期，账龄会从期初日开始算 |
| D6 | `due_date` 缺省 = `biz_date + 往来单位 credit_days`（缺 30） | 与 M38 到期日口径一致；为此给 SPI `PartnerRef` 加 `creditDays` |
| D7 | 任一行 `settled_amount > 0` → 整单拒绝重建（`30002`，点名单位与金额） | **SETTLED 也要拦**：核销单日后作废要回退 `settled_amount`，删行即成孤儿 |
| D8 | 一账套一张往来期初，保存 = 全量重建（先逻辑删旧行、再插新行，顺序不能反） | 部分唯一索引要先腾出键，否则新行撞旧行 |
| D9 | 单号 `QC-YS-001` / `QC-YF-001`，重建后从 001 起（不走 `nextDocNo`） | 避开坑 17：逻辑删除会让「当天最大单号」回退 |
| D10 | 金额必须 `> 0`、对方必须存在且未删除、`direction ∈ {AR,AP}` | 已收/已付部分不录期初，走核销 |
| D11 | 允许同一对方多行（不去重） | 一个客户多张历史发票是常态；重复保存的危害由「全量重建」兜住 |
| D12 | `invoiced_amount = 0`，期初行不可开票 | 原发票已开过，再开就是重复 |
| D13 | **零 DDL、零新权限码**：复用 `fin:opening` / `fin:opening:write`，页面加 tab | 坑 62 判据 + 坑 49（不加权限码就不必改路由/手写侧栏/角色授权三处） |

**实现期四个修正**

1. **`view()` 的期间不能取自期初凭证**：未录科目期初时 `period`/`openingDate` 全 null（测试报 `expected 2026-12 but was null`）。改为优先从往来行 `biz_no`（`期初-YYYY-MM`）反推，无往来行才回退。
2. **D7 边界（测试错、实现对）**：原测试断言「全部 SETTLED 后可重建」，改为断言被拒 `30002`。
3. **`BigDecimal` 不可变**：早版 `view.getReceivableTotal().add(...)` 静默无效，改局部变量累加后 `set`。
4. **砍掉设计里的 `/opening/arap/partners` 端点**：前端复用既有客户/供应商分页接口做 remote 搜索，少一个端点也少一份分页逻辑。

**落地文件（10 个）**：见 `docs/opening-arap-design.md` §10.1。要点：`OpeningArapRequest/View`、`OpeningArapService`（`view`/`save`/`guardSettled`/`glBalance`/`defaultDueDate`）、`FinanceController` 两个端点、`common/spi/PartnerRef` 加 `creditDays`、`PartnerDirectoryImpl` 两处构造、`OpeningArapTest` 14 例、`api/finance.ts` + `views/finance/Opening.vue`（双 tab）。

**真机验收（2026-12-22，已清理回基线）**：客户 `M55-QC-C1`（账期 45）+ 供应商 `M55-QC-S1`（账期 15），AR 8,000（单据日期 2026-09-23）+ AP 28,000 → 两个差额从 −8,000 / −28,000 归 0，`QC-YS-001` 到期日 2026-11-07、`QC-YF-001` 到期日 2026-12-15，名称回填正确；账龄表该客户 8,000 落 **61-90 档**（`maxOverdueDays 45`）；核销 1,000 → `PARTIAL`、`settledCount 1`、账龄未结 7,000 仍在 61-90 档、生成 `PZ20261222-008`；重建被拒（「已核销 ¥1000.0000」）；期间填 2026-11 被拒。清理后往来 0 行、差额回 −8,000 / −28,000、应收账龄未结合计回 2,610（4 个客户）。

**测试**：`OpeningArapTest` **14 例**全绿；回归 **115 例**全绿（`OpeningBalanceTest/ArapAgingTest/CreditLimitTest` 36 例 + `SettlementVoucherTest/SettlementReversalTest/CreditNoteTest/PaymentTermTest/PurchaseReturnTest` 58 例 + `SalesReturnTest/InvoiceVerificationTest` 21 例，分三批跑规避同机并发）。

**浏览器回归**：`e2e/m55-check.mjs` **29 项**全绿。回归期修掉一个文案缺陷：差额原样输出 `差 ¥-5000.00`（负号糊在金额上，且本地 `money()` 无千分位与 `$money` 两副面孔）→ 改 `diffText()` 报「明细少 ¥5,000.00」。

**明确不做**（设计 §9）：期初预收/预付明细、按发票号/合同号/币种分行、`invoiced_amount` 回填、Excel 导入、审批流、批次/项目辅助核算、账龄表新增「期初」列、期初固定资产卡片。

---

## M77 期间费用报销单（2026-12-25，V73）

**为什么做**：`6601/6602/6603/6604` 此前只能从采购发票、折旧、委外、制造费用这些**派生**路径进账，差旅/办公/招待/运费报销没有单据可立——这是财务侧最后一块「手工录费用」的空白（先按 `docs/inventory-booked-scope-design.md`/`voucher-gap-reconcile-design.md` 排除掉两个已定案项，确认才动手）。

**设计**：`docs/expense-claim-design.md`（10 节 / D1–D14）。两条关键取舍：
- **凭证日期取 `claim_date` 而不是审核日**：费用所属期与审批时点解耦（对标 SAP FB60 的 `BLDAT`），跨月审批不会把 12 月的差旅记进 1 月。
- **贷方三选一封闭**：`UNPAID → 2241`（审核挂账、之后单独付款，付款是第二次记账 `EXPENSE_PAYMENT`）、`CASH → 1001`、`BANK → 1002`（审核即付清，`paidDate = claimDate`）。既不挂账也不付现的第三方代付被刻意排除（没有对应科目语义）。

**真机验收改掉一处设计缺陷（重要）**：D2 原写「`category='EXPENSE'` 且 `code` 以 6 开头」，真机第一次打开建单抽屉就把 `6401 主营业务成本 / 6402 其他业务成本 / 6403 税金及附加` 列了出来——主营业务成本是存货结转的对方科目、税金及附加是税负口径，报销进去会让毛利与税负同时失真。**前缀收到 `66`**（销售/管理/研发/财务费用，会计上的期间费用段），`validate` 与 `options` 两处同改，前端提示条与 placeholder 同步，单元测试补 `6401/6403` 的反向断言（`V73` 已执行，`COMMENT` 保持原样不回头改）。

**真机 4 张单**（claim_date 2026-12-24）：

| 单号 | 报销人 | 支付方式 | 金额 | 凭证 | 状态 |
|------|--------|----------|------|------|------|
| EX20261225-001 | 张三 | 挂账 | 500（6602×2） | PZ…-001 借 6602 500 / 贷 2241 500；付款 PZ…-004 借 2241 500 / 贷 1002 500 | PAID |
| EX20261225-002 | 李四 | 银行 | 150（6601） | PZ…-002 借 6601 / 贷 1002 | PAID |
| EX20261225-003 | 王五 | 现金 | 80（6603） | PZ…-003 借 6603 / 贷 1001 | PAID |
| EX20261225-005 | 审批冒烟 | 挂账 | 120（6602） | PZ…-005 借 6602 120 / 贷 2241 120 | APPROVED |

2241 借 500 / 贷 500 净 0（挂账 → 付款闭环）。现金流量表 2026-12：**「支付其他与经营活动有关的现金」−730**（150+80+500，`V73` 给 2241 补的 `cash_flow_item` 生效）、`unmapped` 空、`balanced=true`、直接法与间接法经营净额同为 **−833.50**。

**审批接入的真机端到端验证**：真机原无 `EXPENSE_CLAIM` 规则，前 3 张单 `submit` 走「无规则一跳」直接记账、详情页没有审批记录（**这是正确行为**，`ApprovalTrace` 的 `v-if` 刻意如此）。补验：`POST /workflow/rules` 建「费用报销单审批（M77 验收）」（ALL / min 0 / 一步「财务审核」→ ADMIN）→ `test_approver` 建单提交（RUNNING / PENDING / 无凭证）→ admin 审批（**C7 禁止自审**，必须换人）→ APPROVED + 凭证 → `state` 返回 `records[1] = (第 1 步, APPROVED, 系统管理员, 票据齐全，同意)`，前端详情抽屉完整显示规则名/步骤/审批人/意见。坑 55 那「四处同批」在真机得到验证。

**测试**：`ExpenseClaimTest` **19 例**全绿（含 66 前缀反向断言、`claimDate` 未来日期、CASH 不可再付款、期间 CLOSED 停 SUBMITTED、现金流 −300/−500 累计）；相邻 6 类回归 **84 例**全绿；`ChartOfAccountsTest.TEST_ONLY_CODES` 加 `6699`（M77 造的停用科目，精确编码不用前缀，坑 74）。

**浏览器回归**：`e2e/m77-expense-claim.mjs` **36 项全绿 / 0 失败 / 0 页面错误**，3 张截图。回归期修掉两处：页面提示条还写着「只记 6 开头费用科目」（后端已改 66，前端漏改）；脚本第一版取 `.first()` 行打开详情（列表按单号倒序，拿到的是 003）且用 `getByRole('checkbox')` 点不可见的原生 input。

**明确不做**（D13）：税额拆分/进项抵扣、员工主数据表、成本中心/项目辅助核算、预支借款冲销、多人分摊、**审核后作废红冲联动**（下个里程碑）、附件影像、支付批次/银企直连、差旅标准限额、多币种、与采购发票自动对冲、Excel/图表/定时、MES 侧任何改动。

## M78 报销单红冲联动（2026-12-25，V74）

**目标**：给 M77 的「审核后不可撤销」补出口。口径与 M45 核销作废一致——**红冲不是作废**：原凭证一行不动、历史期间数字不变，红冲在**红冲当天**另记一笔反向分录（对标 SAP FB08 反向过账），单据到 `REVERSED` 终态，重开/恢复明确不做。

**迁移 `V74__expense_reversal.sql`**：`fin_expense_claim` 加 6 列（`reverse_voucher_id`、`reverse_voucher_no`、`reverse_pay_voucher_id`、`reverse_pay_voucher_no`、`reversed_date`、`reverse_reason`）+ 状态注释补 `REVERSED` + 权限 `fin:expense:reverse`（动态取号，落库 id=190）+ ADMIN 幂等授权。

**后端**：`FinExpenseClaim` 加 `STATUS_REVERSED` 与 `isReversible()`；`VoucherBizType` 加 `EXPENSE_CLAIM_REVERSAL` / `EXPENSE_PAYMENT_REVERSAL`；`ExpenseClaimService.reverse(id, reason)` 三写同事务（红冲凭证 + 6 列留痕 + 状态）+ `requireUpdated` 防并发；`POST /finance/expense-claims/{id}/reverse`。**红冲张数按 `pay_voucher_id != null` 判、不按 status**：`UNPAID` 未付款 1 张、`UNPAID` 已付款 2 张（先付款红冲、后费用红冲）、`CASH/BANK` 1 张（钱在费用凭证里就付掉了，不能凭空造付款红冲把 2241 打成借方）。**红冲凭证日期固定取今天**，反向分录「借贷互换 + 正数金额」、行序与原凭证同序（先反向借方、后反向贷方）。守卫六条：`10004` / `30002` 状态 / `10001` 原因必填 ≤200 / `30002` 原记账凭证非 POSTED / `30002` 原付款凭证非 POSTED / `30004` 期间关账（由 `FinanceService.post` 抛）。

**测试 `ExpenseClaimReversalTest` 14 例**（全绿）：APPROVED 未付款 1 张 + 留痕、PAID 挂账 2 张 + 2241 净 0 + 1002 回流、BANK/CASH 各 1 张且无 2241 行、DRAFT/SUBMITTED/REJECTED 全 30002、重复红冲 30002 凭证数不变、原因空/201 字 10001、关账 30004 且状态与凭证不变、原记账凭证 void 后 30002、原付款凭证 void 后 30002、红冲后 5 个动作全 30002、BANK 300 同期间现金流归 0、跨期间上月不变本月利润与现金回流为正、留痕 6 列齐全且原凭证仍 POSTED。相邻既有 3 类（ExpenseClaim / Ledger / ChartOfAccounts）合计 63 例全绿。

**前端** `views/finance/Expense.vue`：状态字典加「已红冲」、凭证列三段（记账号 / 付款号 / 红冲号，`show-overflow-tooltip`）、行操作加「红冲」（仅 APPROVED/PAID）、红冲弹窗（红色警告 + 必填原因，前端先拦空值）、详情抽屉「红冲记录」区块 + 「红冲不是作废」提示、审核确认文案改为「如需撤销请用『红冲』」、顶部提示条改口。**真机回归发现列宽超容器**（10 列定宽合计 1430px，凭证列被 `fixed="right"` 盖住、「挂账待付款」与「业务招待费」各折一行），重算为：单号 145 / 日期 105 / 报销人 90 / 部门 90 / 类别 100 / 支付 112 / 金额 105 / 状态 88 / 凭证 175 / 操作 320。

**真机验收**（Flyway 至 v74、`\d` 6 列齐备、权限 id=190 已授权）：

| 单 | 原状态 | 红冲凭证 | 说明 |
|----|--------|----------|------|
| EX20261225-005（120 挂账） | APPROVED | PZ-006 | 借 2241 120 / 贷 6602 120，原 PZ-005 仍 POSTED |
| EX20261225-001（500 挂账） | PAID | PZ-007（付款）+ PZ-008（费用） | 借 1002 500/贷 2241 500；借 2241 500/贷 6602 300+200 |
| EX20261225-002/003 | PAID | — | 未红冲，作「可红冲」对照 |

2241 在 4 张凭证里借 1000 / 贷 1000 净 0，1002 贷 500 / 借 500 净 0；现金流量表 2026-12「支付其他与经营活动有关的现金」−730 → **−230**，`unmapped` 空、`balanced=true`、`diff=0`。三条守卫真机实证：重复红冲 30002、原因空格 10001、期间置 CLOSED 后 30004（随后已改回 OPEN）。

**浏览器回归** `e2e/m78-expense-reversal.mjs` **27 项全绿 / 0 页面错误**，5 张截图。首轮 25 通过 / 2 失败，两处都是**断言写法问题而非功能问题**：① 「已红冲行没有红冲按钮」用「行文本里不含『红冲PZ』」判断，而凭证列本来就要显示红冲号 → 改为数按钮（只剩「详情」）；② 现金流量表负数渲染成 `(¥ 230.00)`（括号表负），正则找 `-230.00` 永远不中 → 改为在该行文本里找 `230`。回归造数：`EX20261225-007/008`（test_approver 建单 → admin 审批 → UI 红冲），终态 REVERSED 留作验收数据。

**明确不做**：部分红冲、红冲后重开/恢复、红冲走审批流、重述历史期间、批量红冲、原因代码表、MES 联动、报销单以外单据红冲。设计见 `docs/expense-reversal-design.md`。

## M79 应收票据：收票 / 托收 / 贴现 / 背书 / 拒付（2026-12-25，V75）

**目标**：`1121 应收票据` / `2201 应付票据` 与资负表两行自 V2 就在种子里，但**业务侧没有任何入口**——客户给承兑汇票时财务只能选结算方式「其他」，`settleSubject` 把 OTHER 当 1002，凭证成了「借 1002 / 贷 1122」，银行账凭空多钱、1121 永远是 0。M79 把票据做成第三种核销方式（`METHOD_BILL`），收票即记账并核销应收，其后四种处理都是终态。

**迁移 `V75__bill_receivable.sql`**：`fin_bill_receivable`（`doc_no`、5 状态 `RECEIVED/COLLECTED/DISCOUNTED/ENDORSED/DISHONORED`、收票三列、动作三列、贴现四列、背书三列、拒付三列）+ 全列 COMMENT + 2 唯一索引（`uk_fin_bill_receivable_doc`、`uk_fin_bill_receivable_bill_no`，均 `WHERE deleted=FALSE`，票号全局唯一防「同一张票登记两次」）+ 3 普通索引（status / customer / due_date）+ 给 `1121`（销售商品收到）、`2201`（购买商品支付）补现金流 item + 3 条权限（动态取号，真机落 191/192/193，ADMIN 幂等授权）。**`6604` 刻意不配 item**（M53 双向科目口径，见 AGENTS 坑 141）。

**后端**：`FinBillReceivable`（5 状态 + 2 类型 + `isActionable()`，`docNo/status/remark` 由 `BaseEntity` 提供）；`FinBillReceivableMapper.selectMaxDocNoIncludeDeleted`（坑 17）；`BillReceivableService` 五动作 + `page/detail/receivableOptions/payableOptions`；`BillReceivableController` 六端点（`fin:bill` / `fin:bill:create` / `fin:bill:action`）；`ArapService` 六处改动（`SUBJECT_BILL`/`METHOD_BILL`、`settleWithBill` 返回 `BillSettleResult`、`doSettle` 加 `billNo` 第 5 参、`postVoucherForSettlement` 摘要分流、`settleSubject` BILL 分支、`reverseSettlement` 前置 BILL 守卫 `30002` 拦在删任何行之前）；`VoucherBizType` 加 `BILL_COLLECT/BILL_DISCOUNT/BILL_DISHONOR`（背书复用 `PAYMENT`、收票复用 `RECEIPT`）；`CashFlowIndirectService.AR_CODES` 加 `1121`。

**口径**：票面 ≤ 未结应收/应付（小于 = 部分核销可以，大于 = 拒，**票据不拆**）；贴现息 `票面 × 年利率 × 剩余天数 / 360`（scale 4 HALF_UP），已到期拒、息为 0 不加 6604 行（坑 35）；动作日不得早于收票日、不得晚于今天；拒付**不回滚原核销**，另开一张 `BILL_DISHONOR` 应收（`due_date` 沿原应收、`biz_date` 取动作日，D11）；四动作共用 `fin:bill:action`；不提供 DELETE（登记错误用拒付重开）；收票不接审批流。

**测试 `BillReceivableTest` 19 例**（一次全绿）：收票→凭证与核销、票面超额 10001、部分核销、托收、重复托收 30002、贴现息与实收、已到期贴现 10001、息 0 不加行、背书抵付、背书缺应付 10001、拒付新开应收、拒付原因必填、四动作互斥、手工 BILL 核销 10001、`reverseSettlement` 拦票据核销、动作日越界、逾期筛选、现金流归集、间接法 diff 0。相邻 10 类 122 例回归中唯一红项 `ChartOfAccountsTest.legacyExpenseAccountsItemBackfilled` 由 V75 的 6604 补丁引起，撤掉后 29 例全绿。

**前端** `views/finance/BillReceivable.vue`（新建）：工具栏（关键字 / 状态 / 只看逾期 / 收票登记）+ 口径提示 + 9 列台账（到期日列含逾期红字与「逾期 N 天」tag、凭证列 `actionVoucherNo || settleVoucherNo` 且 title 同时显示两号）+ 收票登记弹窗（核销应收下拉依赖客户）+ 四动作共用弹窗（贴现含剩余天数 / 贴现息 / 实收实时预览）+ 详情抽屉「处理记录」。`api/finance.ts` 加 9 个函数，`utils/voucher.ts` FALLBACK +3，路由 +1，手写侧栏 +1（坑 49 三处），`Receivable.vue`/`Payable.vue` 核销方式字典补 `BILL`。`vue-tsc` 与 `vite build` 均通过。

**真机验收**（Flyway 至 v75；表 40 列 / 6 索引 / 权限 191-193 已授权）：4 张票走完四动作——`BR20261225-001` 托收（PZ-021）、`-002` 拒付（PZ-022 + 新应收 `YS20261225-001`）、`-003` 背书抵付 `YF20261224-002`（PZ-023）、`-004` 贴现（PZ-024，20 天 / 3.6% / 息 0.60 / 实收 299.40）。凭证分录五类全部核对正确，`1121` 余额归 **0**（收 1600 − 出 1600）；现金流「销售商品收到」1,549.40、`unmapped` 空、直接法=间接法 `diff 0`；守卫真机实证：重复托收 `30002`、`reverseSettlement` 打票据核销 `30002`。

**浏览器回归** `e2e/m79-bill-receivable.mjs` **32 项全绿 / 0 页面错误**，7 张截图。首跑 30/32，两个 FAIL 全是断言写法：① 侧栏在 `/dashboard` 读折叠菜单（坑 133 复发）→ 先展开「财务管理」；② 贴现预览用 `money()` 字符串等值比，`49.775` 的 `toFixed` 与页面差 1 分 → 改正则取数 + ±0.01 容差（坑 142）。造数走 `page.request` 直调 18080，可重复执行，真机留 `BR20261225-005/006`（`RECEIVED`）作下次回归的对照。

**明确不做**：应付票据开票侧（=M80）、票据池/质押、部分背书、部分贴现、贴现筹资归类、票据影像、票号 OCR、票据主数据表、收票接审批、DELETE 接口、无来源收票（贷 2203 预收）。设计见 `docs/bill-receivable-design.md`（§10.1 记 6 处实现偏差）。

## M80 应付票据：开票 / 到期付款 / 退票（2026-12-25，V76）

**问题**：`2201 应付票据` 与资负表那一行从 V2 起就存在，但贷方只有 M79 背书（借 2202 / 贷 1121）一条来源，**我方开票延期付款没有入口**——只能手工做凭证，于是到期日没人提醒、票号查不到、银行台账对不上、重复付款无拦截、供应商退票没有出口（手工冲应付会让账龄凭空少一笔）。

**表 `fin_bill_payable`（V76）**：单号 `BP`+yyyyMMdd+3 位、`supplier_id/name`、`bill_type`（BANK_ACCEPT / COMMERCIAL_ACCEPT）、`bill_no`、`payee`、`acceptor`、`issue_date`/`due_date`/`amount`、`status`（`ISSUED/PAID/DISHONORED`）、来源应付 `source_payable_id/no`、开票核销 `settlement_id`/`settle_voucher_*`、付款 `pay_date`/`pay_voucher_*`、退票 `dishonor_date/reason/voucher_*/payable_*` + 标准审计列；唯一索引 `(tenant_id, doc_no)` 与 `(tenant_id, bill_no)`（`WHERE deleted=FALSE`），普通索引 status / supplier / due。权限 194–196（MENU `fin:bill-payable` parent `fin:manage` path `/finance/bill-payables`、`:create`、`:action`，逐条动态取号 + ADMIN 幂等授权，坑 48/56）。**不给 6603/1012 打补丁**（D5：缺银行合约主数据，且保证金要退回/抵扣，坑 141 的反面用法）。

**口径**：开票 借 2202 / 贷 2201 并核销应付（`method=BILL_PAYABLE`、凭证 `BILL_ISSUE`）；到期付款 借 2201 / 贷 1002（`BILL_PAY`，**不经 `fin_settlement`**，D13——对方科目就是 2201 本身，没有 2202 可核销）；退票 借 2201 / 贷 2202 + 新开一张 `BILL_PAYABLE_DISHONOR` 应付（`BILL_PAYABLE_DISHONOR`，**不回滚原核销**，新应付 `due_date` 沿原应付、`biz_date` 取退票日，D11）。票面 ≤ 应付未结（部分核销可以、**票据不拆**），供应商归属必须自己校验（`doSettle` 从不校验），票号唯一，动作日不得早于开票日、不得晚于今天。两个动作都是终态，无 DELETE、无审批流、无任何反做。

**测试 `BillPayableTest` 21 例**：开票核销+凭证、票面超额 10001、应付已结清 30002、供应商不符 10001、票号重复 10001、日期非法、关账 30004 同事务回滚、部分核销 PARTIAL、付款记账、重复付款 30002、退票新开应付、退票原因必填、已退票再付款 30002、动作日边界、现金流与间接法 diff 0、`reverseSettlement` 拦票据核销 30002、基础字段四项、`payableOptions` 过滤、列表 onlyOverdue/status/keyword、摘要可反查、D11 日期口径。相邻 10 类 128 例全绿。

**前端** `views/finance/BillPayable.vue`（新建）：工具栏（关键字 / 状态 / 只看逾期 / 开票登记）+ 口径提示 + 9 列台账（到期日列含逾期红字与「逾期 N 天」tag、凭证列按状态取付款/退票号且 title 三段）+ 开票登记弹窗（供应商 → 核销应付下拉依赖供应商）+ 两动作共用弹窗 + 详情抽屉「处理记录」。`api/finance.ts` 加 6 个函数（下拉取名 `listBillPayableSourceOptions`，避开 M79 同名，坑 144），`utils/voucher.ts` FALLBACK +3（`BILL_ISSUE/BILL_PAY/BILL_PAYABLE_DISHONOR`），路由 +1、手写侧栏 +1（坑 49 三处），`Payable.vue`/`Receivable.vue` 字典补 `BILL_PAYABLE`。`vue-tsc` 与 `vite build` 通过。

**真机验收**（Flyway v75 → v76；权限 194–196 已授权）：`BP20261225-001`（12.80 银承）开票 PZ-027 → 付款 PZ-030；`BP20261225-002`（60 商承）开票 PZ-028 → 退票 PZ-031 + 新应付 `YF20261225-001`；`BP20261225-003`（108 银承）开票 PZ-029 留在已开票作基线。凭证十行方向全部核对正确；`2201` 总账 借 72.80 / 贷 180.80 / 期末 **108 贷**，资负表「应付票据」= 108 且 `balanced=true`；现金流量表「购买商品、接受劳务支付的现金」含付款 12.80、`unmapped` 空、间接法 `diff=0`；超额开票 999999 对 160 被 `10001` 拦住且不留票据；账龄里退票新应付按退票日入 0–30 桶。首版把银行票号塞进凭证摘要导致 BP 单号出现两次（坑 143），回退为「开立票据 BP… → 应付…」，票号挂台账按 keyword 搜。

**浏览器回归** `e2e/m80-bill-payable.mjs` **36 项全绿 / 0 页面错误**，8 张截图。首跑 35/36，唯一 FAIL 是现金流断言写错（`Math.abs(amount + 12.8)` 把「至少含这笔」写成等值，该行还有历史采购付款 −366.30）→ 改为「该行 ≤ −12.80 且间接法 diff=0」；同时把「资负表应付票据 = 108」改成与 2201 总账期末互校，脚本可重复执行（每次造数都会改余额）。

**明确不做**：保证金 1012 / 手续费 6603 自动记账、带息票据、展期与换票、部分付款/部分退票、票据池/质押/影像/OCR、开票接审批流、MES 联动、银行票据池接口、`PeriodCloseCheck` 新检查项、任何反做、无来源开票、银行余额校验。设计见 `docs/bill-payable-design.md`（§10.1 记 5 处实现偏差）。

## M81 银行存款对账：对账单 / 流水勾对 / 余额调节表（2026-12-25，V77）

**问题**：财务侧此前只有「企业自己的账」。`1002 银行存款` 只在两个方向被用到——写（凭证的现金腿）、读（总账/现金流/资负表），**银行发来的对账单没有地方录**。三个后果：① 账面 1002 与银行 App 的差额说不清（真机 1002 下已 335 张 POSTED 凭证）；② 记账 ≠ 到账，收款/付款凭证没有银行侧交叉验证；③ 未达账项（企业已付银行未付、银行已扣企业未记）没有字段，月结只能手写 Excel。

**表（V77）**：`fin_bank_statement`（`doc_no`=`BS`+yyyyMM+3 位、`account_code/name`、`period` `yyyy-MM`、`begin/end_balance`、派生冗余 `line_count/in_total/out_total`、`status` `DRAFT|CONFIRMED`、`confirm_by/time`、`reopen_reason/time/by` + 审计列；`uk_fin_bank_statement_period (tenant_id, account_code, period) WHERE deleted=FALSE`、`uk_fin_bank_statement_doc_no`）+ `fin_bank_statement_line`（`statement_id`、冗余 `account_code`、`seq`、`trade_date`、`summary/counterparty/ref_no`、`in/out_amount`、`balance`、`match_status` `UNMATCHED|MATCHED|IGNORED`、`matched_voucher_id/no`、`matched_line_id`、`matched_type` `AUTO|MANUAL`、`matched_at`、`ignore_reason` + 审计列；`ck_fin_bank_line_direction` 保证收入/支出有且仅有一个非零；`uk_fin_bank_line_seq`、**`uk_fin_bank_line_voucher (tenant_id, matched_line_id) WHERE matched_line_id IS NOT NULL AND deleted=FALSE`**）。权限 197–199（MENU `fin:bank-recon` parent `fin:manage` path `/finance/bank-recon`、`:create`、`:action`，逐条动态取号 + ADMIN 幂等授权）。**流水行多一列 `doc_no`（恒 NULL）**：行实体继承 `BaseEntity`，MyBatis-Plus 默认 SELECT 带 `doc_no`，缺列直接 500（坑 145）。

**口径（D1–D16 见设计文档）**：对账主体是 `1002` 前缀科目，不建银行账户主数据；一期一账户一张、账户与期间建单后不可改；勾对对象是**凭证现金分录行**、**一对一**；`trade_date` 必须落在期间内；忽略必填原因、不进匹配与调节表；已确认可重开（原因必填 ≤500 并显式拦截超长）；**调节表 `diff = adjustedBank − bookBalance + openingDiff`（加号）**，`t0` = 该账户最早 CONFIRMED 期间首日、`t1` = 选中对账单期末日（锚点期末日，不取 today）；`A'`/`S'` 只统计 `[t0,t1]`；`balanceMismatch`（期末 ≠ 期初 + 收支）只提示不拦；**本模块不出任何凭证、不改任何既有取数、不接审批流**。

**测试 `BankReconciliationTest` 23 例（T1~T23）**：建单派生冗余 / 同期重复 30002 / 期间规范化（`202612` → `2026-12`，`2026-13` 拒）/ 非 1002 科目拒 / `trade_date` 越界 / 收入支出互斥 / 自动匹配命中 / 金额差 0.02 不配 / 方向相反不配 / 窗口 0 与 1 天 / 同额多条取最近且 `ambiguous=1` / 一条分录被两条流水配 → 30002（库级唯一索引）/ 手工匹配 MANUAL 与候选只列同方向 / 非本账户分录 10001 / 已匹配再匹配 30002 / 取消匹配清五列且分录回候选池 / 忽略必填原因且忽略后企业侧未达仍在、调节表差 100 / 已确认后改行·删行·匹配·增行·删单全 30002 / 重开必填原因且留痕、空单不能确认 / 调节表全匹配 `diff=0` / **期初差 10 元 `openingDiff=+10` 且 `diff=0`（锁符号）** / **漏录流水 → `diff=50`、`balanced=false`，补录后 `bankReceiptNotBook=50` 且重新 `diff=0`** / DRAFT 凭证不进 `A'` 且单张 200 行上限。全绿。

**前端** `views/finance/BankRecon.vue`（新建）：工具栏四筛（账户 / 期间月 / 状态 / 单号）+ 口径提示 + 9 列台账（期初·期末、收入·支出各合并两行单元格，`余额校验` 显示平/不平 tag）+ 新建弹窗 + 详情抽屉（草稿：录入流水 / 自动匹配（带窗口天数）/ 确认对账；已确认：重开）+ 流水行「更多」下拉（取消匹配 / 忽略 / 取消忽略 / 编辑 / 删除）+ 手工匹配候选弹窗（同方向、同额、窗口内、未被占用）+ 余额调节表抽屉（四类未达数字 + 调整后余额 + 差异结论 + 两张未达表）。`api/finance.ts` 加 16 个函数与 9 个类型，路由 +1、手写侧栏 +1（坑 49 三处）。`vue-tsc` 与 `vite build` 通过。

**真机验收**（Flyway v76 → v77）：`BS202612-001`，1002 银行存款 2026-12，期初 2,000 / 期末 2,059（自平）、6 笔流水（5 收 100.50 + 支 41.50 与 12 月现金凭证勾对成功、`ambiguous=5`；1 笔「结息 0.50」银行已收企业未收）。链路：建单 → 自动匹配 5/6 → 忽略结息（企业不记账）→ 确认 → 调节表 `diff=0.50 / balanced=false`（**正确行为**：忽略让银行侧口径少了这 0.50，坑 147）→ 重开（原因）→ 取消忽略 → 再确认 → 调节表 `diff=0.00 / balanced=true`、企业账面 3,033.10 与 `1002` 总账 2026-12 期末一致、企业侧未达 25 条（12 月大量现金腿尚未勾对，属工作量）。已确认后自动匹配/改行均被 30002 拦住；重开空原因 10001、501 字 10001。

**浏览器回归** `e2e/m81-bank-recon.mjs` **33 OK / 0 FAIL**，6 张截图。首跑 12 OK / 4 FAIL，两个 FAIL 是真问题：① `detail()` 没回填 `balanceMismatch`，对真正不平的单详情页也显示「平」（坑 58 同款，已改为在 `detail()` 统一回填）；② T1 造数本身不平（期初 500 + 100 − 40 ≠ 640），回填生效后立刻暴露。另两个是断言写法：已确认行「删除」是**禁用**不是隐藏；`test_approver` 带 ADMIN 角色不能当负向账号（改为断言 `/auth/me` 里三档权限码齐全）。

**明确不做**：CSV/Excel/MT940/CAMT.053 导入与银企直连、一对多/多对一匹配、跨账户划转配对、多币种、自动生成手续费/利息凭证、差异自动调凭证、改 `PeriodCloseChecklist`、改现金流/总账/资负表取数、1001 库存现金对账（现金盘点）、删除已确认对账单。设计见 `docs/bank-reconciliation-design.md`（§10.1 记 5 处实现偏差）。

## M82 银行对账看板：月结矩阵 / 未达账项账龄与归因 / 挂账期追踪（2026-12-25，V78）

**问题**：M81 把「银行对账单」这条路修通了，但交付后暴露三个「数字有、结论没有」——① 调节表只给一个 `diff`，**不解释差在哪**：企业侧 25 条未达里有一部分其实两侧都记了、只是没勾对；② 未达项**没有账龄**，说不出「挂了几个月、该不该专项清理」；③ 没有**跨账户、跨期间**的月结完成度总览，十来个银行账户哪个月漏了对账只能一张张点。

**零新增表（D1）**：时点视图一旦落表就与事实脱节（M50 账龄表的教训：`settled_amount` 只有当前值，历史时点必须按流水重放）。三个接口全部现算：`/finance/bank-recon/board/matrix`、`/summary`、`/open-items`。迁移 `V78` 只加一条只读权限 `fin:bank-recon:report`（MENU，parent `fin:manage`，path `/finance/bank-recon-board`，sort 66，动态取号 + `NOT EXISTS` + ADMIN 幂等授权）。

**六条硬口径**：① 账龄基准取**对账单期末日 t1** 不是今天（用今天会让历史月份的数字每天漂移）；② 矩阵格状态词叫「**自平**」不叫「相符」——它只判 `期末 = 期初 + 收 − 支`，真正的「相符」要算四类未达，两者不能混用一个词；③ 矩阵**不出每格未达数**（每格都要按 `[t0,t1]` 重算，账户数 × 月数 次查询），未达只在点开「账户 + 期间」后算一次；④ 归因只做三条**可判定事实**——`PAIRABLE`（相反侧同向同额，现在就能去 M81 勾对）、`SUSPECT_DUPLICATE`（同侧同向同额 ≥2）、`AGED`（>90 天），不做「疑似漏记」「差几元」这类猜测；⑤ 指标卡合计**跟账户筛选走**（回答「我现在看的这个账户挂了多少」，页面内自证），**刻意与存货估值表「过滤只影响展示、汇总一律全量」（坑 41/64）相反**，代码注释里写明；⑥ 与 M81 **复用同一份未达口径**：`BankReconciliationService.requireAccount` 转 public、`FinBankStatement.selfDiff()/isSelfBalanced()` 从 Service 提到实体（M81 改为委托、23 例断言未动），同账户同期四类金额**必须逐项相等**（T9 + 真机复核）。

**同额多对多的处理**：按「日期最近」一对一**贪心**配对，配不上的那条仍带 `PAIRABLE` 但 `pairWith = null`（它确实可勾对，只是别人先配走了）。**首次出现期间**逐期重放该账户每个已确认期间的未达集合（身份键用行 id，不跨凭证号归并），给出 `firstSeenPeriod` 与 `periodsOutstanding`。**上限保护**：`months` 1–24、账户 ≤50、单次未达 ≤2000（截断并回 `truncated`）。

**测试 `BankReconBoardTest` 21 例（T1~T20 + T12b）全绿**：矩阵列数与末列当月 / `MISSING` vs `CURRENT`（前者逾期、后者当月未结束）/ `DRAFT` / `OK` 且 `selfDiff=0` / `MISMATCH` 且 `selfDiff` 有符号（`(期初+收−支) − 期末`，写成反向会正好反号）/ 账户筛选 / `months` 0 与 25 报 10001、1 与 24 可用 / 非 1002 报 10001 / **与 M81 调节表四类金额逐项相等** / 账龄 0·30·31·91 的天数与分档 / `PAIRABLE` 两侧互指 / 方向相反不配 / 同额多对多只配日期最近 / 差 0.02 不配 / `SUSPECT_DUPLICATE` 带同组单号 / 91 天标 `AGED`、90 天不标 / 一条同时带 `PAIRABLE` + `AGED` / `IGNORED` 流水不进未达 / `firstSeenPeriod` 是上月且挂 2 期 / 指标卡跟筛选走 / 无已确认对账单时矩阵正常、`open-items` 报 10001 并点名期间。

**前端** `views/finance/BankReconBoard.vue`（新建）：账户筛选 + 近 3/6/12/24 月切换 + 5 张指标卡（当月已对账、逾期未对账、自平不成立、未达条数与两侧金额、最老一条）+ **动态期间列矩阵**（行 = 账户，列 = 期间，末列固定当月；只有「自平 / 不平」的格可点，草稿与缺单点了不出抽屉并给 title 说明）+ 未达抽屉（四类金额 4 卡 + 企业侧 / 银行侧两张明细表，含账龄、分档、标记 tag、`pairWith` 指向与「X 起 N 期」挂账列）。`api/finance.ts` +3 函数 +6 类型，路由 +1、手写侧栏 +1（坑 49 三处同批）。`vue-tsc` 与 `vite build` 通过。

**真机验收**（Flyway v77 → v78）：矩阵末列 2026-12 = 自平 `2,059.00`、2026-07~11 五格「缺」；指标卡当月已对账 1/1、逾期 5 格、自平不成立 0 格、未达 **26 条**（企业侧 25 + 银行侧 1 笔结息 0.50）、企业侧 `3,260.20` / 银行侧 `0.50`、最老 26 天（`PZ20261221-015`）。**交叉护栏生产版复核**：`open-items` 四类金额 `2,117.40 / 1,142.80 / 0.50 / 0.00` 与 M81 `reconciliation?statementId=` 返回逐项相等，调节表 `diff = 0.00 / balanced = true`。真机未达里 12 条被标「疑似重复」（同侧同向同额多笔，来自历史造数残留）——这是 D4 想要的效果，不是误报。

**浏览器回归** `e2e/m82-bank-recon-board.mjs` **42 OK / 0 FAIL**，4 张截图（侧栏入口、矩阵、未达抽屉、切近 3 个月）。首跑 18 OK / 1 FAIL + 脚本异常两处，全是脚本写法而非页面缺陷：`fixed` 列导致 `.cell` 命中 DOM 副本（strict mode violation，加 `.first()`）、`el-drawer` 关闭后 DOM 保留（`count()===0` 恒假，改判 `isVisible()`）。两条连同「BigDecimal 断言用 `compareTo`」「银行侧流水日期受期间约束」一起写进 `AGENTS.md` 坑 148/149/150。

**明确不做**：任何写动作（勾对与调账仍在 M81 页）、自动调账凭证、Excel/CSV/PDF 导出、银企直连与流水导入、一对多匹配、多币种、`PeriodCloseChecklist` 新检查项、改现金流/总账/资负表取数、1001 库存现金对账。设计见 `docs/bank-recon-board-design.md`（§10.1 记 3 处实现偏差）。

## M83 往来对账单：期初 / 本期发生 / 冲减 / 核销 / 期末三段式（2026-12-25，V79）

**问题**：客户催款与对账的标准动作是「把某段时期内这个往来单位的账，从头到尾列清楚给人看」。此前只有账龄表（只管期末未结分档）和收付款核销（只记核销），**「期初是多少、这段时期发生了什么、期末怎么来的」讲不出来**，只能人工从应收应付台账一条条倒推。

**只建一张极小表（D1）**：三类往来事件里，「发生」能从 `biz_date` + `amount` 重建、「核销」能从 `fin_settlement` 时点重放重建，只有「退货冲减」不可重建——`reduceReceivable/reducePayable` 是 `amount = total − amount` **原地改小**，只在 `remark` 里留一句自然语言。因此新建 `fin_arap_adjust` 只记冲减流水，**不建全量往来台账**（全量台账会与既有表双写、必然漂移）。`fin_receivable.amount` 语义不变，既有读取方（账龄、信用敞口、资负表、开票额度）**一行都不用改**。

**四类明细事件**：`BIZ`（本期新开单，金额取 `originalAmount` = 当前额 + 该单全部冲减）、`ADJUST`（本期冲减）、`SETTLE`（本期核销）、`REVERSE`（本期作废的、上期已入账的核销）。同日顺序固定 `BIZ → ADJUST → SETTLE → REVERSE`。**中性汇总口径**（应付侧的「冲减」与「核销」都在借方，故不用 `periodDebit/Credit`）：`increaseSide`（应收 DEBIT / 应付 CREDIT，只决定列头文字）+ `periodIncrease(Biz/Reverse)` + `periodDecrease(Adjust/Settle)`。

**三条护栏**：① `diff = endBalance − balanceAt(to)` 恒为 0，不为 0 说明有一类调整未留痕或在期外发生，页面红条点名；② `endBalance == openTotal`（余额就是未结之和）；③ `openTotal` 与账龄表 `Σ outstanding` 逐分相等。**时点值**：期初取 `from − 1`、期末取 `to` 的时点余额，**不拿今天的值冒充历史**（M50 教训）。

**历史冲减不回填（D2）**：V79 之前的冲减无任何结构化痕迹，回填只能解析 `remark` 文本，猜错比不猜更坏。改为 `approximateAdjust`（两条件：`remark` 含「冲减」+ 该单无 adjust 行）如实黄条提示「本期发生额是净额口径」。

**测试 `ArapStatementTest` 19 例（T1~T19）全绿** + 受影响 6 类 85 例全绿（`ArapAgingTest` 13 / `SalesReturnTest` 17 / `PurchaseReturnTest` 16 / `SettlementReversalTest` 10 / `CreditLimitTest` 15 / `OpeningArapTest` 14）。首跑 2 例失败都是测试写错：期初期望把「已付 300」漏算、以及用同一客户验证「有留痕不提示」而那张单本身无留痕（改为新造干净客户）。

**前端** `views/finance/ArapStatement.vue`：类型切换 + 往来单位远程搜索 + 期间 + 打印；4 张汇总卡、明细表（6 列 + 类型 tag + 滚动余额）+ 小计行、未结清单 + 三类小计、签章位。打印样式走**全局** `styles/print.css`（侧栏 `.aside` 与顶栏在 layout 里，页面 scoped 样式够不到）。

**真机验收**（Flyway v78 → v79）：客户 `CUST-001 华东贸易有限公司` 2026-12-01~12-25 账单——期初 0 / 本期增加 650（4 张出库单）/ 本期减少 500（冲减 0、核销 500）/ 期末 150 / `diff=0` / 未结 150（2 张单）、逾期 100（1 笔、最老 70 天）、`approximateAdjust=true`（`YS20261221-002` 正是 V79 前被冲减的单）。**时点证据**：查 12-01~12-24 得期末 650、减少 0、明细 4 行（12-25 的两笔收款还没发生）。**交叉核对**：`/reports/aging/detail?asOf=2026-12-25` 未结合计 150、2 行，与 `openTotal` 相等。应付侧「端到端供应商」12 月 22 行、未结 7 张、`diff=0`、`increaseSide=CREDIT`、列头镜像。

**浏览器回归** `e2e/m83-arap-statement.mjs` **48 OK / 0 FAIL**，4 张截图。首跑 46 OK / 1 FAIL：客户地址在库里为空（页面显示 `-`），断言按真实数据改为只校验联系人与电话。另修两处视觉问题：日期/到期日列 100px 装 10 个字符折行、未结清单右侧空一大块（改 `min-width` 吸收）、类型列 96px 让「单据发生」tag 出省略号（改 112px）。**脚本侧发现**：`emulateMedia({media:'print'})` 下 `fullPage` 截图全白（与打印样式无关），且打印检查放在脚本末尾时页面停在查询失败态——两处已写进 AGENTS.md 坑 154。

**明确不做**：邮件发送、服务端 PDF/Excel 导出、多币种、按合同/项目/销售员分组、催款函分级与话术模板、电子签章、批量出账单、改账龄表/明细账/资负表取数、生成任何凭证。设计见 `docs/arap-statement-design.md`（§10.1 记 3 处实现偏差）。

## M84 应收按业务员（V80）

**问题**：`salesman` / `sales_rep` / `业务员` 在全部 80 个迁移脚本里**零命中**——系统能算出「客户 A 欠我 2450」，但答不出「张三手上还有多少钱没收」。这是数据缺失，不是报表缺失。

**三个字段三种语义（D4 最重要）**：`base_customer.salesman_id` 是客户当前归属，只用于新单默认带出；`sales_order.salesman_id` 是这单谁签的；`fin_receivable.salesman_id` 是**出库审核那一刻的快照，也是报表唯一口径**。报表按快照归集、不按客户当前归属：换个业务员跟这个客户，历史欠款仍算在原来签单的人头上——否则一次客户移交就能把应收账款「搬」到别人名下，业绩与责任都失真。历史数据全部归「未分派（历史单）」，不解析 `remark` 猜（猜错比不猜更坏，同 M83 D2）。

**零新增表 / 权限 / 菜单**：V80 只给三张表加 `salesman_id` + 三个部分索引。归集完全复用 `AgingService` 的未结算法（`bucketIndex` 抽出来给「按单位」「按业务员」两个重载共用），所以两条路径的分档判断**不可能分叉**；`/reports/aging/by-salesman` 与 `/reports/aging` 的合计必须逐分相等，这既是设计约束也是回归断言。

**两个新增能力**：`GET /system/users/options`（只有登录、不需 `sys:user` 权限，只回 id/账号/姓名/状态，销售员要选签单人但没有用户管理权限）；`PUT /finance/receivables/{id}/salesman`（只允许「没人认领 → 某人」，条件更新 + 检查影响行数，已归属抛 `30002`）。

**测试 `SalesmanAgingTest` 18 例全绿** + 必跑回归 10 类 98 例全绿。首跑 2 failures + 1 error 都是测试写错：T7 拿 APPROVED 订单改签单人被状态守卫拦住（改草稿单）；T11 直接调 Controller 缺 SecurityContext；T18 用 `UPDATE settled_amount` 结清——账龄靠核销流水重放（M50 口径③），必须插 `FinSettlement` 行。

**前端五处**：客户档案「归属业务员」（`BaseList` 为此加了 `formFields.clearable`，默认不允清空）、销售订单「签单人」（选客户自动带出归属，手改过的值不被覆盖）、应收台账「业务员」列、账龄分析「按往来单位 / 按业务员」分组切换、四个 api 函数。

**真机验收 22 项全 PASS**（Flyway v79 → v80）。关键读数：`/reports/aging` = `/reports/aging/by-salesman` = **2450.00**；未分派桶 2318.00 = SQL 逐分相等；客户改归属后两笔应收各自不变；停用用户仍显示姓名 + `DISABLED`。

**真机抓到一个真 bug（已修）**：业务员下拉 `value: Number(u.id)` —— 雪花 id 19 位超过 JS 安全整数，`Number("2128696275250446337")` 变成 `...300`，**选张三存进一个不存在的 id**。类型检查、单测全绿也发现不了，只有真机点一遍才暴露。改为全程字符串（后端 `Long` 能直接吃 JSON 字符串），已记入 AGENTS.md 坑 155。

**浏览器回归** `e2e/m84-salesman-aging.mjs` **20 OK / 0 FAIL**，5 张截图。首跑 2 FAIL 是 selector 问题：订单表单是 `el-dialog` 不是 `el-drawer`；`Analysis.vue` 三个 tab 各有一份 `.toolbar` 要 `.first()`。

**明确不做**：经典业务员主数据表、应付侧采购员维度、催收记录/承诺还款/跟进提醒（留给 M85）、业绩考核/提成/目标、对账单抬头显示我方业务员、客户换归属时历史应收一起转移、解析 `remark` 回填、按业务员做行级数据权限、订单签单人走审批、把已归属应收 A→B 改人、把业务员清空成未分派、客户归属清空。设计见 `docs/arap-salesman-aging-design.md`（§11 记 4 处实现偏差与 5 条已知缺口）。

## M85 催收记录与承诺还款（V81）

**问题**：M84 之后系统能答「张三手上还有 2450 没收」，但答不出「这笔钱催过几次、客户答应什么时候付、答应了没做到」。催收在 SME 里是**每周都要做一遍的动作**，没有记录就只能靠销售的记忆和微信聊天记录。

**核心决策：承诺状态不落库（D2）**。表里只存 `promise_date` + `promise_amount` 两个事实，`PENDING / KEPT / BROKEN` 每次读取时按核销流水重放算。落库方案的三条死路：① 要有个定时任务每晚翻状态，任务挂掉就静默错一周；② 客户提前付了钱，状态得等任务跑完才变；③ **核销作废后状态退不回去**——钱其实没收到、客户还欠着，但单据永远显示「已兑现」，违约清单再也不提它。最后这条是 T13 用例锁死的。

**与坑 63 刻意相反的第二个时点口径**：账龄表问「6 月 30 日那天欠多少」（历史账面，要看作废日期）；本模块问「客户答应了，兑现了没有」（**一笔被作废的收款从来没算兑现过**，不看作废日期）。第一版照抄了 `AgingService.loadSettledMap` 的 `status <> 'REVERSED' OR reversed_date > asOf`，T13 当场挂——承诺日 -3 收到 100、今天作废，问 -3 时点仍算「已收」。改成只看 `status <> 'REVERSED'` 后通过。

**「能不能催」也按 `collect_date` 时点判（D5），不按今天**：上周电话催过、这周收清了、今天补录是**刚上线时最常见的操作**，按今天判会把这类补录全部误杀。承诺金额上限同理取催收日当天的未结额（D3）。承诺日约束：≥ 催收日、≤ 今天 + 365 天。

**一张表、零新增权限/菜单/路由（D1/D9）**：`fin_collection_log` 单据级（`receivable_id` 必填），客户维度靠 `customer_id` 查询聚合，不建第二张表——否则「客户级承诺兑现了、单据级承诺还算不算」永远说不清。前端只动应收台账一页，复用 `fin:receivable` 权限（避开坑 48/56/49 的权限/菜单/路由三处连环坑）。`doc_no` 恒 NULL 不发号（同 `fin_arap_adjust` 先例）。

**五个接口**：`GET /collections`（按单据或客户）、`POST /collections`、`PUT /collections/{id}`（只改描述性四字段：联系人/沟通内容/下次跟进/备注）、`DELETE /collections/{id}`（**含承诺的不能删**，违约清单靠它工作）、`GET /collections/follow-up`（违约 → 7 天内到期 → 逾期从未催收，三类计数 + 截断标记）。

**测试 `CollectionLogTest` 22 例全绿**（原 20 例 + 真机暴露后补的 T19/T20）。首跑因 Docker 虚拟磁盘满（`initdb: No space left on device`）22 例全 error，`docker system df` 见 Build Cache 25.39G 全可回收，`docker builder prune -af` 后一次通过——已记 AGENTS.md 坑 158。

**真机验收 27 项全 PASS**（Flyway v80 → v81，两次脚本 `m85-verify.py` / `m85-verify2.py`）。关键读数：`YS20261225-002`（66 未结）两条催收记录、最新承诺 12-27 付 30 → `PENDING` + `promiseDays=2`；`YS20261225-004`（20）收款 20 后承诺变 `KEPT`、**作废那笔核销后立刻退回 `BROKEN`** 且应收回 `OPEN` / `settledAmount=0`；待跟进 `违约1 / 到期1 / 从未催收3 / 合计5` 与三类之和相等、首行 BROKEN 且 `promiseOverdueDays=3`。

**真机抓到一个真 bug（已修）**：`promiseDays` 只在 `CollectionLogView` 算了，台账列表回填漏了 → 整列「催收」退化成「今天到期」/「超 0 天」。22 例单测全绿也发现不了（只测了 view 出口）。补 `FinReceivable.promiseDays` + 抽 `promiseDays(status, date, today)` 单一算法给两个出口共用，加 T19「两个出口的值必须相等」/ T20「BROKEN 是超几天、NONE 是 null 不是 0」。记 AGENTS.md 坑 156。

**浏览器回归** `e2e/m85-collection-log.mjs` **30 OK / 0 FAIL**，5 张截图。首跑 8 FAIL 全是脚本侧：路由是 `/finance/receivables`（不是 `receivable`）、`.el-drawer.first()` 取到了「核销记录」抽屉（坑 157）。**另修 4 处真实视觉问题**（全部是坑 59 的第 N 次复现）：① 台账 12 列定宽合计 1640 > 容器 1510，新加的「催收」列被 `fixed="right"` 的操作列挤出可视区（截图里根本看不见这列），压到 1452 后可见；② 日期/承诺日列 96px 装 10 个字符折行 → 110px；③ 操作列 84px 放不下「改 删」两个按钮竖排 → 110px；④ 待跟进弹窗单号 132px 截成 `YS20261225-0…`、客户 120px 截断、最近催收 96px 折行 → 150/130/106 + 弹窗 900→940px。**另收住一处未捕获 rejection**：`saveCollection` 只写了 `try/finally`，后端 10001 时 `Promise.reject(body)` 逃逸成 `Uncaught (in promise)`（控制台报 `pageerror: Object`），补 `catch` 并说明「提示已由拦截器给出」。

**明确不做**：催收函/短信/微信发送、自动催收策略与话术模板、客户级承诺、催收 KPI/提成、诉讼时效与坏账计提联动、承诺分期、新增权限码/菜单/路由、改账龄 DTO、催收记录走审批流、附件/录音上传、应付侧。设计见 `docs/collection-log-design.md`。

## M86 完工成本分项结转（零迁移）

**问题**：按 `biz_type` 拆三个成本科目一看就不对——`PROD_RECEIPT` 贷 5001 **4,838.9174**、`PROD_ISSUE` 只借 5001 **3,749.9570**，5001 余额 **−1,081.5604**（贷方）。根因是机制性的：完工凭证一直「借 1405 / 贷 5001 **全额**」，而领料只把材料借记 5001，MES 按附加率估的工费在 5001 上**从来没有借方**。这不是记错账，是科目口径缺了一半。

**能修到哪一步（写在 §1.3，不许夸大）**：`5001 + 5002 + 5101` 的合计由流水决定，**科目之间怎么搬都不改存货合计**，所以 M86 不能修好存货低估（真机差 894.74 属另一件事）。它只做两件事：① 新的完工按「材料 / 工费」拆两段（贷 5001 材料、贷 5002 工费）；② 历史那笔 5001 贷方余额一次性重分类到 5002，让「看起来像账错」变成「差异科目上的差异」。

**订正额靠余额倒推，不是逐笔重算（D6）**：65 笔历史完工根本没有材料分项，精确重算只能搬 24.00，等于没做。所以 `|balance5001|` 一次性搬走，接口把判断依据（本期领料 / 完工 / 带分项金额 / 占比）一起返回，由人确认「这不是真实在制」。一期一张、`biz_id = year*12+month`（不能 `fin_period.id`，期间 OPEN 时没行）、可重算（先逻辑删再建）、可反做。

**账上逐分不变才是正解（D8）**：报表 `diff` 改按「实记 − 应记 − 已订正」算，`adjustAmount` 取**带符号**「借 − 贷」。真机验算：订正前后 5001 行 `diff` 都是 **−16.60**、5002 行都是 **−878.14**，资负表「存货」合计 **73,052.5134 不变**、平衡未破。要是把 `adjustAmount` 写成正数或忘了扣，订正一做完报表立刻从「差 16.60」变「差 1,081.56」，平账变爆红。

**两个入口必须同款**：直推（`OpenApiWriteService#postProductionVoucher` 传 `materialCostAmount`）与补账（`ProductionBackfillService` 取 `SUM(SIGN(quantity) × material_cost_amount)`）都传材料额；`ProductionVoucherPort` 故意**不给 8 参兼容构造器**，让编译器逼两处调用点都改（少改一处就编译不过，比靠人记可靠）。

**三处实现偏差（已在设计文档同步）**：① 原设计「期间必须已结束」把本月订正全挡住（真机 12-25 要订正 12 月），改为**只拦已关账**；② 期末日是未来时凭证日期取 `min(期末日, 今天)`，否则「截至今天」的资负表看不到这张凭证、5001 仍显示 1,081.56；③ `RECEIPT_UNSPLIT` 的 `amount` 从 `null` 改成「缺材料分项的完工额」（人工要知道该补多少钱才能核）。

**一处既有断言按新口径改写**：`OverheadAllocationTest.applyRevaluesEveryInbound` 原来断言「5002 与重估贷方对冲后归零」——那是 M86 之前的真相（工费全在 5001）。M86 之后这笔完工的工费 10 落到 5002，归零不再成立，改为断言 5002 = −10 并注明「5002 的期末差异结转留 M87」。**这不是把守卫删掉，是口径变了事实变了**。

**测试 `ReceiptCostSplitTest` 19 例全绿** + 必跑回归 14 类 161 例全绿。首跑 3 failures + 6 errors 全是测试/守卫问题：`periodEnd.isAfter(today)` 挡掉 6 例（改了守卫）、`StockWriteResponse` **没有 id 字段**（改为按 `material_id + trans_type` 查流水）、凭证 `biz_no` 是 `externalNo` 不是 ERP 单号（`resp.getBizNo()` 查出来是 0）、`ProductionCostSummaryTest` 的 `amount` 断言按新口径更新。

**真机验收 7 项全 PASS**（Flyway 不动，V81）。造数走**补账入口**（`POST /finance/production/backfill`，`posted=1`）→ 凭证 `PZ20261225-041` 三行：借 1405 **12.80** / 贷 5001 **3.20** / 贷 5002 **9.60**；订正 `POST /receipt-split-fix` → `balance5001 −1,084.7604`、`fixAmount 1,084.7604`、`splitAmountRatio 0.0092`、凭证 `PZ20261225-042`（`voucher_date 2026-12-25`，asOf 生效）；反做复原（`5001 −1,084.7604`、`adjust 0`、凭证 `deleted=t`）；清掉造数后重新订正 → **1,081.5604** / `PZ20261225-043`，`5001 actual 0.00 / adjust 1,081.5604 / diff −16.60`、`5002 actual −1,081.5533 / diff −878.14`、资负表存货 **73,052.5134 不变且平衡**。

**浏览器回归** `e2e/m86-cost-split-fix.mjs` **26 OK / 0 FAIL**，4 张截图。首跑 3 FAIL 全是 selector：整行 `hasText('5002')` 命中了 5001 行（它的归因文案写着「搬到 5002」）→ 改为按第一列定位；成本流动表被查出 7 行而不是 8 行（我按代码数错了，`both()` 调了 6 次 + 无分项 1 行）。另修一处视觉：三科目表加「已订正」列后定宽 160+128+128+112+120+168 = 816，配归因 `min-width 360` 后实测 body 宽 1470 = 表宽，未溢出。

**明确不做**：5002 期末差异分摊/结转 6401（留 M87）、改 MES 代码、改 `OVERHEAD_ALLOC` 借方科目、改 `COST_ADJUST` 形态、修 M76 的 902.14、订单成本法、标准成本/成本中心/作业类型、新增权限码/菜单/路由/表/迁移、逐笔重写历史完工凭证、`RECEIPT_UNSPLIT` 自动修补。设计见 `docs/receipt-cost-split-design.md`。

## M87 生产成本差异（5002）期末结转（V82）

**设计阶段推翻了自己**：最初想「一张凭证把 5002 余额转 6401」。写设计时发现 5002 在资负表**存货行内**是减项，抹平它等于存货与利润同时凭空增加。改成：按各批当前成本比例把 5002 余额**摊回完工入库流水**，逐条走既有 `InvCostAdjustService.adjustByInbound`——在库批次改 1405、已销批次由 `adjustFullyRealized` 自动进 6401，5002 自然归零。差异金额 `B` 精确，只有「摊到哪一批」是中性近似。

**分摊用「水位法」不用最大余数法**：`allocate` 按比例算额度后取 4 位，尾差交给份额最大的一批吸收。最大余数法要给 64 批各自算「舍入损失并排序」，结果依赖排序稳定性，同一份数据换个 SQL 顺序就换一批吸收尾差，重结与反做就对不上。

**真机首轮就把主体逻辑验完了**：`CG202612-001`，64 批、4.3 秒、库存侧 −848.8693 + 已销侧 −232.6840 = 余额 −1,081.5533；5002 从 −1,081.5533 到 **−0.0080**；6401 从 2,183.5792 到 1,950.8952（**冲减**销售成本）；资负表 `diff = 0`、存货 73,285.1974。设计原稿「存货增加约 367」是估算错，实际是 **存货 +232.684**——库存侧那 848.87 是把贷方余额从存货搬走（存货减），已销侧那 232.68 是销售成本高估回冲（存货相对增），净额才是资负表看到的数。

**真机暴露三个真问题（都修了）**：
1. **`effectiveAdjustments` 漏「已出库部分」**：`adjustFullyRealized`（整批发完）把净额写进流水 `cost_amount` 但**不回写 `trans_id`**；`adjustOne`（还有在手）流水只写在手、已销只进凭证但**会回写 `trans_id`**。两条写路径的 `trans_id` 语义不同，导致「当前生效金额」少算已销那截——首轮反做只回 967.39，缺口 **114.16**（正好是部分出库批次的 realized 部分）。现按 `trans_id` 是否为空分流，在流水之外补 `realized_diff_amount`。
2. **残额容差 0.01 太紧**：64 批各 4 位舍一次留 0.0029 / 0.0106 的尾差，「已经摊平的期间」永远结不过去。改 `CLOSE_TOLERANCE = 0.05`。
3. **分摊额必须等于凭证净额**（新增 D16 第一道）：台账单价被历史重估反复调整、又碰到「库存单价已触底」的批次时，`InventoryService.adjustCost` 把 `diff` 收敛成「吃掉剩余库存金额」，凭证净额不再等于该摊金额。真机第三轮正是 **分摊额 −866.4684 对凭证净额 −1821.5976，差 −955.1292**。守卫抛 `10005` 并指向「先按估值重建库存成本」。

**顺带修一个前端硬伤**：`doPreview` / `doClose` / `doRollbackClose` 只有 `try/finally` 没 `catch`，接口一失败就是未捕获 rejection（错误提示由 `request.ts` 正常弹出，但控制台留一条 `pageerror`）。e2e 的 `pageerror` 监听抓到了它——**这正是「看页面觉得没问题、看控制台才知道漏了 catch」的典型**。

**报表 `closedAmount` 不参与 diff（推导错误，已写进注释）**：结转写的是 `COST_ADJ` 流水，`should` 侧本来就按流水算，再扣一次 `closedAmount` 就是扣两遍（首跑 `summaryAcceptsClosedAmount` 报差 1,081.56 才发现）。`closedAmount` 只做展示列。

**测试 `ProductionVarianceCloseTest` 18 例全绿**（含新增 `rollbackRestoresPartiallyShippedBatch`：4 件 ×100、已销 1 件、结转 100 → 反做后流水回 400 / 6401 归 0 / 5002 借方 100 完整复原）。两处首跑红都是**断言写错不是代码错**：`unitCost` 是单价不是总额（反做后应 100，写成 200）；`closedAmount` 不该进 `diff`。新用例做了**反向验证**：把 `if (true) { continue; }` 塞进 realized 循环，该例立刻变红（`流水回到 400 ==> expected: 0 but was: -1`），撤掉恢复绿。

**一个中途自我否决的改动（重要）**：真机差 −955 时曾改 `InventoryService.adjustCost`，让金额「以台账行为基」（`newStockAmount = 新价×qty + 原均价×(总量−qty)`），想从根上消掉漂移。结果 `CostAdjustTest.multiInboundSameBatchOnlyOwnQty`、`OverheadAllocationTest` 两例、`ProductionVarianceCloseTest` 三例共 6 红——`adjustCost` 的既有语义是「只把 qty 部分从 old 改到 new」，old 由调用方给。**改设计的风险大于脏数据本身，已 `git checkout` 回滚**，只留守卫。判据：真机差值先分清「设计缺陷」还是「历史操作把前提破坏了」，别为了救一台脏库去改被 20 多个用例锁着的公共方法。

**真机残留（账务痕迹，不是代码缺陷）**：首轮反做用的是**旧版代码**（只反在库那截），此后两轮 close/rollback 在脏基础叠算，5002 停在 **−866.4684**（基线 −1,081.5533，差 215.08），26 个在手工批次里 **5 个 `cost_price` 被压到 0**。这台库要「库存成本重建」之后才能回到零偏差，已列为后续待办（不在 M87 范围）。

**浏览器回归** `e2e/m87-variance-close.mjs` **29 OK / 0 FAIL / 0 页面错误**，4 张截图（结转区 / 预演 / 确认框 / 守卫报错）。三处 selector 教训：① 三科目表按 `hasText('应记') + hasText('已结转')` 定位（同页还有成本流动、预演、异常项三张表）；② `ElMessageBox` 的确认按钮文案是**「确认结转」不是「确定」**（`confirmButtonText` 覆盖了默认值），首跑就是在这卡住、异常被 `finally` 吞掉、只看到 23 项就结束；③ 脚本要主动触发的 10005 必须从 `errors` 里摘掉（判据是 `POST .../variance-close`），否则退出码永远非 0。

**明确不做**：标准成本法差异分解、成本中心/作业类型维度、约当产量、直接手工调 1405 而不动流水、关账时自动触发结转、定时/批量多期结转、改 MES 推工费分项、修 M76 的 902.14 与 894.74。设计见 `docs/production-variance-close-design.md`。

## M88 库存台账核对与修复：三本账对账（V83）

**做的是什么**：`inv_stock`（物化台账）/ `inv_transaction` 回放 / 总账 1405+1403 三本账互不相等时，本组件给出「哪一行差多少、差在哪一类、能不能改」的清单，并支持**只改台账**的纠正与反做。**不出凭证、不动流水、不动总账**——凭证唯一来源是流水，给「从未记账的台账差额」补凭证就是重复记账（v1 就是这么被自己否掉的）。

**六种差异、落库五种**（`BOTH` 拆 `QTY_ONLY` + `AMOUNT_ONLY` 两行）：判定优先级 `MISSING_STOCK` → `ORPHAN_STOCK` → `STATUS_MISMATCH` → `BOTH` → `QTY_ONLY`/`AMOUNT_ONLY`；前三类**只报告不修**（`fixable=false` 且备注写清该走哪条链路）。

**真机实测（`RC202612-001`，7 行）**：台账 75,852.5021 / 回放 75,604.6210 / 总账 73,948.2841；`MAT-001 / DEFAULT` 拆成 `QTY_ONLY`（116 vs 16）+ `AMOUNT_ONLY`（2,155.7324 vs 1,155.7118）两行**可修**，其余 5 行是「已发完批次」（数量 0、回放金额 68.38 / 170.94×4，合计 751.5969）**不可修**。`apply` 后 `quantity` 116→16、`cost_price` 18.5839→**72.2320**（与设计 §1.2 的预测一致）；`rollback` 完整复原（差异回到 247.8811 / 7 行）；再 `preview+apply`（`RC202612-002`）落定。全程 `fin_voucher` 张数与 1405 借方净额**逐分不变**。

**一个必须先说清、别被误解的结论**：修完 `Σ台账 − Σ回放` 是 **−752.1393**，不是 0；M87 仍然结不平（5002 停在 −866.4684）。原因是那 5 行台账侧没有金额载体（数量 0），改台账改不动——**M88 是「让台账回到流水口径」的核对工具，不是「让 M87 结平」的开关**。设计文档 §13 那条乐观预期已改为条件式，并在 §14.3 写明后续应做 `M89 已发完批次的成本尾差处理`。

**测试 `LedgerReconcileTest` 16 例全绿**（设计写 15 例，多出的一例是「批次号空与空白按 DEFAULT 归一」）。三处首跑红都是**测试造数写错**、不是代码错：`stock()` helper 的 5 参重载把第一个参数当成了批次号（于是「台账 116 件」变成「批次名 116、数量 0」，全表退化成 ORPHAN+MISSING）；`updated_time` 用 `now()` 改不出「被别人改过」（同事务内恒等，必须 `+ interval '1 second'`）；反做后的 `afterDiffStockReplay` 应是 1,155.7324（116×18.5839−1000），我写成了数量差 100。

**两个真 bug（都是自己审出来的，真机必现）**：① `STATUS_MISMATCH` 第一版把「任一状态不等」当条件，而 `quantity` 就是非限制量 → 所有数量差被吞成不可修（见坑 166）；② 同一台账行拆两行时，`fixOne` 逐行比 `updated_time`、`rollback` 逐行恢复，第二行必然自相矛盾 → BOTH 组纠正不了也反做不了（见坑 167）。

**回归**：`ReceiptCostSplitTest`(19) + `CostAdjustTest`(15) + `ProductionCostSummaryTest`(17) + `WorkOrderCostTest`(9) + `BalanceSheetTest`(8) + `ProfitStatementTest`(13) + `PeriodCloseChecklistTest`(15) + `ProductionVarianceCloseTest`(18) + `OverheadAllocationTest`(18) + `LedgerReconcileTest`(16)，分两批 **78 + 70 = 148 例全绿**。

**浏览器回归** `e2e/m88-ledger-reconcile.mjs` **25 OK / 0 FAIL / 0 页面错误**，3 张截图。首跑 8 条红全是 selector 没限定 tab 容器（`四张合计卡片都在 → 10`），见坑 168。

**明确不做**：给台账差额出凭证、`COST_ADJ` 流水留痕、自动清 `ORPHAN_STOCK`、新建页面/菜单/权限（挂 `views/report/InventoryCost.vue` 第三个 tab、复用 `inv:stock:adjust`）、按仓库或物料缩小范围（差异超 500 行直接拒）、历史时点核对（`asOf` 只取执行时刻）。设计见 `docs/stock-ledger-reconcile-design.md`。

## M89 已实现成本差异的流水口径：`COST_REALIZED` 与自检第四桶（V84）

**做的是什么**：把「批次已全部发出后的成本重估差额」从存货流水里摘出来，单独立一种流水类型 `COST_REALIZED`（中文「成本差异结转」），并给 `TransTypeScope` 加第四桶 `FIN_ONLY`（只出 FI 凭证、不动存货）。之所以要单立类型而不是删改凭证，见下面根因。

**根因（M88 残留 −752.1393 的真相）**：`InvCostAdjustService.adjustFullyRealized`（批次已全部发出）写了一条 `COST_ADJ` 存货流水，金额 = 已实现差额，但它的凭证是「借 6401 / 贷 5002」——**1405 一分没动**。而回放按 `SIGNED_AMOUNT` 把 `quantity = 0` 的行也按 `+cost_amount` 累加，于是回放凭空多出这 752。**不是台账缺金额载体，是一条不该进存货的流水进了存货。**真机 33 条 / 752.1369。

**方案**：① 新类型 `COST_REALIZED`；② `SIGNED_AMOUNT` 对该类型返回 0（一处常量，全局生效）；③ 自检页拆 `SCOPE_AMOUNT`（未归零，让页面能看到这条流水的真实金额）与 `SIGNED_AMOUNT`（进结存用）；④ 历史 33 条由 V84 迁过去（`UPDATE ... WHERE EXISTS` 双判据 + `DO $$ ... RAISE EXCEPTION` 守卫，迁移不干净就整支回滚）。

**哪些地方「必须同批改」**：`SIGNED_AMOUNT` 在仓库里有**三份副本**（`InventoryCostMapper` / `InvLedgerReconcileMapper` / `ImpairmentMapper`），`effectiveAdjustments` 也有**三份**（`InvCostAdjustService` / `CostVarianceCloseService` / `OverheadService`）——模块依赖方向决定 inventory/finance 不能依赖 report，只能各抄一份。漏一份的症状各不相同且只在一个页面可见（见坑 169）。

**自审推翻的三个方案**：① 删掉这条流水、改从 `inv_cost_adjust` 取数（丢审计链、四处改取数）；② 给单据补 `trans_id` 让取数路径统一——**会双算**（`effectiveAdjustments` 对「`trans_id` 非空 + `realized_diff_amount ≠ 0`」额外补一次，而流水已是全额）；③ 让凭证贷 1405（1405 台账侧没有这笔金额，只会从「回放多 752」变成「总账少 752」）。

**设计文档 §7 用例 7 的恒等式原文是错的**：写的是「booked + neutral + unbooked + finOnly + opening = total」，但 `finOnly` 不进结存，加上它就是多算一遍。已在 §5.1 加修正块：`total = opening + booked + neutral + unbooked`，`finOnly` 单列、只用来对账「有凭证但不动存货」。

**写码阶段发现并修掉的第 4 个问题**：`adjustByWorkOrder`（工单级重估）对「批次已发完」没有分流——只有单批入口 `adjustByInbound` 有 `onHand <= 0 → adjustFullyRealized` 分支，工单级会直接抛「该批次当前在手量 0，无法重估成本」把整次重估打回，`COST_REALIZED` 从工单入口永远走不到（新增 13 例首跑 11 例 error 才暴露）。已抽 `onHandOf` 三处共用并在工单级循环内分流（见坑 171）。

**真机验收（2026-12-26，V84 已执行 0.068s）**：迁移前 `fin_voucher` 586 张 / 1405+1403 借−贷 **74,462.7841** / 待迁 `COST_ADJ` 33 条 **752.1369**；迁移后张数与金额**逐分不变**，旧 `COST_ADJ` 剩 0、`COST_REALIZED` 33 条 752.1369。估值接口 `totalAmount` 74,852.4841、`unbookedAmount` **0**、`variance` / `bookedVariance` **−904.2**；自检接口四桶 74,852.4841 / 0 / **752.1369（只进损益）** / 0，行级 `COST_ADJ`=(`BOOKED`, 289 条, 6,197.4334)、`COST_REALIZED`=(`FIN_ONLY`, 33 条, 752.1369)。M88 核对 `RC202612-005` 的 `lineCount` 从 33 变 **0**，`diffStockReplay` 从 −752.1393 收敛到 **−0.0024**（舍入，<0.01 容差）。

**剩下的 `diffReplayGl 904.2` 不在本轮范围**：389.70 是「回放 vs 总账」的真实差异（M90 候选）+ 514.5 是 M57 记过的「7 张 `VOID` 凭证但库存未回滚」。

**测试 5 个类 285 例全绿**：`CostRealizedFlowTest` 13（新建）+ `TransScopeTest` 13 + `ProductionVarianceCloseTest` 19 + `OverheadAllocationTest` 19 + `CostAdjustTest` 16；全量回归 64 + 87 + 83 + 51 = 285。三处首跑红都是**断言写错**：`partiallyShippedStillCostAdjust` 台账应是 60 不是 70（出库 1 件按旧价 10 结转）；同批号默认 `DEFAULT` 会把两批合并，必须显式传不同 `batchNo` 才能造出「在手 0」；`subjectBalance("5002")` 是「借 − 贷」，贷方 40 要断言 **−40**。

**浏览器回归** `e2e/m89-cost-realized.mjs` **22 OK / 0 FAIL / 0 页面错误**，3 张截图（四张卡 / 类型表 / 说明）。同时把 `e2e/m88-ledger-reconcile.mjs` 按 M89 后的基线适配（台账已对齐 → 明细 0 行）并复跑 **24 OK / 0 FAIL**。两条脚本纪律：数字断言必须按 `td` 取列（坑 172）；断言文案前先看页面真实 `note`，别按设计文档措辞猜。

**前端**：自检抽屉三卡改四卡（`:span="6"`），加「只进损益（不动存货）」卡与 `FIN_ONLY` 口径标签；`utils/inventoryTrans.ts` 补 `COST_REALIZED` 中文名；《生产成本》页重估说明改为「在库借 1405 / 已发完借 6401，两类都贷 5002」。

**明确不做**：加 `affects_stock` 布尔列（口径靠 `TransTypeScope` 单一来源，不再加列）、合并 `effectiveAdjustments` 三副本（要动三处调用约定，风险大于收益）、让凭证贷 1405、给 `COST_REALIZED` 补 `trans_id`、把 389.70 / 514.5 两笔并入本轮。设计见 `docs/cost-realized-flow-design.md`。

## M90 调查（结案，不做组件）：存货凭证缺口 904.20 的来源已全部查清

**结论先行**：`diffReplayGl 904.20` 的三笔来源全部查明，且**M57「按单据」tab 早就能完整分解它们**（`buckets` 四个分档 + `rows` 逐单明细），本轮不新建任何组件、不改任何代码。

**三笔来源（真机 2026-12-26 实测）**

| 分档 | 单据/族 | 金额 | 说明 |
|---|---|---|---|
| `VOIDED` 凭证已作废 | 7 张采购入库单（`RK20261205-007/008`、`RK20261206-002`、`RK20261214-001/007/009/010`）+ 对应凭证 `PZ20261205-001` 等 | **−514.50** | 每张 7 件 × 10.5 = 73.5，凭证被置 `VOID` 后 1405 不再计入，库存流水仍在 |
| `MISSING` 缺凭证 | 3 单：`RK20261205-005`（30 件 315.00）、`RK20261205-006`（20 件 210.00）、`SD20261205-001`（−262.50） | **−262.50 净** | 315 + 210 − 262.5，单据均 `APPROVED` 有效，账上从无 1405 分录 |
| `UNKEYED` 无业务单号 | 成本重估族：289 条流水 6,197.4334 vs 凭证 6,070.2334 | **−127.20** | 差额落在 `inv_cost_adjust` 里 7 张**无 POSTED 凭证**的重估单上（48 + 34 + 24 + 20 + 6.8 + 4.8 + 3.2 = 140.8，与其余单据反向相抵后净 127.2） |

**两处根因判定（重要，避免下次重复调查）**

1. **这 904.20 是 2026-12-05/06/14 造数期的残留，不是产品缺陷**。取证：7 张 `VOID` 凭证的 `updated_time − created_time = 48 微秒`（创建即作废，人工点两次不可能），`created_by / updated_by` 全为空；3 张缺凭证的单据 `created_time` 与 `audit_time` 相差不到 1 秒且 `created_by` 为空。它们都是早期用 SQL 直接造的演示数据，`markApproved` 里「库存 + 凭证 + 应付」是同一事务，真实审核路径不会留下「单据 APPROVED 但无凭证」。
2. **凭证作废与业务回滚在系统里本来就不联动，这是有意的**。`FinanceService.voidVoucher` 只把 `POSTED → VOID`，不动业务单据与库存；M57 的 note 已写明「属于真错账，需走单据作废/红冲纠正」。**不做「一键补账」的理由**：补账要同时改「1405 + 2202 应付 + 账龄」三处（采购入库记账是 `post` + `ensurePayable` 两件事），而且「这笔业务到底该不该存在」是财务判断——系统替财务决定会让账变得更不可信。M41/M42 的补账接口能自动化，前提是那两类流水**本来就该记账、只是历史版本没记**；这里的单子连「该不该有」都不确定。

**为什么不新建处置工具**：`M57 voucher-gap` 已经给出 `MISSING / VOIDED / UNKEYED / MATCHED` 四档与逐单金额，页面上的「按单据」tab 可筛选、可看到凭证号与状态。缺的不是「看得见」，而是「谁来判」——这一步交给人。

**给后续的真待办**：演示库要修平这 904.20，走运维动作（删掉那 7 张造数凭证对应的库存流水 + 3 张造数单据，或按单据正常走作废/红冲），不进产品代码。真正的产品缺陷在另一头：`RECEIPT_UNSPLIT`——本期 69 笔完工入库有 65 笔没带材料分项（涉及 4,806.92），根因是 **MES 完工入库推送载荷未带料/工/费分项**（M86 已在 ERP 侧支持拆行），下一组件应在 MES 侧补齐。

> **M91 的订正（重要）**：上句把 `RECEIPT_UNSPLIT` 的根因判给 MES 是**错判**。MES 从 M22-C 起载荷就带三项、ERP 的 `OpenApiWriteService.stampCostBreakdown` 也会写；真因在 ERP 侧两条链，见 M91。

## M91 完工入库成本分项回填与分批分摊（V85）

**结论先行**：`RECEIPT_UNSPLIT`（真机 70 笔完工入库里 65 笔无材料分项 / 4,606.9174）不是 MES 没推分项，而是 **ERP 侧两个缺陷**：① **成本重估链只写 `inv_cost_adjust`、从不回填 `inv_transaction` 的三列分项**——完工按默认价暂估（无分项）→ 重估后金额对了、分项永远 `NULL`；② `stampCostBreakdown` 按 `biz_type + biz_id` 一次刷全部流水行，同一 MES 单据逐件/分批入库多行时**每行都扛工单总额**。真机取证：69 条 `MES_IN` 仅 4 条有分项，`WO-M59A-2` 两条 12.80=(3.20+8.00+1.60) / 19.20=(4.80+12.00+2.40) 属正确形态，`WO202612240004` 两条都 `material=200` 属整额重复写。

**三条口径（用户确认）**：① 历史 65 笔**不编造分项**（宁缺不假，只从「下一次重估」开始正确）；② **「三项和 = `cost_amount`」不当不变量**——M87 差异结转与费用分摊走 `adjustByInbound(..., null,null,null)`，只改金额不传分项，会合法地破坏该等式，故只在「重估写入那一刻」校验、不符只 `WARN`；③ V85 只修「整额重复写」一种形态，差异结转造成的「和不符」一律不动（把差异摊进材料比不修更错）。

**改动清单**：迁移 `V85__receipt_breakdown_backfill.sql`（`grp/step1/step2/step3` CTE + UPDATE + `DO $$ ... RAISE EXCEPTION` 守卫）；`InvCostAdjustService` 新增 `stampBreakdownOnReceipts` / `shareOf`（末批吞尾差）/ `sameAmount`（0.0001 容差）并在 **4 个 return 前**调用（含 `SKIPPED` 分支）；`OpenApiWriteService.stampCostBreakdown` 把分项从整额 wrapper 里摘出，改走 `stampBreakdownByQuantity` 按 `quantity` 分摊（数量合计 ≤ 0 时整额落第一行）；`ProductionCostSummaryService` 的 `RECEIPT_UNSPLIT` 文案删掉错误的「MES 未推送」。

**测试 16 例全绿 + 两处反向验证**：`ReceiptBreakdownBackfillTest`（T1–T16，含 `runV85()` 直接用 `jdbc.execute` 重放整段脚本——`ScriptUtils` 按分号切分会切碎 `DO $$`）。首跑挂 11 例，根因是**造数金额恰好等于目标成本 → 走 `SKIPPED` 分支 → 不回填**（真机大量场景同形），故在 `SKIPPED` 分支补回填。反向验证两次均变红并已恢复：`sameAmount` 恒 `false` → T6 红（`updated_time` 变化）；`shareOf` 去掉 `last` 分支 → T5 红（3.3333 而非 3.3334）。回归 8 类 138 例全绿（`ReceiptBreakdownBackfillTest` 16 + `ReceiptCostSplitTest` 19 + `CostAdjustTest` 16 + `CostRealizedFlowTest` 13 + `OverheadAllocationTest` 19 + `ProductionVarianceCloseTest` 19 + `ProductionCostSummaryTest` 17 + `WorkOrderCostTest`/`OpenApiCostTest` 等 19）。

**真机验收（2026-12-26，V85 已执行 28ms / UPDATE 0 行因手工已修好）**：临建开放应用拿明文 secret（`inventory:write` scope；首次 503 是因 `yichen-redis` 容器 `Exited`，`docker start` 后恢复）。端到端：入库 `WO-M91-E2E-1` 10 件 ×10 = 100 → `cost-adjust` target 120 / 材料 70 / 人工 40 / 费用 10 → `ADJUSTED`（`CA20261226-257`，100→120）；再发一次 `SKIPPED`（`CA20261226-258`，幂等）。查库：`MES_IN` 行三列 70/40/10 合计 120，另有 `COST_ADJ` 20 一条；`WO202612240004` 两行 `material` 由 200 → **各 100**（cost 各 100），`WO-M59A-2` 一字未变。

**报表口径确认**：`receiptUnsplitCount` 仍 65（新增那笔已回填不计入），`receiptCount` 70 / `receiptAmount` 4,938.9174 / `receiptSplitAmount` 332 / `receiptMaterialAmount` 4,884.9174 / `receiptFeeAmount` 54。**恒等式是「材料 + 工费 = 完工总额」而不是「= 拆行金额」**——材料列含「未拆行的整额」（它只能当材料），4,884.9174 + 54 = 4,938.9174。

**浏览器回归** `e2e/m91-receipt-breakdown.mjs` **12 OK / 0 FAIL / 0 页面错误**，2 张截图。两条脚本纪律：① 页面金额带千分位（`4,938.92`），比对前先 `replace(/,/g,'')`；② 报表恒等式按上条口径写，别按「材料+工费=拆行金额」写（首版就是这么红的）。

**验收造数已清理**（`WO-M91-E2E-1` 的 10 件库存与 120 元成本、`MES_IN` + `COST_ADJ` 两条流水、`CA20261226-257/258` 两张重估单、`PROD_RECEIPT` 与 `COST_ADJUST` 两张凭证、物料在 WH01 的 `inv_stock` 与今日快照、两个临时开放应用已 `DISABLED` 且幂等表清空）。清理后核对：该工单流水 0 / 重估单 0 / 仓 1 库存 0 / 两笔凭证 0，有分项的有效 `MES_IN` 仍为原来那 4 行。

**明确不做**：报表 join `inv_cost_adjust` 补分项（一条流水对多条重估单会重复计数）、给 `inv_transaction` 加「分项来源版本」列、完工强制必填分项、动 `adjustCost` 语义、改 MES 侧。设计见 `docs/receipt-breakdown-backfill-design.md`。

## M92 财务报表 Excel 导出（统一内核 + 首批六张报表）

**为什么做**：对真机做财务体检，四项硬指标全绿（试算平衡借贷差 0、资负表 `91998.4157` 平衡、现金流 `balanced true` 且间接法与直接法 `953.10` 相抵、利润表平衡），唯一缺口是**全仓没有任何 Excel 导出能力**——六张报表只能看不能带走。

**方案**：POI 5.4.1 `SXSSF`（窗口 200、压缩临时文件）+ 前端独立 axios 下载 blob。否决了 DOM→CSV、前端 SheetJS 拼表、base64 塞 `Result`、纯 CSV、EasyExcel、POI 6.x，以及**用 fastexcel 替换 POI**（用户连问两轮后明确维持 POI：SXSSF 速度与 fastexcel 接近，而 fastexcel reader 丢弃样式、会把 15 例测试的读回断言废掉一半）。12 条决策里最关键的四条：导出调**同一个 Service**（不给导出第二份口径）、金额写**数值单元格 + `#,##0.00`**（财务要续算）、合计写**算好的值不写 `SUM()` 公式**、行数上限 **50,000** 超了抛 10001。

**改动清单**：`docs/report-export-design.md`（216 行设计 + §11 实测）、`yichen-erp-finance/.../export/{ExportColumn,ExportRow,ExportSheet,ExcelExporter,ExcelResponse,ReportExportAssembler}.java`、六个端点（`FinanceController` 资负表/现金流、`ArapController` 利润表、`LedgerController` 明细账/总账、`report/AnalysisController` 账龄）、父 `pom.xml` + `finance/pom.xml`（POI）、`yichen-erp-admin/src/test/java/com/yichen/{ExportKernelTest,ReportExportTest}.java`、`yichen-erp-ui/src/utils/download.ts` + 五个页面按钮、`e2e/m92-report-export.mjs` + 5 张截图、`AGENTS.md` 坑 176~180。

**测试**：内核 6 例 + 报表 15 例，共 21 例；两处反向验证（金额写成字符串 → 3 例红；合计写成公式 → 3 例红）均先红后恢复。回归 9 类 **115 例 0 失败**。

**真机验收**：六个端点全 200，文件名 `资产负债表_2026-12-26.xlsx` / `应收账龄_2026-12-26.xlsx` …；解包 xlsx 与接口逐项比对——资负表「资产合计 91998.4157 + 校验通过」、利润表「净利润 2133.4157 / 毛利 1079.4583」、现金流「净增加 -17046.9 / 期末 2953.1 / 间接法 953.10 校验通过」、账龄「合计 4 家 · 未结 2450 · 逾期 682」、明细账 468 笔末行「期末余额 73948.2841 借」、总账「合计 81260.3777 / 7312.0936 / 73948.2841」。

**浏览器回归**：`e2e/m92-report-export.mjs` **43 OK / 0 FAIL**，六页各点一次导出并真的收下下载（文件名前缀 + 体积 + 无错误提示条），负向两条（按业务员分组置灰、明细账默认选科目即可导）。

**本轮踩到并写进 AGENTS 的坑**：176 不带 `clean` 的 `package` 可能打出时间新内容旧的 fat jar（判据：`ps -o lstart` 比对进程与 jar mtime）；177 下载文件名以后端 `filename*=UTF-8''` 为准，前端兜底名看不到；178 导出列名必须与页面表头同词同序（总账「月初/月末余额/凭证张数」、账龄「最长逾期」）；179 Playwright 点 `el-radio-button` 要 `getByText` 不能 `getByRole('radio')`；180 `ExportSheet` 是普通类（`getColumns()`）且 `CellStyle` 无 `getFont()`（要强转 `XSSFCellStyle`）。

## M93 主数据 Excel 导入（物料 / 客户 / 供应商，统一导入内核）

**为什么做**：M92 解决「报表出得去」，M93 解决「主数据进得来」——三张主数据此前只能一条条点「新建」，客户/供应商上百条就是上百次表单。对标 SAP 的 LSMW / 金蝶的「引入」、用友的「导入」，只做「模板 + 逐行校验 + 整份原子写入」，不做字段映射配置。

**方案**：`ExcelImportReader`（POI 全量读，`MAX_ROWS=5000`，判 ZIP/OLE2 头区分 xlsx/xls）+ `ImportSpec<T>` 声明式三件套（列定义 / 预取外键 / 行映射 + 字段校验）+ `ImportKernel`（读表头 → 缺必需列整份拒 → 读全部行 → 批量查重 → 逐行 map/check/文件内查重 → **有错一行都不写** / 无错逐条 insert）。同时把 M92 的导出内核 5 个类从 `finance` 下沉到 `common`（`base` 要生成模板、`report` 要导出，业务模块不允许互相依赖）。

**否决**：CSV/.xls 导入、部分成功、upsert、导入历史表、异步导入、字段映射配置、dryRun 回逐行数据、错误清单下载 Excel、单据导入、批量修改/删除、前端 SheetJS 解析。

**改动清单**：`docs/master-data-import-design.md`（§0~§13，含 §12 实测与 §13 实施偏差）、`V86__master_data_import.sql`（三个 BUTTON 权限 + 授 ADMIN，动态取号一行一条 INSERT）、`common/excel/{ExcelExporter,ExcelResponse,ExportColumn,ExportRow,ExportSheet}.java`（git mv 自 finance）、父 `pom.xml`（钉 `commons-compress 1.27.1`）+ `common/pom.xml`（+poi）/`finance/pom.xml`（−poi）、`base/imports/` 13 类、三个 Service 各加 `insertAfterBatchCheck`、三个 controller 各加模板/导入两端点、`common/spi/UserDisplayPort.idsByUsernames` + 实现、`openapi/OpenApiQueryService.applyTime` 补 id 兜底排序（D17）、`application.yml` multipart 10MB、`ImportKernelTest`（16 例）+ `MasterDataImportTest`（14 例）、前端 `api/base.ts`（`importTemplate`/`importExcel`）+ `BaseList.vue`（导入弹窗三步）+ 三页传 `import-perm`、`e2e/m93-master-import.mjs` + `m93-make-xlsx.py` + 7 张截图、`AGENTS.md` 坑 181~184。

**测试**：30 例（内核 16 + 集成 14）全绿；两处反向验证（模板加 title 行 → `templateColumnCounts`/`templateUrlSheetStartsWithHeader` 红；`orderByAsc(idColumn)` 改 `orderByDesc` → `incrementSyncStableOrder` 红）已恢复。同批回归 M92 的 `ExportKernelTest` 6 + `ReportExportTest` 15，4 类合计 **51 例 0 失败**。MES 侧 `MaterialSyncTest` 8 例全绿（跨仓回归）。

**真机验收**：V86 于 13:08:34 执行成功；三模板 200（5,604 / 5,585 / 5,279 B）；坏文件 4 行报 4 条（重复两行互指、缺名称、负价）；缺列文件 `10001 缺少必需列：物料名称`（并回显当前表头）；真导入 5 行后逐列核对 `purchase_price 2.2500 / tracking LOT / shelf_life_days NULL / status ENABLED / tenant_id 1`；无 token 401、摘权限 10003、插回复验通过；二次导入 5 行全报「已存在」。

**浏览器回归**：`e2e/m93-master-import.mjs` **34 OK / 0 FAIL / 0 页面错误**，连跑两遍结果一致（脚本自带开跑前清理 + 收尾删 7 行，`deleted=false` 复核为 0）。

**本轮踩到并写进 AGENTS 的坑**：181 把 POI 类下沉到 common 后 `commons-compress` 被 testcontainers 抢成 1.24.0（`NoSuchMethodError: ZipArchiveOutputStream.putArchiveEntry`，12 例 error）；182 MP 3.5.5 `orderByAsc` 没有 String 重载且不认 `BaseEntity::getId`（7 个调用点各传本实体 getter）；183 `el-upload` 重开弹窗再选同一文件不触发 `on-change`（必须 `:key` 重建组件）；184 行级错误必须 `Result.data` + `failed>0`，且 record 的 `display()` 不会被序列化。

## M94 客户档案批量变更（选中多行改一个字段）

**为什么做**：M93 解决「主数据进得来」，M94 解决「一批客户批量调属性」——调整账期、改信用额度、换归属业务员时，此前只能一条条点编辑；客户上百条时「全员把账期从 30 天改成 45 天」要改上百次。对标 SAP 的批量维护（MASS）、金蝶的批量修改，只做「选中 N 行 → 改一个字段 → 改成同一个值」，不做条件批量、不做 Excel 驱动。

**方案**：`CustomerBatchField` 白名单 5 个字段（`salesmanId` / `creditDays` / `creditLimit` / `creditCheck` / `creditOverdueDays`），服务端按 `field` 解析并复用单条语义的校验；查全字段实体比较，**值没变的行不写库**（`unchanged` 单独计数），一条 `LambdaUpdateWrapper` 批量写；一次上限 200 行；`status` 刻意不进白名单（客户状态在销售侧零校验，批量「停用」只会误导）。

**改动清单**：`docs/customer-batch-update-design.md`（§0~§12，含实测）、`V87__customer_batch_update.sql`、`base/dto/{CustomerBatchField,CustomerBatchUpdateRequest,CustomerBatchUpdateResult}.java`、`base/service/CustomerBatchUpdateService.java`、`BaseCustomerController`（+`POST /batch-update`）、`CustomerBatchUpdateTest`（15 例）、`MasterDataImportTest`（补租户上下文）、前端 `api/base.ts` + `BaseList.vue` + `Customer.vue`、`e2e/m94-customer-batch-update.mjs` + 6 张截图、`AGENTS.md` 坑 185~190。

**测试**：15 例全绿（43s）。反向验证三条有效：去掉「同值跳过」→ T7/T8 红；缺失 id 改静默过滤 → T6/T12 error；上限 200→2000 → T9 红。**第四条不成立**：`creditLimit` 换 `Objects.equals` 后 T8b 仍绿——`parse()` 已 `setScale(4)`，与库里 `DECIMAL(18,4)` 等价，`compareTo` 只是防御性，已按事实改写用例 `@DisplayName` 与设计 §8。

**回归踩到 M93 遗留缺陷**：`MasterDataImportTest` 与 M94 同跑时 M93 有 1 failure + 5 error，全是 `null value in column "tenant_id"`——M93 测试类从不设 `TenantContext`，单独跑靠别的类残留 ThreadLocal 才绿。补 `@BeforeEach/@AfterEach` 后两类同跑 29 例全绿；另三类（`CreditLimitTest` 15 / `SalesmanAgingTest` 18 / `PaymentTermTest` 9）全绿。

**真机验收（全项通过，数据已清理）**：V87 落库（权限 `id=205`，已授 ADMIN）；用 M93 导入造 10 条 → 改业务员 `updated 10`；同值再提交 `updated 0 / unchanged 10` 且 10 条 `updated_time` 同一时刻；改账期 45 通过、366 → `10001 账期天数必须在 0~365 之间`、额度 -1 → `10001`、`field=status` → `10001 不支持批量修改`、混入不存在 id → `10004` 且其余行未动；摘 admin 该权限后 `10003`，插回复验 `updated 1`；`sys_oper_log` 三条留痕（含失败两条）；验收客户逻辑删除 10 行、复核为 0。

**浏览器回归抓出两个真实前端缺陷（后端全对）**：① `customerApi` 没挂 `batchUpdate`，`canBatch` 为假 → 客户页**静默不渲染**多选列与按钮（控制台零报错）；② `submitBatch` 用 `Number(r.id)` 把雪花 id 精度抹掉 → 每次 `10004 客户不存在或已删除`。修 `customerApi = { ...makeApi(...), batchUpdate }` + `String(r.id)` 后 **22 OK / 0 FAIL**（6 张截图）。第 ② 条正是「真机 curl 过、浏览器必错」的典型：curl 手写精确 id 永远发现不了。

**本轮踩到并写进 AGENTS 的坑**：185 测试类不自己设 `TenantContext` 会「单独跑绿、批量跑红」；186 `hasAnyAuthority` 引用库里不存在的权限码静默降级 + ADMIN 无通配；187 Docker VM 磁盘满表现为整类 testcontainers error（先 `docker builder prune -f`）；188 前端 `Number(row.id)` 把后端 Long→String 的防精度设计又丢回去（e2e 的 `JSON.parse` 同犯）；189 `api` 对象没挂方法 → 页面静默不渲染功能；190 TS 箭头函数体换行接 `as` 报 `')' expected`。

## M95 雪花 id 精度治理（修 2 处现存缺陷 + 构建期门禁）

**为什么做**：M94 批量变更栽在 `Number(row.id)` 上（真机 curl 全过、浏览器每次 10004）后，把「前端把 19 位 id 当数字」这条线彻底搜了一遍。结论：后端 `JacksonConfig` 已把 `Long`/`long` 全局 `ToStringSerializer`（下发字符串），风险全在前端——`api/*.ts` 里 **552 处** `id: number` 是类型谎话，且已经造成 3 起缺陷，其中 **2 起还没修**。

**两个真实缺陷（真机证据）**：
1. **成本重估单详情永远拉不到**：`CostAdjust.vue` 用 `getCostAdjust(Number(row.id))`；真机同一张单 `.../cost-adjusts/2136642581218516993` → `0`，`.../2136642581218517000` → `10004 成本调整单不存在`。`catch` 里「失败时保留列表行数据」，而列表接口返回同一实体全字段 → **抽屉内容看着完全正常，只有抓网络才看得见那条 10004**。
2. **内置超级管理员的删除按钮一直亮着**：`RoleList.vue` 写 `:disabled="row.id === 1"`，后端下发 `"1"` → 严格比较恒 `false`。后端有守卫（`DELETE /system/roles/1` → `10001 内置超级管理员角色不允许删除`），删不掉，但「能点、点了报错」是明确的可用性缺陷。

**方案**：修这 2 处 + 新增 `yichen-erp-ui/scripts/check-id-precision.mjs` 门禁（4 条规则：`Number(x.id)`、`parseInt(x.id)`、`x.id === 数字`、`+x.id`；注释行跳过、规则刻意窄不误伤金额/数量），挂 `prebuild` → `npm run build` 前置执行 → CI 前端 job **零改 workflow** 就带上。552 处类型声明统一改 `string` 列为后续按模块分批（`docs/snowflake-id-precision-design.md` §11 给了顺序与规模）。

**改动清单**：`docs/snowflake-id-precision-design.md`（新建，11 节）、`yichen-erp-ui/scripts/check-id-precision.mjs`（新建）、`package.json`（+`prebuild`）、`CostAdjust.vue`（`row.id` 原样传）、`api/inventory.ts`（`getCostAdjust(id: string | number)`）、`RoleList.vue`（`String(row.id) === '1'`）、`e2e/m95-id-precision.mjs`（新建 7 项断言）+ 2 张截图、`AGENTS.md` 坑 191。**零迁移、零后端改动。**

**验证（先红后绿，全是实测）**：
- 门禁修前基线命中 **2 处**（R1 `CostAdjust.vue:183`、R3 `RoleList.vue:23`），扫 102 文件无误报；
- e2e 修前 **5 OK / 3 FAIL**（删除按钮 `disabled=false`、详情 `10004`、无 `data.id`）→ 修后 **8 OK / 0 FAIL**（`disabled=true`、`code=0`、`data.id=2136642581218516993` 与请求 id 逐字一致、抽屉单号 `CA20261226-256` 与列表一致）；
- 门禁反向验证：把 `CostAdjust.vue` 改回 `Number(row.id)` → `npm run build` **`exit=1`** 被 `prebuild` 拦下（tsc/vite 未启动）；恢复后门禁 0 处、`vue-tsc` 0 错误、`built in 9.95s`。

**本轮踩到并写进 AGENTS 的坑**：191 雪花 id 的同类缺陷都是「静默失败」（`catch` 吞掉 + 列表与详情同构 → 界面看不出），靠规范记不住必须有会失败的脚本；`id` 与数字字面量比较一律先 `String()`。

## M96 前端 id 类型收口第 1 批：`base.ts`

**做什么**：设计文档 §11 排的分批清单第 1 项——把 `BaseData.id?: number` 改成 `string`（后端 Long 全局序列化成字符串，number 是谎话），连带把被它波及的页面与 API 入参签名一起改对。

**实测纠正了设计里的一个判断**：§11 原写「`base.ts` 2 处，最小切口」。真做下去是 **1 个声明 + 15 处连带**：
- 改声明后 `vue-tsc` 立刻报 8 处，分布 7 个页面——全是「把 `warehouses[0].id` 塞进 `warehouseId?: number` 的表单/明细草稿」：`inventory/Check.vue`、`Disposal.vue`、`StatusTransfer.vue`、`Transfer.vue`、`purchase/Receive.vue`、`sales/Delivery.vue`、`report/Analysis.vue`；
- 顺着改下去又多 10 处**入参签名**：`listStocks` / `createTransfer` / `createStockTransfer` / `listDisposalCandidates` / `createSerialDisposal` / `updateSerialDisposal`（含 `items[].serialId`）/ `SerialDisposalCandidate` / `InvSerialDisposal.id` / `purchase.getOrder` / `sales.getSalesOrder` / `report.purchasePriceReport`；
- 还有 4 处 **`Record<number, …>` 拿 id 当键**（盘点页 `batchOptions` + `grouped`、出库页 `batchOptions`）必须改 `Record<string, …>`，否则 tsc 报 `index expression is not of type 'number'`——运行时症状是对象里多一条 `undefined` 键。

**改动清单**：`api/base.ts`（`BaseData.id` → `string`、注释改写）、`api/inventory.ts`（10 处入参/接口字段）、`api/purchase.ts`、`api/sales.ts`（`getOrder` / `getSalesOrder` 放宽 `string | number`）、`api/report.ts`（`purchasePriceReport.materialId` → `string`）、7 个页面（表单草稿 id、`ref<number|null>` → `string|null`、`Record` 键）；新增 `e2e/m96-id-type-smoke.mjs` + 5 张截图。**零后端、零迁移、零运行时逻辑改动**（TypeScript 类型在编译期擦除）。

**验证**：`vue-tsc` 0 错误 → `npm run build` 通过（`prebuild` 门禁 0 处，`built in 10.45s`）→ e2e 冒烟 **14 OK / 0 FAIL / 1 SKIP**（物料 16 行 / 客户 4 行 / 供应商 4 行 / 台账 20 行；盘点·调拨·状态转移「新建」抽屉均能打开并发出 `listStocks`；处置单「详情」抽屉带出单号；采购入库·销售出库「生成单据」能开抽屉；经营分析价格趋势出数；全程无 pageerror、无 `code≠0`）。SKIP 的一条是「处置单没有草稿行」——编辑按钮只对草稿出现，库里无草稿单，属合理跳过。

**留给后续**：§11 第 2~5 批（`inventory.ts` 63 / `finance.ts` 164 / `purchase`+`sales` 118 / 其余 205），每批按 §11.1 的三层自检走。

## M97 前端 id 类型收口第 2 批：`inventory.ts`

**做什么**：§11 第 2 项——把库存模块 API 层的 id 全部改字符串。机械替换三类：块级 `xxxId?: number` **30 处**、内联 `xxxId: number`（明细/入参字面量）**28 处**、`getXxx(id: number)` **11 处**（放宽成 `string | number`，只用来拼 URL）。

**逐行复核**：`diff` 88 行改动全是 id 相关，`quantity` / `price` / `realQty` / `safetyQty` 一个数值字段都没被误改（这条复核必须做——正则批量改最容易连累数量字段）。

**连带只有 2 个页面 10 处**（比第 1 批顺）：`Opening.vue`（`EditRow.materialId/warehouseId`、批量加序列号草稿）、`Stock.vue`（`safetyForm` / `adjustForm` 的 `materialId/warehouseId`、`txMaterialId = ref<number|undefined>` → `string|undefined`）。原因是 `inventory.ts` 的消费者集中在库存模块内部，不像 `BaseData` 被 7 个模块共用。

**改动清单**：`api/inventory.ts`（88 行）、`views/inventory/Opening.vue`、`views/inventory/Stock.vue`；新增 `e2e/m97-inventory-id-types.mjs` + 11 张截图。**零后端、零迁移、零运行时逻辑改动**。

**验证**：`vue-tsc` 0 错误 → `npm run build` 通过（门禁 0 处，`built in 11.55s`）→ e2e **19 OK / 0 FAIL / 0 SKIP**：台账 20 行 + 「流水」抽屉 50 行（验证 `listTransactions(materialId: string)`）、安全库存/调整库存弹窗各带 2 个下拉、仓库 4 行、盘点 9 行 / 调拨 4 行 / 状态转移 14 行且三个「新建」都能开、期初「批量加序列号」弹窗、盘点·调拨·成本重估·处置四个详情抽屉全部按 id 拉到真数据（`CK20261221-001` / `TF20261217-002` / `CA20261226-256` / `SD20261224-002`），全程无 pageerror、无 `code≠0`。

**踩到的坑（纯 e2e 假红，已写进设计 §11.2）**：抽屉点开不等入场动画就数可见元素 → `count=0` 假红；`goto` 后不等表格渲染就数行 → `0 行` 假红。单独跑绿、连跑红就是等待问题，已固化成 `gotoPage()`（等 `.el-table` 可见 + 600ms）。

## M98 前端 id 类型收口第 3 批：`finance.ts`

**做什么**：§11 第 3 项、也是最大的一批——财务 API 层全量 id 改字符串：**97 个块级 id 字段 + 102 个内联 `xxxId` + 53 个 `getXxx(id: number)` → `string` / `string | number`**，共 328 行改动。覆盖凭证、应收应付、票据、发票、报销、银行对账、期初余额/往来、报表全链路。`diff` 复核：改动全是 id 相关，金额/数量/日期字段零误伤。

**连带 8 个页面 16 处**，全是「页面里拿 id 当 number 用」：
- `ArapStatement.vue`：`partnerId` ref → `string`；
- `BankRecon.vue`：`editingLineId` / `pickedLineId` 两个 `ref<number | null>` → `string | null`；
- `BillPayable.vue` / `BillReceivable.vue`：`onSupplierChange(supplierId?: number)` / `onCustomerChange` / `loadPayables` 参数 → `string`；
- `Expense.vue`：`editingId` → `string | null`；
- `Invoice.vue`：`TargetOption.id`、`createForm.targetId`、红冲行 `originalItemId/materialId`；
- `Opening.vue`：`PartnerOption.id`、`ArapEditRow.partnerId`、`Map<number, PartnerOption>` → `Map<string, …>`、`Set<number>` → `Set<string>`、`rememberPartner(id)`；
- `Receivable.vue`：`CollectionLogRequest.receivableId` 初值 `0` → `''`（传 0 后端会当成「不存在的应收」，改成空串由后端报「必填」更清楚）。

**一处没有用类型断言糊**：期初往来 `submitArap()` 里 `.filter(l => l.partnerId && l.amount > 0)` 之后 `partnerId` 仍推不出非空，改成类型守卫 `.filter((l): l is ArapEditRow & { partnerId: string; amount: number } => …)`——过滤即证明非空，交回类型系统担保，不用 `as string`。

**改动清单**：`api/finance.ts`（328 行）+ 8 个财务页面；新增 `e2e/m98-finance-id-types.mjs` + 6 张截图。**零后端、零迁移、零运行时逻辑改动**。

**验证**：`vue-tsc` 0 错误 → `npm run build` 通过（门禁 0 处，`built in 10.10s`）→ e2e **39 OK / 0 FAIL / 0 SKIP**：21 个财务路由逐页可开且无 `code≠0`（凭证 20 行 / 余额表 23 / 明细账 3 / 应收 20 / 应付 20 / 利润表 21 / 发票 20 / 会计期间 12 / 固定资产 2 / 期初 3 / 制造费用 60 / 预付 3 / 报销 8 / 应收票据 6 / 应付票据 5 / 银行对账 1 / 对账看板 1；存货跌价、往来对账单首屏空态），应收「收款」与应付「付款」弹窗都能开，发票详情按 id 拉到 `HZ20261224-001`，往来对账单按往来单位出「客户往来对账单」，资产负债表 47 行 / 现金流量表 26 行都渲染出金额。

**新踩的 e2e 坑**：往来对账单的往来单位选择器是 `el-select` 的 **remote 模式**——不输入关键字就不发搜索请求，选项恒为空，第一版断言因此被 SKIP 掉（而这条正是 `partnerId: string` 的验证点）。修法是 `fill('C')` 触发搜索再挑可见项。

## M99 前端 id 类型收口第 4 批：`purchase.ts` + `sales.ts`

**做什么**：§11 第 4 项——采购与销售两个单据 API 层全量 id 改字符串：**purchase.ts 60 处 + sales.ts 56 处 = 116 处**，另**被迫并入 `quotation.ts`（16 处）与 `purchaseQuotation.ts`（20 处）**，合计 **152 处 / 约 190 行**。原因：销售报价页 `form` 的类型是 `SalesQuotation & { items }`（定义在 `quotation.ts`），销售订单页 `form.salesmanId = c.salesmanId` 又依赖 `BaseData.salesmanId`——不一起改，`vue-tsc` 归不了零。第 5 批剩余文件因此从 12 个降到 10 个。

**连带 7 个文件 15 处**，且高度同构：
- **手写 `doAction(fn: (id: number) => …)` 在单据页重复 6 次**（采购订单 / 采购申请 / 采购报价 / 销售订单 / 销售报价 × `doAction` + `doActionRaw`）→ 统一 `(id: string | number)`。它只是把 `row.id` 转手丢掉的行为函数，不需要更窄的类型。
- `ref<number>()` 存下拉选择：`convertSupplierId` / `autoConvertingId`（采购申请）、`supplierId`（采购退货筛选）、`customerId`（销售退货筛选）、`editForm.customerId`（信用改额度）、`compareMaterialId`（比价）。
- 表单草稿里的来源单据 id：`purchase/Return.form.supplierId`、`sales/Return.form.deliveryId`——第 3 层自检（表单草稿与 `ref`）再次命中。
- **`BaseData.salesmanId` 从 `number | string` 收成 `string`**：M96 当初留联合类型是「历史数据两种都有」的保守选择，本轮销售订单赋值直接报错，收窄后全仓 0 错误 → 说明没有地方真需要 number。

**改动清单**：`api/purchase.ts`、`api/sales.ts`、`api/quotation.ts`、`api/purchaseQuotation.ts`、`api/base.ts`（`salesmanId` 收窄）+ 7 个页面（`purchase/PurchaseOrder`、`purchase/Requisition`、`purchase/Return`、`purchase/Quotation`、`sales/CreditLimit`、`sales/Quotation`、`sales/Return`、`sales/SalesOrder`）；新增 `e2e/m99-purchase-sales-id-types.mjs` + 7 张截图。**零后端、零迁移、零运行时逻辑改动**。

**验证**：`vue-tsc` 0 错误 → `npm run build` 通过（门禁 0 处，`built in 9.18s`）→ e2e **29 OK / 0 FAIL / 0 SKIP**：12 个采购/销售路由逐页无 `code≠0`（采购订单 20 行 / 报价 9 / 申请 20 / 入库 20 / 退货 1 / 委外 8；销售报价 11 / 订单 20 / 承诺 5 / 信用 4 / 出库 20 / 退货 1）、采购订单与销售订单「详情」抽屉按 id 拉到**同一张单号**、采购退货选供应商出 7 行可退行、销售退货选 `SD20261225-003` 出 1 行、采购报价比价抽屉选物料查询无报错、信用「改额度」带出客户、采购申请「转采购订单」弹窗能开。回归 `m96`(14 OK) / `m97`(19 OK) / `m98`(39 OK) 全绿。

**反向验证**：把 `getOrder(id)` 改回 `id = Number(id)` → e2e 立刻 `FAIL 采购订单详情抽屉按 id 拉到同一张单`，且抓到 `api /v1/purchase/orders/2135986319891894300 code=10004 采购订单不存在`（27 OK / 2 FAIL）；恢复后 29 OK。

**三条 e2e 教训（都不是产品 bug，已写进设计 §11.4 与 AGENTS 195）**：
1. `fill('a')` 只能对 **remote** 下拉做；采购退货的供应商是本地 `filterable` + 中文名，输字母把选项滤空 → 假红「无可见选项」。
2. 弹窗断言要**同时认 `el-drawer` 与 `el-dialog`**；「比价」是 drawer，只数 `.el-dialog` 会报「未打开」。
3. **点按钮的正则必须精确到只读入口**：采购申请首行有「转采购订单」和「按默认供应商转单」两个含「转单」的按钮，后者是**直接建单的写操作**（还带 `MessageBox` 确认）。第一版 `/转单/` 模糊匹配点到了它——既误判「弹窗没开」，又差点写入脏数据（查库确认未落单）。改为 `/^转采购订单$/`。

## M100 前端 id 类型收口第 5 批：其余 11 个文件（**收口完成**）

**做什么**：§11 最后一项——报表 / 委外 / 序列号 / 审批 / 系统 / 开放平台 / 认证全量 id 改字符串：**214 处**（`report.ts` 52、`purchaseSubcontract.ts` 33、`serial.ts` 34、`reportSubcontract.ts` 25、`prepayment.ts` 18、`batch.ts` 14、`workflow.ts` 12、`auth.ts` 8、`role.ts` 8、`openapi.ts` 5、`org.ts` 5），设计表估「约 135」——同 §11.3 的原因：估的是块级声明，内联 `xxxId` 是它的两倍。

**连带 8 个文件 30 处**：`purchase/Subcontract.vue` 独占 13 处（`filters.supplierId`、`form.supplierId/warehouseId`、`opLines.keyId`、`refresh(id: number)`，改完全部自愈）；报表页筛选 `ref` 一批（`InventoryCost` 3 个、`SerialTrace` 2 个、`StockAging` 1 个、`SubcontractLedger` 1 个）；`base/Serial` 2 个；`finance/Prepayment` 3 个；`components/ApprovalTrace` 的 `bizId` 属性从 `number | string | null` 收成 `string | null`。

**本轮补上批量正则的盲区**：`xxxId: number` 能命中，**`xxxIds: number[]`（复数）打不到**——`applyLedgerReconcile(…, lineIds?: number[])`、`assignRolePermissions(id, permissionIds: number[])`、`LoginRequest.roleIds: number[]` 三处漏网，靠 `vue-tsc` 报 `RoleList.vue number[] 不能赋给 string[]` 才暴露。顺带清掉前几批机械替换留下的退化联合类型 `string | string`（5 个文件 9 处）与 `string | number | string`（`finance.ts` 3 处）。

**改动清单**：11 个 `api/*.ts` + 8 个页面/组件（`purchase/Subcontract`、`report/{InventoryCost,SerialTrace,StockAging,SubcontractLedger}`、`base/Serial`、`finance/Prepayment`、`system/RoleList`、`components/ApprovalTrace`）；新增 `e2e/m100-rest-id-types.mjs` + 8 张截图。**零后端、零迁移、零运行时语义改动。**

**验证**：`vue-tsc` 0 错误 → `npm run build` 通过（门禁 0 处，`built in 15.14s`）→ e2e **27 OK / 0 FAIL / 0 SKIP**：13 路由逐页无 `code≠0`、存货成本三个 tab（41/41/48 行）、委外台账按供应商筛 7 行、库龄分析按仓库筛 20 行、委外详情按 id 拉到 `SC202612-008`、序列号档案按物料筛 13 行、角色权限树 148 节点、用户编辑的角色多选可选出「超级管理员」。全量回归 m96–m100 合计 **128 OK / 0 FAIL / 1 SKIP**。

**反向验证**：给 `getSubcontract(id)` 注入 `id = Number(id)` → 立刻 `FAIL 委外加工单详情按 id 拉到同一张单` + `code=10004 委外加工单不存在`；还原后 27 OK。（教训：注入缺陷要写成语法正确的形式，第一版把 `{` 挤到赋值行同一行，整文件语法错，看起来像产品坏。）

**收口判定**：`src/api/*.ts` 里 id 的 `number` 声明**归零**；`src/views` 只剩 `BankReconBoard.vue` 的 `months = ref<number>(6)`（业务量，不是 id）。五批（M96–M100）合计 **700+ 处**，全程零后端、零迁移、零运行时语义改动。

## M101 应付付款排程与批量付款（V88，`PW` 付款批）

**做什么**：此前应付**只有逐张核销一个入口**——一次银行付款要覆盖 18 张到期应付，就得录 18 次、出 18 张凭证（1002 上 18 行贷方），而银行流水只有 1 行 −53,600.00，M81 的按金额一对一勾对根本用不上；也没有「这一批付了什么」的单据载体。M101 补这一块（对标 SAP `F110` 付款运行 / `F-53` 付款、Oracle Payments、用友/金蝶「付款单」）：**付款批** `PW + yyyyMMdd + 3 位`，形状钉死为「一个供应商 + 一种结算方式 + 一个付款日」（D1）——一笔汇款不可能跨供应商。

**核心口径**：**整批 1 张凭证**（用户决策，否掉「循环 `doSettle` 出 N 张」）：借 2202 每张应付一行（摘要「批量付款 PW… → YF…」，出纳在明细账上逐张对得上）、贷 1001|1002 一行合计；核销留痕**仍逐张落 `fin_settlement`** 并加 `batch_id`（核销单号 `HX` 不变）。因此「一次核销一张凭证」这个不变量分叉：带 `batch_id` 的核销行**禁止单独作废**，`ArapService.reverseSettlement` 直接拒绝并点名批号（D4）；要退就作废整批（红冲 `PAYMENT_RUN_REVERSAL` + 回退 N 张应付 + 核销行置 `REVERSED` + `reversed_date` 落库）。**不接审批流**（用户决策）：批是「已经付掉了」的凭证载体，不是付款计划。

**排程候选**：`GET /finance/payment-run/candidates`，按供应商分组、组内按到期日升序，回「未结额 / 逾期天数 / 建议付款额（= 未结额，本项目没有付款条件主数据，账期在采购入库建应付时已算进 `due_date`）」，另带该供应商未冲抵预付余额**仅参考**（不做自动抵扣，D7）。三条口径细节：① **截止日缺省 = 今天**——首屏不该逼用户先选区间（坑 70 的入口校验陷阱，`candidatesDefaultDueToToday` 锁死）；② `includeOverdue=false` 是「**排除**逾期」，因此前端复选框写的是「隐藏逾期」且默认**不勾**（把字段名当文案会得到一片空白，实测首屏 0 组）；③ 汇总额（`totalUnsettled / dueCount / overdueCount`）**跟筛选走**，页面内自证、不与总账对账（坑 64，与存货估值表刻意相反）。

**守卫**：跨供应商/重复应付/超未结额/0 额/付款日未来 → 10001；关账月 → 30004 整批回滚；执行时按**当前**未结额重校（`unsettledAmount` 只作建批快照，供事后解释「当时为什么建议这么多」）；`post` 幂等靠 CAS（`update(patch, wrapper.eq(status,'DRAFT'))` 返回 0 行则回现状）。**`post` 里两条实现坑**：① `update(entity, wrapper)` 已由 `MetaObjectHandler` 填 `updated_time`，wrapper 再 `.set(updatedTime)` → PG `multiple assignments to same column`（坑 86 复现）；② 回填凭证号时 `updateById(patch2)` 忘了 `setId` → `WHERE id = null` 静默 0 行，症状是「凭证已生成、批次没有凭证号」。

**改动清单**：新增迁移 `V88__payment_run.sql`（`fin_payment_run` / `fin_payment_run_item` + `fin_settlement.batch_id` + 索引 + 权限 `fin:payment-run:view`(206, MENU) / `fin:payment-run:manage`(207, BUTTON)，动态取号逐条 INSERT）；`finance` 模块新增 `FinPaymentRun` / `FinPaymentRunItem` 实体、两个 mapper（`FinPaymentRunMapper.selectMaxDocNoIncludeDeleted`，坑 17）、`PaymentRunSaveRequest` / `PaymentRunCandidates` DTO、`PaymentRunService`（candidates/page/detail/create/post/voidRun/delete）、`PaymentRunController`（7 端点 + `/methods`）；`VoucherBizType` 加 `PAYMENT_RUN` / `PAYMENT_RUN_REVERSAL`；`ArapService` 加 `settleForRun` / `paymentRunVoucher`、`reverseSettlement` 与 `fillVoucherInfo` 的 batch 分支；前端 `api/finance.ts` 追加 7 个封装 + `views/finance/PaymentRun.vue`（候选分组勾选 → 建批弹窗可改付款额 → 台账 + 详情抽屉）+ 路由 + `views/layout/Index.vue` 手写 `menus`（坑 49 三处同批）；测试 `PaymentRunTest` **21 例**；浏览器回归 `e2e/m101-payment-run.mjs` + 3 张截图；设计 `docs/payment-run-design.md`（D1–D15 + 口径 + 表 + 接口 + 被否方案 + 风险 + 测试清单 + 验收口径）。

**验证**：`PaymentRunTest` 21 例全绿；受影响回归 16 类 **250 例全绿**（ARAP 账龄/对账单/票据×2/结算凭证/结算作废/预付/期初往来/银行对账/对账看板/报销×2/凭证断号/利润表/期初余额/委外结算）；真机 V88 已应用、权限 206/207 落库；真机走通四步：① `PW20261226-001` 两张应付全额 400（300 + 100）→ 执行出 `PZ20261226-257`，**整批只有 3 行**（2202 借 300、2202 借 100、1002 贷 400），两张应付 `SETTLED`、两条 `HX` 核销行带 `batch_id`；② 作废该批出红冲 `PZ20261226-258`（400/400），两张应付回 `OPEN`、核销行 `REVERSED` + `reversed_date=2026-12-26`；③ `PW20261226-002` 只对 003 部分付 100 → 执行出 `PZ20261226-259`（2202 借 100 / 1002 贷 100），003 转 `PARTIAL`（余 200 仍在候选区）；④ 页面上勾选 → 建批改 50 → 保存 → 台账多一行草稿 → 删除（脚本自清理，真机不留脏数据）；`vue-tsc` 0 错误、`npm run build` 通过（门禁 0 处）、e2e **21 OK / 0 FAIL**。

**反向验证**：脚本调优前有 4 条真 FAIL 暴露了三个真问题——① 首屏候选区 0 组（`includeOverdue` 语义反了）；② `.el-table` 用 `.last()` 指到候选表而不是台账表（改「标题相邻兄弟」定位）；③ 删除确认框 700ms 未渲染就点，草稿没删掉（改等 `.el-message-box:visible` + 等 DELETE 响应）。三条都不是产品逻辑错，但第 ① 条是产品缺陷（已修）。

## M102 应收收款排程与批量收款（V89，`RC` 收款批）

**做什么**：M101 把应付侧的「一次汇款 = 一张批」补齐了，应收侧仍是**逐张核销**——客户按对账单总额一笔回款结清 6 张出库单时，财务要录 6 次、出 6 张凭证（1002 上 6 行借方），而银行流水只有 1 行；也没有「这一笔收到了哪几张单」的单据载体。M102 照 M101 的形状补上（对标 SAP `F-28` 收款清账 / Oracle Receivables `Receipts Workbench`、用友/金蝶「收款单」）：**收款批** `RC + yyyyMMdd + 3 位`，「一个客户 + 一种收款方式 + 一个收款日」，**整批 1 张凭证**（借 1001|1002 合计一行 / 贷 1122 每张应收一行），核销逐张落 `fin_settlement`（`settle_type=RECEIVE`），**不接审批流**（钱已到账，审批一个既成事实没有意义）。

**本轮唯一的结构性新增是 `fin_settlement.batch_type`**：M101 只有 `batch_id`，批种靠 `settle_type` 能推断；进来第二种批之后「一个字段承载两类批」会让作废守卫退化成靠方向猜——原守卫写的是「`batchId != null` → 查付款批表」，收款批的核销行会被拿去查付款批、查不到就把 id 当批号念给用户。V89 加 `batch_type`（`PAYMENT_RUN` / `RECEIPT_RUN`）+ 回填 M101 的 3 行历史数据 + 组合索引，`reverseSettlement` 按它分流「去查哪张批表、把用户指向哪个页面」，`fillVoucherInfo` 的批次凭证回填 key 也带上 `biz_type`（两类批 `biz_id` 可能撞号，坑 201）。

**两条与付款侧不同的细节**：① 候选行带**催收概况**（催收次数 / 最近催收 / 承诺状态与天数），直接调 `CollectionLogService.fillCollectionSummary` 给查出来的应收整体补派生字段再读回来——M85 的 `promiseStatus` 是读时派生的（承诺日收到钱 = KEPT，核销作废又退回 BROKEN），自己算一份必然漂移；② `PREPAY` 的拒绝文案是「预收款冲抵本项目暂未开放」，**不能**像付款侧那样指向某个页面：预收是 `2203`、预付是 `1123`，本项目没有预收主数据与页面。

**改动清单**：新增迁移 `V89__receipt_run.sql`（`fin_receipt_run` / `fin_receipt_run_item` + `fin_settlement.batch_type` 与回填 + `idx_fin_settlement_batch_type` + 权限 `fin:receipt-run:view`(208, MENU) / `fin:receipt-run:manage`(209, BUTTON)，动态取号逐条 INSERT）；`finance` 模块新增 `FinReceiptRun` / `FinReceiptRunItem`、两个 mapper（`FinReceiptRunMapper.selectMaxDocNoIncludeDeleted`）、`ReceiptRunSaveRequest` / `ReceiptRunCandidates`、`ReceiptRunService`（candidates/page/detail/create/post/voidRun/delete）、`ReceiptRunController`（7 端点 + `/methods`）；`FinSettlement` 加 `batchType` 与两个批种常量；`VoucherBizType` 加 `RECEIPT_RUN` / `RECEIPT_RUN_REVERSAL`；`ArapService` 加 `settleForReceiptRun` / `receiptRunVoucher`、`settleForRun` 回填 `batch_type`、`reverseSettlement` 与 `fillVoucherInfo` 按批种分流；前端 `api/finance.ts` 追加 9 个封装 + `views/finance/ReceiptRun.vue`（候选分组 + 催收列 + 建批弹窗 + 台账 + 详情抽屉）+ 路由 + `views/layout/Index.vue` 手写 `menus`（坑 49 三处同批）；测试 `ReceiptRunTest` **22 例**；浏览器回归 `e2e/m102-receipt-run.mjs` + 3 张截图；设计 `docs/receipt-run-design.md`（D1–D17 + 口径 + 表 + 接口 + 被否方案 + 风险 + 测试清单 + §12 交付记录）。

**验证**：`ReceiptRunTest` 22 例全绿；相邻回归 7 类 **114 例全绿**（`PaymentRunTest` 21 / `SettlementReversalTest` 10 / `SettlementVoucherTest` 10 / `ArapStatementTest` 19 / `CollectionLogTest` 22 / `BillReceivableTest` 19 / `ArapAgingTest` 13）；真机 V89 已应用、权限 208/209 落库、M101 的 3 行核销回填 `PAYMENT_RUN`；真机走通四步：① `RC20261226-001` 两张应收全额 132 → `PZ20261226-260` **只有 3 行**（1122 贷 66 ×2、1002 借 132），两张 `SETTLED`、两条 `HX` 核销行带 `batch_id` + `batch_type=RECEIPT_RUN`；② 单笔作废被拒（`30002` 点名 `RC20261226-001` 与「收款排程」页）；③ 作废出红冲 `PZ20261226-261`（1122 借 66 ×2 / 1002 贷 132），两张应收回 `OPEN`、核销行 `REVERSED` + `reversed_date`；④ `RC20261226-002` 对逾期 71 天的 `YS20261221-002` 部分收 40 → `PZ20261226-262`，应收转 `PARTIAL`（余 60 仍在候选区）；页面上勾选 → 建批改 10 → 保存 → 台账多一行草稿 → 删除（脚本自清理）；`vue-tsc` 0 错误、`npm run build` 通过（门禁 0 处）、e2e **24 OK / 0 FAIL**。

**环境提示**：本轮首次跑 `ReceiptRunTest` 时 10 例 error（`CannotGetJdbcConnection` / `PostgreSQL connection refused`），查明是本机另一个仓库（`yichen-pay`）的 surefire 正在跑、其清理脚本按全局 label 删掉了本项目的 Testcontainers PG（坑 50）。代码一行没改，等它结束后重跑 **22/22 绿**——「单类跑挂在 JDBC 连接上」先看有没有别的 surefire 进程，别改代码。


## M103 客户信用放行单（V90，`RL` 放行单）

**做什么**：M47 的额度闸只有一个出口——改客户主数据（`credit_limit`），副作用是「这个客户以后所有单都能超额」，没有到期、没有对象、没有审批人、没有责任人。M103 补「单张订单放行单」（对标 SAP `VKM1`「已冻结的销售凭证」里的单张放行、Oracle Order Management 的 `Credit Check` 手工放行）：**一个客户 + 一张销售订单**，审批通过且未过期时豁免「额度超限」这一道闸，`RL + yyyyMMdd + 3 位`。**刻意不豁免逾期**（D2）：逾期阈值是显式配置的硬规则，要放行就去改阈值，那是有审计的动作；把两件事叠在一张单里会让「逾期的客户为什么能发货」永远查不清。

**五条规则**：一客户一张订单（R1）；只豁免额度、逾期照拦（R2）；有效期必填、缺省 +7 天、上限 +30 天、**过期靠读时判定不落状态**（R3）；`DRAFT→SUBMITTED→APPROVED`，`REJECTED`/`CLOSED`，撤销理由必填，只有 DRAFT/REJECTED 可删（R6，坑 18）；预算式的「已放行额度」不复用，放行金额只在审批那一刻定格成快照（R5）。

**这轮踩到的两个结构性细节**：
1. **「一单一张」的唯一索引谓词不含草稿** → 占位发生在**提交**这一刻。第一版只在建单时靠索引拦，结果第二张草稿提交时直接 `10005`（`DuplicateKeyException` 没被翻译），补了 `assertNoRunningRelease` 友好提示 + `catch` 兜并发。判据：**部分唯一索引的谓词里有状态枚举时，先问「哪个动作会跨进这个集合」**，拦截要挂在那动作上。
2. **过期单仍占着索引**：`valid_until` 不是索引列。不引入定时任务，改为**建单路径顺手关旧单**（`closeExpiredOfOrder`，`close_reason='已过期，被新单替代'`）——用户视角只是「重新申请一次」，旧单自动让位。

**前端**：`views/sales/CreditRelease.vue`（状态筛选 + 台账 + 建单弹窗带远程选单/有效期限制/理由必填 + 详情抽屉四个金额快照）、`SalesOrder.vue` 信用条加「已有生效放行单 ⭢ 单号/有效期/放行额」提示与「申请放行」入口（带 `orderId/orderNo/amount` 跳过去并自动开弹窗）、路由 + `views/layout/Index.vue` 手写菜单（坑 49 三处）。

**修复的共用缺陷（坑 203）**：`composables/useListQuery.ts` 的 URL 同步器不认「自己是不是当前页」，离开后仍会用**本页筛选** `router.push({ query })` 覆盖目标页参数。修复后 `syncQuery/watchUrl` 都先判 `route.path === ownerPath`，`push` 显式带 `path`。这条修的是**所有列表页**，不只 M103：任何「从列表页跳到别的页面并带参数」的入口都受影响。

**验证**：`CreditReleaseTest` **15 例全绿**；相邻 6 类 **69 例全绿**；真机 V90 应用、权限 210/211/212、全链路 7 步（拦截 → 建单 → 审批 → 下单/出库放行 → 过期失效 → 重建自动关旧单 → 撤销/重复守卫）；`vue-tsc` 0 错误、`npm run build` 通过；e2e **20 OK / 0 FAIL / 0 errors**。设计 + 交付记录见 `docs/credit-release-design.md`（§12 记 2 处偏差、§14 是交付记录）。

## M104 采购发票价差（V91，2026-12-26）

**立项依据不是「想做」而是「查出来的缺口」**：`docs/material-return-cost-design.md:72` 早就写着「真正的价差来自采购发票与入库价不一致，属采购/财务范畴」，而 `InvoiceService.issue()` 只做「开票额度 / 累计 / 红冲 / 当月作废」，**价差一个字都没有落点**；同时 `ensureWithinLimit` 把超开的门彻底焊死——发票比入库高就开不出来，用户只能去改入库单（等于篡改库存成本与已出凭证）。

**口径（对标 SAP `MIRO` 的 PRD / Oracle IPV / 用友金蝶暂估差异）**：结清时 `diff = 已开票累计 − 暂估应付额`，`fin_payable.amount` 对齐到发票额（2202 总账余额必须等于应付台账未结之和），**库存成本不重估**。两个结清入口：开满/开超自动结清、`finalSettle=true` 少开结清；超开容差 10%（常量，不建配置表）。

**这轮踩到的四个结构性细节（已进 AGENTS 205~208）**：
1. **科目种子 `tenant_id` 必须是 1**：首版按「全局表」写了 0，Flyway 报 success、测试全线「科目不存在」——迁移 success ≠ 生效。
2. **作废反冲必须换 bizType**：幂等键 `bizType + bizId` 会把反向凭证原样返回，账上 1404 挂着、应付已回退。
3. **`ensureWithinLimit` 在建草稿时也拦**：只改 `issue()` 则超开草稿建不出来，结清分支永远进不去。新增 `ensureWithinTolerance`。
4. **`amount` 与 `invoiced_amount` 同一次 update 写**；价差 0 时传 `null` 表示「不动这一列」（坑 16 的正面用法，方法注释里必须写明）。

**验证**：`InvoicePriceDiffTest` 12 例全绿；相邻 7 类 71 例全绿（含 `ChartOfAccountsTest` 科目数 51→52、`LedgerTest` 的 bizType 覆盖校验、`BalanceSheetTest`/`CashFlowIndirectTest` 报表口径）；真机四场景（超开 +5 / 超容差拦截 / 红冲回退 / 少开结清 −15 与作废）全过，资负表 `balanced=true`、存货行含 1404；`vue-tsc` 0 错、`npm run build` 通过；e2e **12 OK / 0 FAIL / 0 errors**。设计 + 交付记录见 `docs/invoice-price-diff-design.md`（§14 记 3 处实现偏差）。

## M105 材料成本差异期末分摊（V92，2026-12-26）

**问题**：M104 把「发票额 ≠ 入库暂估额」的差额记进 1404 后只进不出。已销那部分价差本该随出库成本进 6401，留在 1404 等于把已实现差异算成资产——存货虚高（超支）/虚低（节约）、毛利同时偏离，且跨年不消化。

**做法**：科目级分摊。`已消耗比 = 本期存货贷方(1403+1405+1406+1408) ÷ (期初存货净额 + 本期借方)`，`结转额 = 1404 截至期末余额 × 比率`；超支「借 6401 / 贷 1404」、节约反向；库存成本不重估。与 M87（5002 批次级重估）分工：价差来自发票，没有也不需要「差异-批次」映射。

**三条结构性约束**
1. 一期最多一张有效分摊单——`uk_fin_price_diff_alloc_period` 部分唯一索引（坑 25），服务层先查只为友好文案。
2. 结转与反做**换 bizType**（`PRICE_DIFF_ALLOC` / `PRICE_DIFF_ALLOC_REVERSAL`）：幂等键 `bizType + bizId` 会把反向凭证原样返回（坑 206）。
3. 反做凭证**落回原期间期末**、且原期间必须未关账（坑 209）。首版落「今天」，实测「1404=100 转 40 → 反做落 12 月 → 重结只得 24」。

**关账检查**：新增 `PRICE_DIFF_UNALLOCATED`（WARN，order 87）。1404 有余额且本期无 APPLIED 分摊单 → 不通过（已销部分仍挂在存货里）；有分摊单即通过（残额就是在库价差，逼归零等于把在库成本转成费用）。

**前端**：「会计期间」页新增卡片（五项口径卡 + 分摊台账 + 反做），复用 `fin:period`，不加权限码/路由/菜单。

**验证**：`PriceDiffAllocTest` 15 例全绿；相邻 6 类 85 例全绿；真机：价差 +5 → 比率 0.116999 → 结转 0.585（`PZ20261226-269`，日期 12-31）→ 1404 余 4.415 → 重复分摊 30002 → 反做 `PZ...-270` 回 5 → 重结同额 0.585（`PZ...-271`）→ 资负表 `balanced=true`；验后反做 + 红冲发票把 1404 归 0；`vue-tsc` 0 错、`npm run build` 通过；e2e **17 OK / 0 FAIL / 0 errors**。设计 + 交付记录见 `docs/price-diff-alloc-design.md`（§11）。

## M106 MES ↔ ERP 出入库对账看板（V93，跨仓）

**要回答的问题**：MES 说「这张单发了多少」、ERP 库存流水说「记了多少」，两者对不对得上、凭证有没有出。看板落 MES 侧（`yichen-mes/docs/erp-stock-reconcile-design.md`），ERP 侧只出「被查」的能力。

**关联键**：`wo_*.doc_no = sys_outbox.doc_no = inv_transaction.biz_no`；流水 ↔ 凭证靠 `biz_id`（= MES 幂等记录 id）→ `fin_voucher.biz_id`。

**ERP 侧三件事**
1. `V93__inv_trans_biz_no_index.sql`：`(tenant_id, biz_no)` 索引。外部系统按 100 个单号一批 `IN` 查询，没索引就是全表扫。
2. `VoucherLookupPort`（common SPI）+ `VoucherLookupServiceImpl`（finance 实现）：只按 `bizId` 批量查、只认 `status='POSTED'`、同一 `bizId` 有多张时取「凭证号最小」。
3. `OpenApiTransactionService` + `GET /api/v1/open/v1/inventory/transactions?bizNos=a,b,c`（scope `inventory:read`，单批上限 100）：只出 MES 生产流水，凭证号用 `ObjectProvider` 懒取、取不到降级成 `null` 不影响查流水本身。

**真机抓到的缺陷**：出库领料 ERP 写的是 `MES_ISSUE`、入库/退料才是 `MES_WORK_ORDER`，白名单只认后者会把「推送成功、凭证也出了」的领料单判成「ERP 没有这笔流水」（坑 212）。修法是白名单按方向列全 + 补 `includesMesIssueOutbound` 用例。

**验证**：ERP `OpenApiTransactionTest` 8 例全绿（含出库方向）；MES `ErpReconcileTest` 20 例 + 三个既有测试补 `doc_no` 断言后 39 例全绿；真机 `MR202612260001` 对账 `docs=1 / events=1 / okCount=1 / diffCount=0`，凭证 `PZ20261226-274`、`PZ20261226-275`；MES 浏览器回归 `e2e/m106-erp-reconcile.mjs` **13 OK / 0 FAIL**（含反向验证：去掉侧栏菜单项该条变红）。

**批次可用量开放查询（M112，无迁移、无授权改动）**：`GET /api/v1/open/v1/inventory/batches?materialIds=&warehouseId=&onlyAvailable=`（`SCOPE_inventory:read`，物料上限 50、`warehouseId` 必填）返回**批次桶**级明细，供 MES 选批（`yichen-mes/docs/erp-batch-mirror-design.md`）。三条口径：① **刻意不返回 `DEFAULT`**——那是「未按批次管理」的公共桶（每个物料都有、等于把所有物料混进一个桶），返回它会让调用方误以为库存有批次，MES 侧更会建出 `DEFAULT` 幽灵批次；② 默认只回 `quantity > 0` 的桶，`onlyAvailable=false` 才回全量；③ 台账字段（`quantity`/`lockedQty`/`qcQty`/`blockedQty`/`costPrice`）左连 `base_batch` 档案属性（`expiryDate`/`supplierBatchNo`/`inspectionStatus`/`batchStatus`/`sourceType`/`sourceDocNo`，无档案为 null 不报错），Java 侧按 `expiry_date NULLS LAST, batch_no` 做 FEFO 排序。`OpenApiBatchQueryTest` 8 例（含「只落 `DEFAULT` 的物料返回空」「跨租户不可见」）；反向验证：去掉 `ne(batch_no,'DEFAULT')` 只让 `excludesDefaultBucket` 红。真机：MAT-001 `C-…-0001` 14、MAT-002 `C-…-0001` 19，与 `inv_stock` 逐行一致，MAT-002 的 `DEFAULT` 93 **没有**被带出；无 `warehouseId` 回 10001。

**库存日快照细化到仓库维度（M113，V94 + V95，复用 `report:analysis` 权限）**：`inv_stock_daily` 只有「跨仓合计」，回答不了「WH01 和 MES 原料仓各压多少」。新增仓级日快照 `inv_stock_daily_wh`（`tenant_id, warehouse_id, material_id, stat_date` 唯一），`capture`/`backfill` 与物料级**同循环双写**，报表新增 `GET /api/v1/reports/stock/warehouse-trend`（4 指标卡 + 逐仓明细 + 逐日序列）。四条口径：① **有台账行的桶一律写行**（含全 0 行），只写有余额的仓会导致「出清仓」在趋势里凭空消失（真机 54 行里 14 行 `quantity=0`）；② **仓级与物料级同源同判定**——物料级因 `overwrite=false` 跳过时仓级也不写，否则同一天出现「物料级=当时快照、仓级=事后回放」两套数（真机 29 行不符、其中一行仓级 **-9**）；③ **分布未知日真实仓归 0**（该日有未指定仓行且无任何真实仓行），否则同一批货同时算在「真实仓 carry」与「未指定仓当日全量」上，真机期末合计被算成 14,679 而台账只有 9,102；④ 周转天数 = `天数 ÷ (销货成本 ÷ 平均库存)`，与既有 `turnover` 一致（初版写反，真机算出 10,121 天）。V95 存量订正走一次性迁移：先删与物料级不一致的仓级明细，再把差额整日归 `warehouse_id=0`（不编造仓库分布），真机订正后 `wh_rows=142 / wh_unspec=103 / mismatch=0 / 负库存=0`、报表 `totalEndValue` 14679 → **9102.1856**。`StockDailyWarehouseTest` 16 例全绿，反向验证 A–F 六条全部实测见红（B 条要把「前向填充」打成每日归零才会红，只改比较符会假绿）；真机物料级 118 行逐行 0 变动；浏览器回归 `e2e/m113-stock-warehouse.mjs` **20 OK / 0 FAIL**。历史区间真实仓显示 0（仓级从本期起才有数据）已在页面写明，不做比例摊派。

## M114 物料采购批量参数：最小起订量 + 整箱倍数（V96，纯 ERP 侧）

**补的是哪半个缺口**：MES 差距登记（`yichen-mes/docs/requirement-plan-design.md` §9）里「批量取整 / 最小起订量 / 安全库存 / 时间栅栏」四项，安全库存与时间栅栏 M24-D 已做（`md_material.safety_stock` + `mrp_release.fence_days`），只剩批量；而 `base_material` 经 V3/V23/V24/V32/V37/V67 五次扩展后仍没有这两列。

**字段与口径**（对标 SAP `MARC-MINBM` 最小起订量 / `MARC-BSTRF` 整箱倍数）：`min_order_qty`、`order_multiple`，均 `DECIMAL(18,4) NOT NULL DEFAULT 0`，**0 = 不设**（不用 NULL 表达「不设」，避免又一个「null 与 0 语义打架」的坑）。取整顺序定为**先按倍数向上取整、再抬到 MOQ**——`MOQ=500、倍数=300、需求=37` 得 500，若先抬 MOQ 再取整会得 600。这个顺序写进了迁移的列注释与页面 placeholder，MES 下一期（M115）按同一顺序实现。

**只做 ERP 侧**：字段 + 校验（只拦负数，null 放过；**不拦「倍数 < MOQ」**，那是配置习惯不是错误）+ 物料页表单两项 + 导入两列（13 → 15 列）+ 开放接口随实体直出。**不加供应商-物料 info record**（那是 SAP 的 `EINA` 价目/批量维度，中小离散制造一期不需要），**不给采购单加硬校验**（这两个字段是 MRP 的建议依据，不是下单下限）。

**真机实测**：V96 迁移 `Successfully applied 1 migration ... now at version v96`，两列 `nullable=NO default=0`、存量行全 0；`POST` 建 500/300 回体正确；`PUT` 只传名称后两列仍 500/300（部分更新不清空新字段）；`POST minOrderQty=-1` 回 `10001 最小起订量不能为负`；15 列 Excel 导入 `created=1 failed=0`，回读 500/100。

**测试**：`MaterialPurchaseLotTest` 11 例 + 回归 `MasterDataImportTest` 14 / `MaterialSafetyStockTest` 2 / `OperLogTest` 5，共 32 例全绿。反向验证 A–D 四条全部实红：A 去 `NOT NULL DEFAULT 0` → T1；B 注释 `checkLotParams` → T2/T3；C 删 `map` 的 `setOrderMultiple` → T5 红在「倍数落库 0」；D `update` 改全字段覆盖 → T8 红在 `null value in column "min_order_qty"`。

**前端**：两列合成一列「采购批量」（`起订 500 / 整箱 300`，都未设显示 `—`）。两列各 110px 会把「追踪方式」挤出可视区（坑 43/59），合成后 `追踪方式` 右边界 1,585 < 表格右边 1,731。浏览器回归 `e2e/m114-material-lot.mjs` **16 OK / 0 FAIL**（0 pageerror / 0 console.error / 0 个 `code≠0`），含「编辑弹窗回填 500.0000 / 300.0000」「改倍数 300→120 后列表同步」「接口挑出的两条都为 0 的物料该列显示 `—`」。

**开放接口**：`GET /api/v1/open/v1/base/materials` 返回 `OpenPage<BaseMaterial>`（实体直出、无中间 DTO），加字段即对外可见；真机未做签名调用（`app_secret_cipher` 是密文，命令行拿不到明文密钥，只有创建应用那一次返回明文），字段曝露由 `t7OpenApiExposes` 覆盖。

**本轮新教训**：判断反向验证是否「红对了」时，surefire XML 里 `<failure>` 的**断言行号必须与当前源文件对得上**；C 轮第一次看到 `failed=1` 以为是校验报错，实际读到的是上一轮的旧报告（行号 142 ≠ 当时文件 138），新报告里红的是「倍数落库 0」这条取值断言。

## M117 物料生产批量参数：最小生产量 + 生产舍入倍数（V97，配合 MES 自制件取整）

**为什么单独两列**：M115 的 `min_order_qty` / `order_multiple` 语义是「供应商起订 / 整箱倍数」，不能兼作产线下限——同一个物料今天自制、明天改采购（增删生效 BOM 会切换 MRP 归类），套用同一对数字会让改一边改坏另一边。本期新增 `min_production_qty`（对标 SAP `MARC-MINLOS`）、`production_rounding`（`MARC-LOSFX`），均 `DECIMAL(18,4) NOT NULL DEFAULT 0`，**0 = 不设**，与 M114 的口径一致（不用 NULL 表达「不设」）。

**取整顺序**：先按舍入倍数向上取整、再抬到最小生产量（与 M115 完全相同的顺序，MES 侧 `MrpPlanServiceImpl` 按 `kind` 分流实现）。顺序在 `最小生产量 / 舍入倍数` 都非 0 时才可见，且**最小生产量必须是舍入倍数的非整数倍才看得出差异**：最小 65 / 舍入 10 / 需求 37 → 正序 40→65 = 65，反序 65→70 = 70。

**改动面**：`V97__material_production_lot.sql`（两列 + 中文 COMMENT，写明对标与「0 = 不设」）；`BaseMaterial` 两字段；`MaterialService#checkLotParams` 由两字段扩到四字段（只拦负数：「最小生产量不能为负」「生产舍入倍数不能为负」，null 放过、不拦「舍入 > 最小」这类配置习惯）；`MaterialImportSpec` 15 → **17 列**（新两列插在「整箱倍数」之后）；前端 `Material.vue` 列头「批量参数」改四项展示（`起订 500 / 整箱 300 / 最小生产 20 / 舍入 10`，都未设显示 `—`）+ 表单两字段 + `emptyForm` 两个 0。

**测试**：新建 `MaterialMakeLotTest` 8 例（默认 0、两字段负数各自 10001、20/10 写入回读 + 分页可见、只配一项合法、`update` 跳 null 不清空 + 显式 0 可写、开放接口非 null 直出、四参并存互不影响）；`MasterDataImportTest` 与 `MaterialPurchaseLotTest` 同步 17 列（表头数组、`getLastCellNum` / 行数 / `headerCount` 三处列数、数据行插两值、`unknownSupplierCode` 与 `invalidTracking` 两行补 `null` 否则列错位报成相邻列）。三类别 8 + 11 + 14 = **33 例全绿**。反向验证两条：去掉 `production_rounding` 的负数校验 → 对应用例红；把 `checkLotParams` 里的四字段判定改成只判采购两字段 → 生产两字段负数用例红。

**真机实测**：V97 `now at version v97`，两列 `numeric(18,4) NOT NULL DEFAULT 0`、存量 19 行全 0；`PUT MAT-001 {minProductionQty:60, productionRounding:10}` 回读 60/10 且采购两参仍 0（部分更新不清空）；`-1` / `-0.5` 分别回 `10001 最小生产量不能为负`、`10001 生产舍入倍数不能为负`；MES `POST /api/v1/base/materials/sync` 回 `updated 2`，镜像侧两列与 ERP 一致。

**导入列数改动的教训**：`MaterialImportSpec` 加列必须同时改四处——表头数组、`getLastCellNum` 断言、`countRowsAfterGuideHeader` / `headerCount`、以及**所有只填部分列的测试数据行**（少一个 `null` 会让后续所有列整体左移一位，报错文案指向的却是相邻的「默认供应商编码」/「保质期」，很容易误判成校验规则坏了）。

## M118 委外工序：ERP 委外单开放接口（V98）+ MES 工序委外标记

**为什么从开放接口切入**：委外在 ERP 侧 M25 就已完整（`pur_subcontract` + 发料/收货/退货/关闭全链路），但 `yichen-erp-openapi` 全仓 grep `subcontract` 为零——MES 没法把「某张工单的某道工序要外协」交给 ERP 建单，两系统之间缺桥。MES 侧同样 grep `outsourc/委外/subcontract` 零命中，工序主数据连「是否外协」都没有。本期只做**标记 + 契约**（M119 下发与发料、M120 收货与成本回写），不提前动发料与成本。

**三映射位**：`pur_subcontract` 加 `external_no`（对方单号）、`source_type`（`MES_WO`）、`source_ref`（对方业务键，MES 用工单 id），与 M24-F 请购转单同一套口径——单据保留 externalNo / 幂等键 / 映射位，不新建「MES 委外需求表」。索引 `(tenant_id, external_no, source_ref)`。

**双查重是刻意的**：`idempotencyKey`（请求级，重放回缓存）与业务键 `(externalNo, sourceRef)`（语义级，换键重发仍命中既有单）分别处理两种真实故障：网络重试、客户端重启后重算请求键。真机四条都验过：首建 `SC202612-009 / APPROVED / 158.0`；同键同体 `idempotent=true`；同键不同体 `40001 幂等键已用于不同的请求内容`；新键同业务键回同一张单 `idempotent=true`。

**建单只能 `create` + `submit` 两步**：委外单没有 `createFromSystem`（请购有），所以开放接口不抄请购的「一步直进审批」。而 `submit` 在**没有审批规则时 `started=false` → 直接 `markApproved`**，真机返回 `status=APPROVED` 就是这个原因——客户端不能硬判 `SUBMITTED`，只判「不停在 DRAFT」。

**测试**：新建 `OpenApiSubcontractTest` 12 例全绿（签名走 `X-App-Key`/`X-Timestamp`/`X-Nonce`/`X-Signature`，与 M24-G 请购同一套 filter），反向验证 2 条实红：A 关掉业务键查重 → `sameBizKeyWithNewIdemKeyHitsExisting` 红；D 不调 `submit` → `createSubmitsAndTotals` 红在「不允许停在 DRAFT：DRAFT」。

**真机**：V98 `now at version v98`；`POST /api/v1/open/v1/purchase/subcontracts` 出单；`GET ...?externalNos=SC-E2E-M118-1` 回头 + 明细（`componentCount` 可见）；管理端 `/api/v1/purchase/subcontracts` 列表第 1 行即 `SC202612-009 APPROVED SC-E2E-M118-1 158.0`；非法幂等键 `10001 幂等键不合法（4-128 位字母数字及 _.:-）`。

**本轮新教训（MES 侧同批踩到）**：反向验证把守卫改成 `if (...) { return; // 反向验证 }` 后**后面还有语句 → Java unreachable 编译失败**，`mvn install` 挂了但只看 `tail -3`，于是测试跑旧 jar、验证「假绿」。改判据必须换成 `if (false) { ... }`，并且**改哪个模块就 install 哪个模块**、install 的返回码要看全。

## M119 委外发料：ERP 开放接口按工序发料 + MES 下发与发料（无新迁移）

**为什么这一期只有接口没有迁移**：M118 已把 `pur_subcontract` 的三映射位、组件表（`pur_subcontract_component` 有 `required_qty` / `issued_qty`）、发料单（`pur_subcontract_issue` + `_item`）、`SUBCON_OUT` 台账与 1408 记账全部建好，`SubcontractService.issue` 本来就支持按组件发料。M119 缺的只是「让 MES 能按工序发料」的那层开放契约：查询要能看见组件明细、发料要有按组件定位的写接口。所以 ERP 侧仍是 **V98**。

**查询补组件明细**：`SubcontractStatusView.Item` 加 `List<Component>`（`materialId/materialCode/materialName/qtyPerUnit/requiredQty/issuedQty/pendingQty`），MES 靠 `pendingQty` 算「还能发多少」，不用把 ERP 内部组件 id 带出系统。

**发料写接口**：`POST /open/v1/purchase/subcontracts/{bizNo}/issues`（scope `purchase:write`，**用 bizNo 而不是 externalNo**——写接口的定位键与查询相反，是刻意的不对称，MES 侧必须各用各的），`MAX_ISSUE_LINES=200`，幂等骨架与 M118 建单同构（`sys_open_idempotency` 先插 PROCESSING、成功回写 SUCCESS + responseJson、同键不同体 `40001`、处理中 `40002`）。要求单据 `APPROVED`（`SUBMITTED` 发料回 `30002`）。

**组件匹配按 `materialId`**：不泄漏 ERP 内部组件 id（跨系统的 id 一旦重建单据就会失配）。原设计的「同物料多行 → 要求 `componentLineNo` 精确定位」落地后是**防御死代码**：`SubcontractService.validate` 在建单阶段就禁止「同一成品行下组件物料重复」，发料时不可能同物料多行（`resolveComponent` 已注释）。

**真 bug：回执 `issueNo` 拿到的是最旧那张**。`SubcontractView.issues` 是 `issue_date desc, id desc`，`latestIssueNo` 却取 `get(size-1)`。真机第二次发料（新建 `SCL202612-011`）回执写 `SCL202612-010`，MES 侧 outbox 摘要因此记错单号。修法两条一起做：`SubcontractView` 加 `lastIssueNo`，`SubcontractService.issue` 显式回填本次单号、开放接口优先用它；兜底 `latestIssueNo` 改取 `get(0)`。**「列表取最后一条当最新」必须核对 SQL 排序方向**（同 M40 那条 `HAVING` 与 Java 汇总错位的教训：顺序假设不写在代码里就会漂）。

**测试**：`OpenApiSubcontractIssueTest` **9 → 10 例**全绿（发料成功：`SUBCON_OUT` 仅 1 条、无 `MES_OUT`、库存 −4、成本 40、待发 56；超发 `10001` 不留单；同键重放；同键不同体 `40001`；无组件 `10001`；单不存在 `10004`；`SUBMITTED` 发料 `30002`；建单即拒「同成品行组件重复」；数量 ≤ 0；**新增「连发两次各自回执自己的单号」**）。回归 `OpenApiSubcontractTest` 12 与 `SubcontractTest` 21，三类共 43 例全绿。反向验证实红：把 `latestIssueNo` 改回 `get(size-1)` 并去掉 `lastIssueNo` 优先 → `secondIssueReportsItsOwnDocNo` 红在「两张发料单不能报同一个单号 expected: not equal but was: SCL202612-001」。

**真机实测**（ERP 18080 / MES 18081，两栈重打重启）：MES 下发 → `SC202612-010 APPROVED`，组件待发 10；发料 4 件 → `SCL202612-010 POSTED` 成本 22.4324、库存 108→104、`inv_transaction` 只有 `SUBCON_OUT`（无 `MES_OUT`）、凭证 `PZ20261229-001`（借 1408 22.4324 / 贷 1405 22.4324）；再发 6 件（＝待发）→ `SCL202612-011` 成本 33.6486、凭证 `PZ20261229-002`、库存 104→98、组件待发 0；另建一张 `SC202612-011`（`SCD2026120002`）连发 2 + 3 件 → 回执 `SCL202612-012` / `SCL202612-013`（**互不相同，修复生效**）、待发 5→3→0、库存 98→93、凭证 `-003`/`-004`。超发侧：MES 侧同步拦（见 MES 侧记录），ERP 兜底报 `10001 发料数量超过应发数量（物料 MAT-002 包装纸箱 还可发 6）`。

**本轮教训**：写接口与查询接口的定位键可以不一致（issues 用 bizNo、查询用 externalNo），**这属于契约而不是缺陷**，但两边都必须显式写在文档与注释里，否则下一个接入方一定会把展示号当查询键。

## M120 委外收货与成品成本闭合：收货写接口 + 待收量（无新迁移）

**为什么没有迁移**：M118/M119 已经把 `pur_subcontract` 的成品行、`received_qty` / `received_component_amount`、收货单（`pur_subcontract_receipt` + `_item`）、`SUBCON_IN` 台账、1405/1408/2202 凭证与加工费应付全部建好，`SubcontractService.receive` 本来就完整。M120 缺的只是「让 MES 能收货」的那层开放契约：待收量要能被看见、收货要有写接口。ERP 侧仍是 **V98**。

**待收量**：`SubcontractStatusView.Item` 加 `pendingQty`（`statusOf` 里 `nz(quantity) − receivedQty` 现算，不落库——落库就会和收货事务抢同一个数）。MES 拿它做前置校验、页面拿它决定「收货」按钮是否出现。

**收货写接口**：`POST /open/v1/purchase/subcontracts/{bizNo}/receipts`（scope `purchase:write`），body `{idempotencyKey, receiptDate, lines[{materialId,itemLineNo,quantity,batchNo,serialNos}]}`，回 `{bizNo,externalNo,receiptNo,postedLines,componentCostAmount,processingAmount,totalAmount,itemPending[],idempotent}`。幂等骨架照抄 M119 issues（`sys_open_idempotency` 先插 PROCESSING、成功回写 SUCCESS + responseJson、同键不同体 `40001`、处理中 `40002`），`MAX_RECEIPT_LINES=200`。

**两列展示口径**：`SubcontractDocView` 加 `componentCostAmount` / `processingAmount`，在 `receiptDocs()` 里回填。**金额取单据头权威值，不能用「累计增量倒推」**——末次收货吸尾差，倒推出来的料钱会和回执差几分钱。另：`SubcontractView` 加 `lastReceiptNo` 并在 `receive` 尾部回填，与 M119 的 `lastIssueNo` 同因（`receipts` 列表 `receipt_date desc, id desc`，取末条会拿到最旧一张）。

**测试**：新建 `OpenApiSubcontractReceiptTest` 10 例全绿：T1 收货成功（`SUBCON_IN` 一条、料钱 40 / 加工费 50、凭证三行、应付只加工费、`pendingQty=6`）；T2 分两次 4+6（末次吸尾差 100、合计等于已发组件成本）；T3 超收「还可收 6」；T4 单不存在 `10004`；T5 `SUBMITTED` 收货 `30002`；T6 幂等重放；T7 同键不同体 `40001`；T8 加工费 0 → 凭证两行且不生成应付；T9 数量 ≤ 0 / 空明细 `10001`；T10 物料不在本单 `10001`。反向验证实红：把 `pendingQty` 改成不减 `receivedQty` → T1 红在「`10 − 4` expected 0 but was −1」。回归 `OpenApiSubcontractTest` 12 与 `OpenApiSubcontractIssueTest` 10，三类 32 例全绿。

**夹具踩的两个自身问题（都不是产品缺陷）**：① `orderRequest` 第 5 参类型写成 `String` 直接编译错（改 `BigDecimal`）；② 夹具 `qtyPerUnit` 传 10，导致料钱按订单比例摊成 16 而不是 40 —— 改成 `qtyPerUnit=1` 且 T1 发满 10 件后，料钱才等于 `100 × 4/10 = 40`。**「按比例摊」类断言的夹具必须让「需求量 = 已发量」，否则摊出来的是另一个数**。

**真机实测**（`SC202612-010`，组件 10 件全发）：收 4 → `SCR202612-008`、料钱 22.4324 / 加工费 63.20 / 入库成本 85.6324、凭证 `PZ20261229-005`（借1405 / 贷1408 22.4324 / 贷2202 63.20）、应付 `YF20261229-001` 63.20、`inv_stock` `M-MKL-E2E-1 @ WH-MES-RAW` +4；收 6（末次）→ `SCR202612-009`、料钱 33.6486（吸尾差，合计 56.0810 = 已发组件成本全额）、加工费 94.80、凭证 `PZ20261229-006`、应付 `YF20261229-002` 94.80、库存 10；再收 1 件被 MES 同步拦「还可收 0」。**全程只有一条 `MES_IN` 也没有**——MES 完工时扣减了委外已收（见 MES 侧 AGENTS §25）。

**本轮教训（接口侧）**：同一个委外单据上，查询按 `externalNo`、发料与收货按 `bizNo`，**三个方向各自用各自的定位键**。这不是不一致，而是「外部系统只能引用它自己知道的号」——但每加一个端点都要在文档与注释里写清去向，否则下一位接入方一定把展示号当查询键（M119 已经踩过一次）。

**未收敛（M121）**：`inv_transaction.SUBCON_IN` 的 `source_biz_no` 仍为空（`biz_no` 才是收货单号，M118 起的既有行为）；委外退货 `/returns`（已发未用组件退回）与中间工序委外收货的接口位都只留了切口。

## M121 委外退料：退货写接口 + 已发/已退两本账（V99，2026-12-30）

**为什么必须加迁移**：M118 建 `pur_subcontract_component` 时只有 `issued_qty` / `transferred_qty`，「退了多少」无处可记；而 M120 的收货摊法 `issued_component_amount × qty / ordered` 在退货后会把料钱只摊 2/3（真机 `SC202612-014`：发 6 退 2 收 4，料钱摊成 14.9549 而不是 22.4324，`1408` 残留 7.4775）。所以 **V99** 给 `pur_subcontract_item` 加 `returned_component_amount`，与 `issued` / `received` 并列成三本账。

**「累计算不回减」的落地**：`reduceItemIssued` 原来是「`issued_component_amount` 直接减掉退货金额」，现在同一个 update 里**同时**做「`issued` 侧减、`returned` 侧增」——组件行的 `issued_qty` 保持「实发累计」这个事实（历史/报价/报表都依赖它），退货是另一个维度，净额算在读取侧。与 M44 销售退货「不回减 `delivered_qty`、另立 `returned_qty`」、M51 采购退货同源。

**收货摊法改口**：分摊基数 `allocatedBase = issued_component_amount + returned_component_amount`，转出上限仍取 `issued_component_amount − transferred_component_amount`。直白说：**退回来的料钱不再算「这笔订单的成本」，但它在发料时确实占用了订单的预付款额度**，所以要进分母、不进转出额度。真机 `SC202612-015` 复验：料钱 22.4324（`1408` 清零）、加工费 63.20、合计 85.6324。

**退货写接口**：`POST /open/v1/purchase/subcontracts/{bizNo}/returns`（scope `purchase:write`），body `{idempotencyKey, returnDate, lines[{materialId, componentLineNo?, quantity, batchNo}]}`，回 `{bizNo, externalNo, returnNo, postedLines, totalCostAmount, lines[], components[{materialId, materialCode, issuedQty, returnedQty, returnableQty}], idempotent}`。单号前缀 **`SCT`**，台账 `SUBCON_RET`，凭证 `借1405/贷1408`，幂等键 `SCS-RET:{MES 退料单号}`。**「还有多少能退」由一个公式定死**：`returnable = issued − consumed − returned`，`consumed = issued × received ÷ ordered`（成品数），全部 4 位 HALF_UP——财务口径认为「已收进仓的那部分已经消耗掉，退不回去」，与车间直觉不同，所以每次超退都要在报错里点名 ERP 单号与「已收货消耗」。

**视图两列**：`SubcontractStatusView.Component` 加 `returnedQty` / `returnableQty`（都是 `statusOf` 现算，不落库，理由同 M120 的 `pendingQty`）；`SubcontractView.lastReturnNo` 与 `SubcontractDocView.Line.materialId` 一并补齐（退料单列表按 `return_date desc, id desc` 取末条）。

**物料标识兜底**：`SubcontractWriteRequest.Item/Component` 加可选 `materialCode`，`resolveMaterialId(id, code, label)` 以 ID 为准、查不到按编码兜底、两者都无则 `10001` 并点名编码。MES 与本 ERP 的 `materialId` 是**两套编号**（M120 已踩），所以开放层必须能接受「只给编码」。

**测试**：新建 `OpenApiSubcontractReturnTest` 11 例（T1 退货成功 / T2 超退点名可退量 / T3 单不存在 / T4 状态守卫 / T5 幂等重放 / T6 同键不同体 / T7 组件不存在 / T8 数量 ≤ 0 / T9 退货后收货料钱摊满（`allocationBase = issued + returned`，`1408` 归零）/ T10 报错文案与视图口径一致 / T11 按编码兜底定位组件）；`OpenApiSubcontractTest` 补 2 例（编码兜底建单、两者都无时 `10001`）共 14 例。反向验证实红后恢复：`reduceItemIssued` 不增 `returned` → T9 红；摊法改回只按 `issued` → T9 红。

**真机实测**（`SC202612-015`，成品 6）：发料 `SCL202612-015` POSTED 33.6486（`SUBCON_OUT` −6、借1408/贷1405）；退货 `SCT202612-002` POSTED 11.2162（`SUBCON_RET` +2、借1405/贷1408）；组件 `issued 6 / returned 2`；订单行 `issued 22.4324 / returned 11.2162 / received 22.4324 / received_qty 4`；收货 `SCR202612-013` 料钱 22.4324、加工费 63.20；再退 1 被拦「还可退 0」。旧口径现场 `SC202612-014` 残留 7.4775 挂 `1408`，属真机自造验收数据，**未修补**。

**教训**：「退回来的料钱」既影响成本（`1408` 余额）又影响额度（收货能转出多少），两个用途要用**两个字段**表达；把它们合成一个 `issued` 就会出现「料钱只摊一半、余额还不平」。

## M122 发料死信差额就地撤销：MES 侧本地红冲 + `IGNORED` 第五态（ERP 无改动，2026-12-30）

**ERP 侧零改动**，本条记在 ERP 台账是因为它把 M120/M121 之后的「差额账」彻底清零：真机最后 3 条 `DEAD` 里有 2 条（`MR202612290002` 7 件 / `MR202612290003` 10 件，均 `SUBCONTRACT/SC202612-010`）是**真超发**——另一张单已把该委外单组件发满 10 件并全收（`issued_component_amount 56.0810 / received 10`），所以 ERP 按「还可发 0」拒得没错。这类错单重推永远是「超发」，唯一出路是 MES 侧承认并作废。

**MES 的处置（详见 MES `docs/issue-reverse-local-design.md` + `AGENTS.md` §27）**：① 红冲前先查 `sys_outbox` 里这张单 `MATERIAL_ISSUED` 最新一条，**只有 `SENT` 才推 `MATERIAL_RETURNED`**（否则就是「退回一笔 ERP 从没收到过的料」，委外场景必然再拒成死信）；② 新增 `POST /api/v1/execution/outbox/{id}/revoke-local`，只放开未过账的 `MATERIAL_ISSUED`，本地红冲后事件归档为第五态 `IGNORED`；③ 下游成本缺口台账与对账看板靠 `status='ISSUED'` 自动退出，M106 看板另修一处「`worstEventStatus` 把未知状态 fallback 成 `SENT`」的坑（`diffCount 13→11`、`okCount 33→35`）。

**ERP 侧核对（前后快照一致即证明没有误动账）**：`inv_transaction` **607 行**、`fin_voucher` **632 张**、`SC202612-010` 组件 `issued 56.0810 / received_qty 10 / received_component_amount 56.0810` 全部**撤销前后不变**——17 件差额只从 MES 的「已发」口径消失，ERP 一本账未动。

**仍未清的一条**：`MB202612170002`（`NORMAL/BACKFLUSH`，`MAT-001` 80 件 / `MAT-002` 50 件，`MES` 自造批次 `MAT-001-20261216-9001` 在 ERP 无桶）留在死信台账，按设计归 M123（倒冲批次缺口）处理，本期不动。

## M123 领料批次分配只认「ERP 有桶」：MES 侧事前校验（ERP 无改动，2026-12-30）

**ERP 侧零改动**（仍 V99），本轮只消费 M112 就有的 `GET /open/v1/inventory/batches?materialIds=`（50 物料一批）。记在 ERP 台账的理由：它把 M122 留下的最后一条死信 `MB202612170002` 收口掉，并解释了「为什么 ERP 拒得没错」——MES 自造的批号在 ERP 里根本没有桶。

**ERP 侧被验证的行为（前后快照）**：`MB202612170002` 的 80 / 50 件在撤销 + 停用后**从未进入 ERP**，所以 `inv_transaction` / `fin_voucher` 不会因「撤销自造批次」而变化；真正变化只来自随后三张**真实的** MES 倒冲单：`inv_transaction 610→613`（三条 `MES_ISSUE/MES_OUT`，批号分别是 `C-2128703411397332993-20261226-0001` ×2 单、`C-2128703411653185538-20261226-0001` ×1 单）、`fin_voucher 657→660`。**判据：ERP 侧只认批号精确匹配的桶，MES 侧只要 payload 批号是 ERP 真桶就一定扣得掉。**

**对 ERP 设计的溢出结论**：批号桶的「存在性」是跨系统的**前置条件**，不能等出库那一刻才发现。ERP 的 `30001 库存不足` 在语义上同时覆盖「没这个批号」和「量不够」两种，对调用方不友好——所以 MES 侧把「有没有这个批号」前移到建单前批量查一次（`/inventory/batches`），把 `30001` 留给真正的并发抢库存。这里没有改 ERP 的错误码，但记录一条看法：将来若要给开放层加 `30001` 的细分原因（批号不存在 / 批号量不足 / 总量不足），`/inventory/batches` 已经能把「批号不存在」提前判掉。

**MES 的处置**（详见 `yichen-mes/docs/issue-batch-erp-first-design.md` + `yichen-mes/AGENTS.md` §28）：三档可选集合（`BATCHED`/`NO_BUCKET`/`UNKNOWN`）+ 数量判据换 ERP 可用量 + `tr_batch.erp_bucket` 打标 + `VOID` 停用 + `verify-erp` 端点。

## M124 委外发料成本按行回写：ERP 开放行成本回执 + `external_no` 回指（V100，2026-12-30）

**根因是「客户端的取舍被当成了服务端事实」**：MES 侧注释一直写「ERP 只回整单合计、不分行」，于是委外发料整单提交后一行成本都不写（`issued_cost_amount = 0`），缺口台账里 5 条 `ISSUE` 全是委外发料；真机出现「退了比发的还值钱」（发 6 件 `issuedCost=0`、退 2 件 `returnedCost=11.2162`）。核对 ERP 代码后确认：`pur_subcontract_issue_item` **一直有 `cost_amount / unit_cost / batch_no`**，只是写响应没透出、也没读口。**判据：跨系统「对方没有这个数据」的结论，必须落到对方代码或真机响应上，不能信注释。**

**ERP 改动（5 个类 + V100）**：
- `V100__subcontract_issue_external_no.sql`：`pur_subcontract_issue` 加 `external_no varchar(32)` + **全局唯一**部分索引 `(tenant_id, external_no) WHERE deleted = false AND external_no IS NOT NULL`（不带 `subcontract_id` 维度——一张 MES 领料单永远只属于一个委外单，全局唯一更能防「同单重推落到另一委外单」）。
- 发料写：`SubcontractIssueRequest` 加 `externalNo`；`SubcontractService#issue` 落库；`SubcontractIssueWriteResponse` 补 `lines[{lineNo,componentId,materialId,materialCode,quantity,costAmount,unitCost,batchNo}]`（**读已落库行成本，零重算**）。
- 新增读口 `GET /open/v1/purchase/subcontracts/{bizNo}/issues`（`SCOPE_purchase:read`）：返回该委外单下全部发料单 + 行明细，供 MES 历史回填。
- `SubcontractStatusView.Component` 补 `issuedAmount`（= `issued_component_amount`），让「已发 / 待发」旁边能直接看到已发金额。

**真机验收（2026-12-30）**：V100 执行 success；`GET .../SC202612-010/issues` 返回 6 张发料单、每行 `costAmount/unitCost/batchNo` 齐全（`SCL202612-010` 4 件 22.4324、`011` 6 件 33.6486，`unitCost` 全 5.6081）；`components[].issuedAmount = 33.6486` 与 `requiredQty 6 × qtyPerUnit 1` 交叉一致。**历史 15 张发料单 `external_no` 全为 `null`**——这条事实直接推翻了 MES 侧「按单号回填」的初版方案，MES 改走「同委外单 + 行数量指纹唯一命中」的回退（详见 `yichen-mes/AGENTS.md` §29、`yichen-mes/docs/subcontract-issue-cost-design.md` D8）。

**测试**：`OpenApiSubcontractIssueCostTest` 8 例（行回执与 `cost_amount` 一致 / `externalNo` 落库可回查 / 同 `externalNo` 二次提交被唯一索引或幂等拦下 / 不传 `externalNo` 仍可发料 / `issues` 读口按 `bizNo` 返回行明细 / 无发料单返回空数组 / `issuedAmount` 等于各发料行之和 / 多组件多行回执顺序与请求顺序一致）。

**给开放层的看法**：这次没有新增错误码，但暴露一个模式——「写接口只回汇总、行明细靠读口补」会让调用方要么重算要么漏算。凡「写入产生逐行金额/批次」的场景，写响应就该带 `lines[]`，读口作为对账与历史回填的兜底，两者都要有。

## M125 完工入库缺材料分项收口：ERP 只读分项清单（无迁移，2026-12-30）

**为什么 ERP 要出一个端点**：`RECEIPT_UNSPLIT` 长期报「12 月 71 笔完工入库 64 笔缺材料分项 / 5,958.85」。MES 侧只知道「这张工单成品成本是多少」，判不出「ERP 那笔完工入库的三列分项是不是空的」——金额口径与分项完整性是两个维度。MES 若不问清单就只能对全部已完工工单盲发重估（大量 SKIPPED 请求），所以新增只读清单让 MES 只推真正需要的那些。

**接口（D2）**：
```text
GET /api/v1/open/v1/production/receipt-breakdowns?workOrderNos=A,B   （单批 ≤ 100）
  scope: SCOPE_inventory:read
→ [{ workOrderNo, receiptCount, unsplitCount, unsplitAmount, receiptAmount }]
```
- 只认 `trans_type='MES_IN'` + `biz_type='MES_WORK_ORDER'`；`deleted` 由 MyBatis-Plus 自动过滤。
- 不传 `workOrderNos` 返回空数组（**不扫全库**）；未知工单返回零值行不抛错。
- **scope 用 `inventory:read` 而不是 `production:read`**：真机开放应用 `ak_b9c280996f3d97e21df52e0c` 的 scopes 是 `base/sales/inventory/purchase`，没有 production；新开 scope 会让已发凭据直接 403。数据本身来自 `inv_transaction`，归库存读权限也更贴切。
- 「未拆」判据是**三列全 NULL**，不是只判材料列：`WO202612170003` 这类材料为空但人工费用有值的行属于正确形态（测试 N7 锁死）。

**关键认知（写给以后所有「补分项」类需求）**：`InvCostAdjustService` 在「目标金额与已入账一致（SKIPPED）」分支**同样会**回填 `inv_transaction` 三列（141–145 行），正常分摊分支也会（205–209 行）。也就是说「金额已经对了」不等于「没有该做的事」——只要带分项的重估请求到了，ERP 就会把三列补上，且一分钱不动账。

**验收时发现的两个事实**（都写进了 `yichen-mes/docs/receipt-unsplit-close-design.md` §10）：
1. **判据要按「成品成本」而不是「`cost_amount`」**：ERP 的工单级重估**从不改 `inv_transaction.cost_amount`**（它永远停在完工当时的暂估值），只写 `inv_cost_adjust` 差额单。所以「三列之和 = cost_amount」永远不成立，正确口径是「三列之和 = `cost_amount` 合计 + Σ 该工单已生效差额 = MES `finished_cost_amount`」。
2. `wipDiff` 保持 −827.9377 不变、`wipGl`/`wipFlow` 同步下移 139.9388——重估既改流水也记凭证，是「没有单边动账」的反向证明。

**测试**：`OpenApiReceiptBreakdownTest` 7 例（有分项 / 无分项 / 多行按行计 / 空入参不扫全库 / 未知工单零行 / 逻辑删除与非该 biz_type 不计 / **材料为空但人工费用非空不算未拆**）。反向验证：把「三列全 NULL」判据改成只判材料列 → 1 failure 红。

**真机**：新端点对 `WO202612180002` 返回 `receiptCount=1 / unsplitCount=1 / unsplitAmount=10.0`；MES 侧据此实跑后 `RECEIPT_UNSPLIT` 由 **64 笔 / 5,958.85 → 57 笔 / 5,913.25**。剩余 57 笔里 9 行属「材料成本本来就算不齐」的 5 张工单（如实 SKIP，不做特例），另 48 笔 `biz_no` 是 `MI*/MR*/COST-BUMP` 等非工单来源的历史流水，不在本端点口径内。

**教训**：只读清单这种「为了让对端少发无效写请求」的端点，永远比「让对端盲发 + 我这边幂等」更划算——真机 18 张工单里只有 11 张需要动，盲发会打出 7 个毫无意义的 SKIPPED 请求，还得靠日志才能分清「谁本来就不该发」。

## M126 在制差异（WIP_MISMATCH）分层归因：三块拆到分录级（无迁移，2026-12-31）

**背景**：`wipDiff = −827.9377` 从 M76 起就是个没人能解释的净额，M125 的重估只把它在 5001 / 5002 之间搬动（−571.09 / −256.85 → −814.31 / −13.62），合计一分不动。本轮把它拆成三块，`explained` 恒等于 `wipDiff`、`residual` 为 0。

**三块（真机 2026-12，逐项对到分录）**
| 成因 | 金额 | 来由 |
|------|------|------|
| 重估凭证比流水多记 5002 贷方 | **−835.3377** | 流水 335 笔 6,278.6106 vs 凭证 327 张 7,113.9483；0.005 容差配平 259 对，剩流水 76 笔 2,334.1895 / 凭证 68 张 3,169.5275 |
| 重估对方科目记到 5001 | **+7.4000** | `PZ20261218-001 / CA20261218-006` 借方 5001，M86 前存量 |
| 完工拆行镜像 | **821.7128**（不进 explained） | 完工流水工费段 821.7128 − 凭证已拆出到 5002 的 0.0000 |

**D1 两行 should 改成按凭证已拆金额算**：`should5001 = material − receipt + varianceCredited`、`should5002 = allocated − revaluation − varianceCredited`（`varianceCredited` = `PROD_RECEIPT` 贷 5002 的实际金额）。根因是 M125 的 `stampBreakdownOnReceipts` 事后回填了 11 笔完工分项，而记账当时 `materialCost` 还是 null（`costPending=true`），凭证整额贷 5001——报表按「有分项 = 会拆行」算 should 就凭空造出 821.7128 的差。镜像单列成 `splitMirror` 列，只作解释、不进 `explained`。

**效果**：5001 差额 −814.3128 → **+7.4000**（只剩那一笔旧口径凭证，真错账）、5002 −13.6249 → **−835.3377**（重估凭证差），合计仍是 −827.9377。`wipGl / wipFlow` 一分未动——证明本轮只改归属、不改账。

**D2 重估双向未配对**：原设计用「`trans_time` 早于首张 `COST_ADJUST` 凭证」识别灌库批次，**实测失效**（真机首张是 12-18 的 `CA20261218-006`，早于 12-24 的种子灌库窗口）。改为按「同一分钟同侧 ≥ 20 笔」现算密度，真机识别出流水 28 笔 / 凭证 28 张，其余为真实逐笔时间差，按既定结论不清洗。

**D3 不新增端点与权限码**：只给 `GET /reports/production/cost-summary` 响应体加 `wipDiffBreakdown`（含 `residual` 硬约束）与 `revaluationBreakdown`（含双向未配对明细 + `bulk` 标记）。

**测试**：`WipDiffAttributionTest` 7 例（空库 / 分项+已拆行镜像 0 / 分项+整额贷 5001 镜像 40 / 凭证多记 100 / 记到 5001 的 7.4 / 双向未配对 70 vs 90 / 同分钟 20 笔判灌库）。造数按真机形态（`MES_OUT` 数量为负、金额为正）。三条反向验证实红：去掉 `+ varianceCredited` → N2 红（期望 0 实际 40）；`PAIR_TOLERANCE` 改 −1 → N6 红（配不上，2 笔未配对）；`BULK_MIN` 改 1000 → N7 红（0 笔判灌库）。回归 8 类成本相关测试 112 例全绿。

**前端**：`report/ProductionCost.vue` 新增「在制差异归因」小节（三行成因表 + 三块合计/账实差额/未解释的勾稽条 + `三块已配平` 标签 + 两个折叠的未配对明细表带「灌库批次」标记）。5001 的归因文案改为点名旧口径凭证（原来那句「无材料分项的历史完工」在镜像单列后已经指不到任何东西）。

**e2e**：`e2e/m126-wip-diff.mjs` 28 断言全绿（含表内金额与接口一致、`residual` 0.00、折叠标题笔数金额、明细列头、`5002 净额`、全程无 `console.error`）。跑的过程里修掉一处文案缺陷：折叠标题把两侧灌库笔数相加显示成「56 笔」，会被读成「流水有 56 笔」——改为两侧各报各的。

**教训（写给以后所有「把一笔净差拆成几块」的报表）**：拆出来的每一块都必须能在流水和凭证两侧同时指到具体单号，否则用户看到的还是「一个数字配一句话」。本轮真正落地的东西不是那三行数字，而是 `unpairedFlow[] / unpairedVoucher[]` 这两张能逐笔核对的清单——净差 835.3377 只是它们的汇总。

## M127 5002 差异结转口径闸门：余额不可信时拒绝结转（V101，2026-12-31）

**背景**：M76 遗留最后一项 `VARIANCE_UNSETTLED = −195.5087`。取证发现它不是「该结转的差异」，而是被污染的数——`close()` 直接拿 `balanceOf(asOf)`（5002 全部账面余额）按批次比例摊回，真机 `preview` 实跑：`balance=−195.5087`、66 批次、`stockAmount=−146.3517`、`realizedAmount=−49.1570`，也就是**现在点确认结转会冲减存货 146.35 + 冲减销售成本 49.16**，而理想口径下 5002 应留**借方 899.6766**（该摊进成本但还没摊），方向与量都相反。

**余额硬等式（真机逐分对上）**
```text
book      = ideal + mirror − gap − fix
−195.5087 = 899.6766 + 821.7128 − 835.3377 − 1081.5604
污染合计  = book − ideal = −1095.1853
```
交叉验证：`ideal + mirror − gap = 886.0517`，正是 M86 口径订正**前**的 5002 实际余额（订正把它从 886.05 搬成 −195.51），证明分解无漏项。

**三块成因（真机，与 D1 输出的 items 逐字一致）**
| 成因 | 金额 | 来由 |
|------|------|------|
| 重估凭证多记（`REVALUATION_VOUCHER_GAP`） | **−835.3377** | 流水 6,278.6106 vs 凭证 7,113.9483 |
| 完工该拆未拆（`RECEIPT_SPLIT_UNSPLIT`） | **+821.7128** | 11 笔有分项但凭证整额冲 5001 |
| 口径订正重复计入（`SPLIT_FIX`） | **−1081.5604** | 订正凭证 `DR 1405 / CR 5002` 已补一次，理想口径又按分项算一次 |
| 残差（`unexplainedAmount`） | **0.0** | 5002 上只有这四类 `biz_type`，口径完备 |

**D1 分解接上 `report` 的口径**：`idealBalance = ALLOC_DR − REVAL_FLOW − FEE_SEGMENT`；`book` 用既有 `balanceOf`；凭证侧四段走新端口 `CostAdjustVoucherPort.subjectAmountUntil(subject, bizType, toDate)`（finance 实现，带 `l.deleted = FALSE`，与 `balanceOf` 同源）。`inventory` 与 `report` 不能互相依赖，两段流水 SQL 各留一份并互指「改一边必须同步改另一边」。**端口缺实现时拒绝结转，不当成 0**——当 0 会让闸门误判「账是干净的」。

**D2 闸门**：`close(period)` 摊批次前先算 D1，`clean=false` 抛 `30002` 并在消息里逐块列金额 + 修复入口 + 「怎么强制」；`force=true` 放行，结转单记 `forced` + `force_reason`（未填原因兜「未填写原因」）。**为什么不按理想额结转**：`idealBalance` 是「该留存多少」不是「该摊多少」，拿它去摊会让 5002 变成 `−195.51 − 899.68 = −1095.19`（更贷）、永远归不了零；归零只能摊账面余额，所以药方是先修账。

**实做中改了两个原始判断**
1. 硬等式加上残差：`ideal + Σitems + unexplained == balance`。`unexplained` 定义为 `contaminated − Σitems`，非 0 说明还有第五类 `biz_type`——它是诊断信号，不许倒挤进某一块（M126 `residual` 同族）。
2. `SPLIT_FIX` 的语义订正：设计初稿写「订正只调了存货与 5001、未动 5002」，**真机数据反驳**——`PROD_SPLIT_FIX` 贷 5002 1081.5604，它确实动了 5002。是「同一笔钱在理想与账面各算一遍」导致重复，文案已改为「口径订正重复计入」。

**M87 那 19 例的造数必须改**：它们用 `biz_type=VC_TEST` 的手工凭证造 5002 余额（生产不会出现的来源类型），闸门按设计正是要拦。19 处 `close(PERIOD)` 全部改成 `close(PERIOD, true, "M87 用例：5002 余额由 VC_TEST 手工凭证造")`，类头写明分工：本类测摊分数学与凭证方向，闸门由 `VarianceCloseGateTest` 覆盖。这是闸门的真实行为变化——任何账套只要 5002 上有四类之外的来源，都必须先修账或显式强制。

**测试**：`VarianceCloseGateTest` 7 例（空账 / 干净 60+60 / 重估凭证多记 30 / 未拆 40 且补记后恢复干净 / 订正 −30 / `MANUAL_JE` 残差 −10 / force 落库 + 反做后写自定义原因）。三条反向验证实红：`unsplit` 符号反向 → 用例 4 红；`clean` 拍成恒 true → 5 例红；`unexplained` 拍成恒 0 → 用例 6 恒等式红。回归 10 类成本测试 **138 例全绿**。

**真机验收**：`preview.balanceBreakdown` 输出 `ideal 899.6766 / contaminated −1095.1853 / clean=false / items −835.3377、821.7128、−1081.5604 / unexplained 0`，与 §2 取证逐分一致；`close` 不带 force 返回 `30002` 并完整点名三块；账未动。浏览器回归 `e2e/m127-variance-gate.mjs` 30 断言全绿（三数小字、成因表三行、按钮灰掉 → 勾选解锁 → 预演重置 → 确认框带【强制结转】→ 取消不落单）。**该脚本已被 M128 的 `e2e/m128-variance-regroup.mjs` 取代并删除**：M128 改了判据（`clean` 不再等于「余额=理想」），脚本里「成因表 3 行 / 完工该拆未拆 / 口径订正重复计入 / 待清理」这些断言描述的行为已不存在，留着只会永久红。

## M128 5002 余额分解去重与闸门分级：只拦账错，口径差不拦（无迁移，2026-12-31）

**背景**：M127 的自查风险表里有两条线索——①「`SPLIT_FIX` 与完工拆行确实重叠计一次」；② §6 用例 4/5 把「未拆 40」与「订正 −30」当两条独立用例，其实它们是同一枚硬币的两面（一个说「没贷」，一个说「贷了」），同时列入污染并相加 = 同一笔工费算两遍。顺着查下去发现 M127 的 `clean` 判据本身是错的：它问「余额是否等于理想」，于是**只有工费摆放差的账套永久无法月结**，给出的修法（「查订正凭证覆盖的工单是否与那批重合」）也不可执行——订正凭证没有工单明细。

**真机取证（三块结论，逐分验证）**
1. **完工凭证至今没有一笔拆过行**：`PROD_RECEIPT` 最近 8 张全是 `DR 1405 全额 / CR 5001 全额`（600.7720 / 1501.93 / 200 / 19.2 …）。拆行代码（M86 `ProductionVoucherPoster`）是**在的**，入口也只对 `PROD_RECEIPT` 传 `materialCostAmount`——没拆是因为**入库当时 MES 没带分项**，分项是 M125 事后 stamp 到流水上的，凭证那一刻已生成。
2. `feeSegment`（按流水当前分项）= **821.7128**，14 笔带分项流水逐笔复核全部对上（12-27 `WO202612170003` cost 600.772 / material 112.162 → 488.61）。
3. `splitFixNetCr`（订正）= **1081.5604**，按「完工总额 − 领料总额」估，覆盖全部完工（含 65 笔无分项）。两者差 **259.8476** 不是「订正多搬」，而是**两种估算对象不同**（订正估全量、`feeSegment` 只能核实子集）。

**关键财务判断（M128 的立论）**：M86 §1.3 已证资负表存货行 = `1405 + 5001 + 5002 + 5101`，工费在这几个科目之间怎么摆**都改不了合计**。所以「完工没拆行」不构成存货被错记，只是科目摆法；真正构成存货被错记的只有「凭证 ≠ 流水」（`REVALUATION_VOUCHER_GAP`）。据此把三项重组为**账错（FIXABLE，可修）/ 口径差（ABSORBED，该摊）**两类，闸门只拦账错。

**统一后的口径（真机逐分对上）**
```text
ideal         = alloc − revalFlow − feeSegment           = 899.6766
splitCredited = receiptCredited + splitFixNetCr           = 0 + 1081.5604
coverageGap   = feeSegment − splitCredited                = −259.8476   (ABSORBED)
gap           = revalFlow − revalVoucherNetCr             = −835.3377   (FIXABLE)
contaminated  = balance − ideal                           = −1095.1853
unexplained   = contaminated − (gap + coverageGap)        = 0
blocking      = |FIXABLE| + |unexplained|                 = 835.3377    ← 闸门唯一判据
absorbed      = Σ ABSORBED                                = −259.8476
clean         = blocking < 0.01 → false（因 gap 未修）
```
硬等式 `ideal + Σitems + unexplained == balance` 仍成立。

**行为变化（最需要注意）**：`clean` 从「余额 = 理想」改成「没有需先修的账错」。于是「完工该拆未拆 / 订正与分项各估一遍」这类**只有科目摆放差、不影响存货合计**的情形，以前必被拦、现在放行且 `close()` 真能成功。真机 2026-12 仍被拦，但拦的理由只剩一条 835.3377（重估凭证多记）。

**DTO / 前端**：`CostVarianceBalanceItemView` 加 `severity`（`FIXABLE` / `ABSORBED`），两个旧 code 合并为 `SPLIT_ESTIMATE_DIFF`；`CostVarianceBalanceBreakdownView` 加 `blockingAmount` / `absorbedAmount`。页面三数小字第三项换成「需先修账 `blockingAmount`」，成因表加「处置」列（`el-tag` danger/info = 需先修账 / 结转时一并摊），说明列从「怎么修」改名「说明」（ABSORBED 项没有修法），并补一段 absorbed 说明。

**测试**：`VarianceCloseGateTest` 重写 8 例，最关键的守卫是用例 4——**未拆 40 → `coverageGap=+40`、ABSORBED、`blocking=0`、`clean=true` 且 `close()` 真成功、结完 balance=0**（M127 下这条是「必拦」，语义翻转）。`assertIdentity` 新增三条：`blocking = FIXABLE + 残差`、`absorbed = ABSORBED 之和`、每项 `severity` 必须非空。三条反向验证实红：`coverageGap` 符号写反 → 用例 4/5/6 红；`blocking` 去掉 severity 过滤 → 用例 4/5/6 红；`unexplained` 恒 0 → 用例 7 红。成本类回归 **139 例全绿**。

**真机验真**：`preview.balanceBreakdown` = `balance −195.5087 / ideal 899.6766 / contaminated −1095.1853 / blocking 835.3377 / absorbed −259.8476 / clean false / items 2 项（FIXABLE、ABSORBED）/ 残差 0`，与设计 §6 逐分一致；`close` 不带 force 返回 `30002`，消息**只点名一条成因** + 一句「另有 −259.85 属口径差、不需要处理」；`inv_cost_variance_close` 未新增（仍只有 2 张历史 `REVERSED`）。浏览器回归 `e2e/m128-variance-regroup.mjs` **39 断言全绿**（三数、2 行成因、tag 完整不裁、absorbed 说明、勾选解锁、预演重置、确认框带 blockingAmount）。

## M129 重估两侧补账（流水 + 凭证）

**背景**：M128 留下 `REVALUATION_VOUCHER_GAP = −835.3377`（`FIXABLE`）拦着 2026-12 月结，而 M128 给的修法（「凭证按旧口径多记，核对对方科目」）照着做不出来。真机逐层取证后结论翻转：**凭证侧 327 张逐张与单应记相等（0 张不等）**，真正的缺口在两类「载体没落库」——① 部分出库单的 `realized_diff_amount` 只写在单上、没写 `COST_REALIZED` 流水（71 张 955.1377）；② 8 张单缺凭证或把对方科目记成 5001（119.80）。闭合：`835.3377 = 955.1377 − 127.2000 + 7.4000`。设计见 `docs/revaluation-repair-design.md`。

**后端**（inventory + finance + common）
- `GET /api/v1/finance/production/revaluation/reconcile?period=` —— 只读对照：`expectedAmount / flowAmount / voucherAmount` 三列 + `missingRealizedFlows / missingVouchers / wrongCounterSubject` 三个缺口桶 + 两个独立残差 + 逐单明细（`gapTypes` 可多项）
- `POST …/repair-flows` —— 给「部分出库」单补 `COST_REALIZED` 流水（金额取单上已实现、`trans_time` 取**单据日期**、`biz_no` = 重估单号作幂等键）
- `POST …/repair-vouchers` —— 一个端点两类：缺凭证的补一张，对方科目记错的**不动原凭证**、补一张 `-FIX` 订正凭证（`bizId = -adjustId`）
- `CostAdjustVoucherPort` 新增三个 default 方法（`subjectNetByBizNo` / `bizNosWithVoucher` / `postCounterSubjectFix`），`FinVoucherMapper` 加两条 `@Select`，`CostAdjustVoucherPort` 的分组键把 `%-FIX` 归并回原单号

**四个真机/测试里暴露的问题（都已修）**
1. 三类缺口不能 `if/elif` 互斥——`CA20261218-006` 同时缺流水 + 记错科目，选一个就漏一个；改成三类独立判定 + `gapTypes` 列表
2. 恒等式不能合成一条——「缺凭证」那 7 张的流水其实已落，合成一条会被重复扣掉 127.20；改成 `flowResidual` / `voucherResidual` 两条独立残差
3. 订正凭证的钱必须归到原单头上——`-FIX` 按 `biz_no` 分组会算成另一张单，补完永远判「记错」；`selectSubjectNetByBizNo` 的分组键去掉 `-FIX` 后缀
4. **`biz_id` 要跳两层**：`inv_cost_adjust.trans_id` 指向本单那笔 `COST_ADJ` 流水，入库流水 id 在它的 `biz_id` 上。第一版直接把 `trans_id` 当 `biz_id`，真机补完 `flow` 仍是 6278.6106；修成 `resolveReceiptFlowId()` 跳两层后 `flow = 7233.7483`。**测试夹具原本写成单跳（把 `trans_id` 直接写入库流水 id），所以 13 例全绿没发现**——夹具已改成真机两跳形状，用例 11 现在真的守这条

**前端**：`ProductionCost.vue` 5002 差异块内新增 `.rv-panel`（单应记 / 流水已落 / 凭证 5002 三数 + 绿标「两侧已平」/ 红标「可补 X」+ 逐单缺口明细 + 两个补账按钮），`doPreview` 顺带拉对照；`finance.ts` 加 5 个 interface + 3 个函数。

**测试**：`RevaluationRepairTest` 13 例全绿（jdbc 直写四种脏形态；夹具两跳）。四条反向验证实红：① `missingRealizedFlows` 去掉 `diff≠0` → 用例 10 红；② 幂等判据改成按金额 → 用例 9 红；③ `repair-vouchers` 不判「已有含 5002 行凭证」→ 用例 13 红；④ `biz_id` 退回单跳 → 用例 11 + 8 红（`expected 882003 but was 940001`、`流水 22 → 12.5`）。回归 `VarianceCloseGateTest(8) / ProductionVarianceCloseTest(19) / WipDiffAttributionTest(7)` 34 例全绿。

**真机验收（2026-12，逐分吻合）**：`repair-flows` `repaired=71 / 955.1377`（复跑 71 skip）；`repair-vouchers` `repaired=8 / 119.8`（含 `CA20261218-006-FIX` 借 5001 7.4 / 贷 5002 7.4，327 张 skip、`CA20261218-007` 0 金额跳过）；`reconcile` 三列全 7233.7483、两残差 0、三缺口全 0、`repairable=false`；`preview` `balance −315.3087 / ideal −55.4611 / contaminated −259.8476 / unexplained 0 / blocking 0 / clean true`。执行前 `pg_dump` 四表到 `/tmp/m129-backup.sql`（812 KB）。

**浏览器回归**：`e2e/m129-revaluation-repair.mjs` 27 断言全绿（面板三数与接口逐一相等、「两侧已平」绿标在场、红标与补账按钮自动隐藏、闸门 `clean=true`、`SPLIT_ESTIMATE_DIFF` 仍标 ABSORBED），截图 `e2e/m129-01-reconcile.png`。

**未做**：真跑 `POST /variance-close` 结掉 2026-12（属 M127 结转链路，会新增 300+ 张重估单，等用户要月结时再执行；闸门已 `clean=true`）。

## M130 重估写路径补齐已实现流水

**背景**：M129 补完历史缺口后真跑了一次 2026-12 结转，3 分钟内又冒出 13 张 / −18.5461 缺口（`CA20261231-001/003/004/025/029/035/038/040/053/055/056/057/058`），形态与刚修的 71 张一模一样。逐单取证：凭证记的是 `diff + realized` 全额（对），流水只有 `COST_ADJ` 那半截（`adjustOne` 只走 `adjustCost` 写在手部分），「已实现」只落在单据字段 `realized_diff_amount` 上——**每结一次账就长一批缺口**，靠补账永远追不上。设计见 `docs/revaluation-writepath-design.md`。

**代码改动**（D1 + D3；D2 只是语义确认不改代码）
- `InvCostAdjustService.adjustOne`：`adjustMapper.insert` 之后、凭证之前，`realizedDiff ≠ 0` 时补一条 `COST_REALIZED`（`biz_id` = 完工入库流水 id、`biz_no` = 重估单号、`quantity/balance_qty = 0`、`trans_time` 取单据日期而非 now）
- `InvCostAdjustService.effectiveAdjustments`：删掉「按 `biz_no = 工单号` 选流水 + 用单据 `realized_diff_amount` 打补丁」两处拼数，改成「先取该工单 `MES_IN` 流水 id → 按 `biz_id` 汇总 `COST_ADJ + COST_REALIZED`」，与 `CostVarianceCloseService` / `OverheadService` 两份副本口径统一（M129 补的流水 `biz_no` 是单号，按工单号筛根本选不到）

**测试**：`CostRealizedFlowTest` 16 例全绿（用例 9 改名 `partiallyShippedWritesBothParts` 断言两笔同挂一条入库流水、新增 9b 三列相等、9c 全在库不写 0 金额、9d 连续两次重估不双算）。三条反向验证实红：① 去掉 D1 插入 → 9/9b/9d 3 红；② 补丁与流水并存 → 9d 红（45 → 37.5）；③ `biz_id` 不跳两层 → 3 红。成本类回归 11 类 153 例全绿（CostAdjust 16 / ProductionVarianceClose 19 / VarianceCloseGate 8 / RevaluationRepair 13 / ReceiptCostSplit 19 / InventoryCostLedger 14 / ProductionCostSummary 17 / WipDiffAttribution 7 / OverheadAllocation 19 / WorkOrderCost 9 / ProductionVoucher 12）。

**真机验收（2026-12-31）**
- 补存量：`repair-flows` → `repaired 13 / −18.5461`、`skipped 71`、`failed 0`；`reconcile` 三列全 6918.4377、两残差 0、三缺口 0、`repairable=false`
- 验写路径：`rollback`（`CG202612-003` → REVERSED）→ 用含 D1 的 jar 重跑 `close`（`CG202612-004` APPLIED、66 批、`stockAmount −236.8512 / realizedAmount −78.4575 / totalAmount 315.3087`）→ `reconcile` 单量 402 → 534、三列仍全 **6918.4377**、缺口仍 **0** —— **写路径不再长缺口**
- `preview`：`balance 0.0019`（结转后剩厘级尾差）、`status APPLIED`、`candidateCount 66`、`totalAmount 0`、`forced` 未触发
- 备份：`/tmp/m130-backup.sql`（补账前四表 937 KB）、`/tmp/m130-postrepair.sql`（补账后四表 942 KB）

**未做**：前端无改动。

**e2e 复跑（2027-01-01）**：`e2e/m129-revaluation-repair.mjs` **27 断言全绿、0 异常**——该脚本用接口返回值互比（不硬编码绝对金额），因此结转后的口径变化（`balance −315.3087 → 0.0019`、`ideal 259.8495`）不影响它，原担心的「数字断言要改」不成立。复跑前机器重启导致 `yichen-postgres / yichen-redis` 处于 `Exited(255)`、后端与 dev server 全停，恢复后数据完好（`inv_cost_adjust` 534 张、`CG202612-004 APPLIED`）。

## M131 存货缺口单据收口：D1 守卫 + 10 张重记账

**背景**：M130 交付后对 2026-12 跑关账前检查，唯一实质账错是 `STOCK_VOUCHER_GAP` 10 张 / **−777.00**。逐单取证分两类：缺凭证 3 张（`RK20261205-005` −315、`RK20261205-006` −210、`SD20261205-001` +262.5）+ 凭证已作废但库存流水没回滚 7 张（各 −73.5）。根因是 `FinanceService.voidVoucher` **只把 `POSTED → VOID`，不看凭证背后有没有业务单据**——库存流水留着、凭证没了，账实差就是这么来的；而 `uk_fin_voucher_biz` 是 `(tenant_id, biz_type, biz_id)` **不过滤 `status`**，VOID 凭证继续占坑，同单据重出必被唯一索引挡住，这 7 张因此「只能看不能修」。设计见 `docs/stock-gap-rebook-design.md`。

**代码改动**
- `VoucherBizType`：加 `CARRIER_BIZ_TYPES`（15 族）+ `hasBusinessCarrier()`；**刻意排除 `OVERHEAD_COLLECT` / `OVERHEAD_ALLOC`**——它们的载体就是费用归集单本身，`OverheadService` 走 `OverheadVoucherPort` 成对撤销，进白名单会把「撤销归集」拦死
- `FinanceService.voidVoucher`：命中业务载体抛 `30002`，消息点名族中文名 + 指路「到对应单据走作废/反做」「凭证确实丢了就到库存成本页的『单据级缺口』重记账」
- `VoucherGapService`：`VoucherGapRow` 加 `repairable` / `rebookedVoucherNo`，`reconcile` 末尾 `fillRepairable()` 回填（判据：`MISSING`/`VOIDED` + 有 `bizNo` + 金额非 0 + VOIDED 不挑族 / MISSING 该族已登记模板）
- 新建 `StockGapRebookService`（台账驱动、逐条 try/catch、不加方法级事务）+ `StockGapRebookController`（`POST /api/v1/finance/stock-gap/rebook`，权限沿用 `fin:period`，避开坑 49 三处改动）
- `InventoryCostMapper.selectVoucherDocAgg`：凭证侧聚合加 `AND v.biz_id >= 0` 跳过墓碑（**不能写 `> 0`**，会丢 `biz_id = 0` 的 `UNKEYED` 族）
- 前端：`api/report.ts` 加两字段 + `stockGapRebook()`；`InventoryCost.vue` 缺口栏加「一键重记账（N 张）」+ 明细表 `fixed=right`「重记账」列 + `el-alert` 结果条 + `afterRebook()` 同时重拉缺口与估值

**关键设计修正（第一版实跑推翻）**：第一版让**新凭证取负 `biz_id`** 绕唯一索引，第一个用例就红——台账按 `(族, biz_id)` 对账，负 id **映射不回原单据**，产出「作废 −120 + 无流水 +120」一对假缺口（合计 0、单据级仍不平）。改为**腾坑方案**：重记账前把原 VOID 凭证的 `biz_id` 挪到负数段、`biz_no` 加 `-VOID` 留墓碑，坑位腾空后新凭证用**原单据 `biz_id`** 落回；`post` 失败调 `restoreTombstone()` 还原，否则该单永久不可修。

**测试**：`StockGapRebookTest` 7 例全绿。三条反向验证实红：① `hasBusinessCarrier` 恒 false → 用例 7「nothing was thrown」；② 新凭证改回负 id → 用例 1「expected 880810 but was −2138818452117299201」；③ 作废类改按族模板重算 → 用例 1「expected 3 but was 2」。连带修既有造数：`LedgerTest.voidVoucherExcluded` 与 `VoucherGapTest.voidedVoucher` 原靠 `voidVoucher` 造 VOID 状态、被 D1 拦，改为 `jdbc.update("UPDATE fin_voucher SET status='VOID' WHERE id=?")`。回归 `StockGapRebookTest,VoucherGapTest,LedgerTest,BalanceSheetTest,FinPeriodCloseTest` 58 例全绿。

**真机验收（2027-01-01）**
- 备份 `/tmp/m131-before.sql`（四表 1137366 B）→ install finance/report + 重打 admin jar（90698189 B）→ 重启后端
- 前后：gap `−776.9999`、variance `−776.9999`、220 张单 / 12 行，10 张全 `repairable=true`
- `rebook` 点名 10 张：**repaired 10 / failed 0 / repairedAmount 777.0** → 新凭证 `PZ20270101-001`~`-010`
- 复验：gap `0.0001`、variance `0.0001`、`reconciled=true`、`mismatched=0`（只剩两行 `UNKEYED` 差 0）
- 关账清单：`blockCount 0`、`warnCount 3 → 2`、`canClose true`，`STOCK_VOUCHER_GAP` 消失（剩 `UNREVIEWED_DOC` 69 张、`IMPAIRMENT_NOT_PROVISIONED` 72940.1787）
- 空 `docNos` 复跑：`requested 0 / repaired 0`（台账驱动，不重复补）
- D1 真机：对 `RK20261205-005-REBOOK`（id `2138820188164849665`）调 `voidVoucher` → `30002` + 中文指路，凭证仍 `POSTED`

**浏览器回归**：`e2e/m131-stock-gap-rebook.mjs` **14 断言全绿、0 异常**（入口按钮「记账范围自检」→ 抽屉 tab「按单据」→ 缺口栏「一键重记账」；断言覆盖按钮文案张数、重记后缺口收敛、`el-alert` 结果条、复跑归零）。

**连带修：三个日期敏感测试类（既有缺陷，每月 1 号必红）**。批量回归时 `RevaluationRepairTest`（13 红 10）、`ExpenseClaimReversalTest`（14 红 3）、`OpeningBalanceTest`（8 红 2）全红，单跑同样红（非隔离问题）。根因都是**测试自己写死了年月，而今天是 2027-01-01**：
- `RevaluationRepairTest`：造数用 `now().minusDays(2)`，月初头两天「2 天前」掉到上月，而 `CostRevaluationReconcileService.loadDocs` 按 `created_time ∈ [本月1日, 下月1日)` 过滤 → 本期取不到单据。修法：造数锚点改 `DOC_DAY`（本月 1 日，若 1 日未过则取今天）+ 同日不同时刻（9/11/12/13 点）保留「入库 → 重估 → 实现」顺序
- `ExpenseClaimReversalTest`：`CLAIM_DATE` 写死 `2026-12-20`、`closePeriod("2026-12")`、`profitOf("2026-11"/"2026-12")`，而 `reverse()` 的红冲日期是 `now()` → 跨月后「已关期间拦截」拦不到、「现金流相抵」也相抵不了。修法：`CLAIM_DATE = LocalDate.now()`、上月 = `now().minusMonths(1)`、`closePeriod(YearMonth.now())`、`profitOf(YearMonth)` 按月算区间
- `OpeningBalanceTest`：区间右端是今天，`from.plusDays(4)` 在 1 号直接落到区间外 → 本期发生额全成 0。修法：新增 `bizDay(n)`（本月第 n 天但不晚于今天）
- 修完三类全绿：`ExpenseClaimReversalTest` 14、`RevaluationRepairTest` 13、`OpeningBalanceTest` 8

## M132 缺口重记账：按流水类型拆凭证 + 模板补全

**背景**：M131 交付后复核模板，发现三处**可复现的真缺陷**，与「真机当时没有生产族缺口」这个运气有关：
- **键错位**：`MISSING_TEMPLATES` 用凭证 `biz_type` 当键（`PROD_RECEIPT`），而台账行 `bizType` 取的是**流水侧**（`MES_WORK_ORDER` / `MES_ISSUE`）→ 生产族模板**从未生效过**
- **一行含两种业务**：同一工单的领料（`MES_OUT`，借 5001/贷 1405）与完工（`MES_IN`，借 1405/贷 5001）在台账聚成一行，缺凭证时要补**两张**，两行一张的模板摆不出来
- **盘点方向**：`StockAdjustVoucherPoster` 的口径是「方向由净额符号定」，M131 固定方向会把**盘亏记成盘盈**（真机有 `CHECK_OUT` 2 笔、`OTHER_OUT` 3 笔）

设计见 `docs/stock-gap-rebook-template-design.md`（含 §8 落地修正）。

**代码改动**
- `StockGapRebookService` 整体重写：`Mode{FIXED, NET_BY_SIGN}` + `VoucherTemplate(transTypes, voucherBizType, mode, debit, credit)`；`TEMPLATES` 改为 `Map<族, List<VoucherTemplate>>`（键用 `row.getFamily()`），登记 8 族 9 项；`matchTemplates` 采用「任一命中 + 未覆盖类型整体拒绝」；`hasTemplate` / `isRepairable` / `whyNotRepairable` 改静态公开；`rebookOne` 返回 `List<Item>`（生产族两张）；幂等按 `(biz_type, biz_id)`（`MISSING`）/ 按 `biz_no`（`VOIDED`）
- `VoucherBizFamily.bizTypesOf(family)`：族 → 流水侧全部 `biz_type`（生产族要把 `MES_WORK_ORDER` / `MES_ISSUE` 的流水一起捞回来）
- `InventoryCostMapper.selectDocTransTypes(toTime)` + `DocTransTypeRow`：一次批量取「单据 → 流水类型集合」，`VoucherGapService.fillRepairable` 据此判 `repairable`（不逐行查库）
- 刻意不登记并给出原因文案：`SALES_RETURN`（四行：借 1405/贷 6401 + 借 1122/贷 6001）、`PURCHASE_SUBCONTRACT_RECEIPT`（三行，金额要按组件/加工费拆）、`COST_ADJUST`（走 M129 重估补账入口）

**三处设计在真机被推翻（详见设计文档 §8）**
- **`biz_no` 只有 32 字符**：原文把幂等键定成 `单号 + "-REBOOK-" + 凭证biz_type`，`PURCHASE_SUBCONTRACT_ISSUE`（27 字符）加上单号直接溢出 → 真机 4 张凭证 **0 成功 / 4 失败**，接口只回 `FAILED` 不报错。改为短号 + `(biz_type, biz_id)` 判重
- **`FIXED` 不许按净额符号翻转**：出库类流水净额天然为负，模板写死的方向被翻两次（`PUR_RET` 记成借 1405、`SALE_OUT` 记成借 1405）；`flip` 只归 `NET_BY_SIGN`
- **净额符号按 `quantity` 判**：原来用 `CONSUME_TYPES` 集合判出库，与台账 `SIGNED_AMOUNT`（`CASE WHEN quantity > 0`）两套规则；改成同源，`OUT_TYPES` 常量删除

**测试**：新建 `StockGapRebookTemplateTest` **9 例**（生产领料/完工/混合两张/0 净额分段/采购退货方向/盘亏按符号/委外发料与退料/多行族拒绝修/未覆盖类型拒绝）。三条反向验证实红：① 模板键改回 `row.getBizType()` → 生产族 4 例红；② 生产族只取第一个模板 → 用例 3/4 红；③ `INV_CHECK` 改 `FIXED` → 用例 6「借方科目 expected 6602 but was 1405」。M131 的 `StockGapRebookTest` 7 例同步改（单号去类型后缀；用例 4 从「盘点族不可修」改为「盘盈可修 借 1405/贷 6602」）。七类回归 `StockGapRebookTest,StockGapRebookTemplateTest,VoucherGapTest,LedgerTest,RevaluationRepairTest,InventoryCostLedgerTest,LedgerReconcileTest` **95 例全绿**。

**真机验收（2027-01-01，六条判据全过）**
- 重打 jar（`install inventory/report/finance` + `package admin`）→ 重启 18080；备份 `/tmp/m132-verify-before.sql`（`fin_voucher` + `fin_voucher_line`）
- ① 造 3 单（`inv_transaction` 直插，出库 `quantity` 记负）：`M132V-WO-1`（`MES_ISSUE`）、`M132V-WO-2`（`MES_WORK_ORDER`）、`M132V-CHK-1`（`INV_CHECK`）→ 台账三行 `repairable=true`（M131 时代生产族必为 false）；`M132V-SR-1`（`SALES_RETURN`）为 `false`，点名重记账回「销售退货凭证是四行（成本回冲 + 收入冲减），两行模板会漏收入侧」
- ② `PZ20270101-011`（`PROD_ISSUE`）：借 5001 300 / 贷 1405 300
- ③ `PZ20270101-012`（`PROD_ISSUE` 300）+ `PZ20270101-013`（`PROD_RECEIPT` 借 1405 500 / 贷 5001）→ 混合工单出两张，补完该行从缺口消失
- ④ `PZ20270101-014`（`INV_CHECK`）：借 6602 120 / 贷 1405 120（盘亏方向没反）
- ⑤ 复跑 `repaired 0 / skipped 3 / failed 0`；整体 `repaired 4 / skipped 1 / failed 0 / repairedAmount 1220.0`
- ⑥ 清理（4 张凭证 + 8 行分录 + 5 条流水删除）→ `docCount 220`、`gap 0.0001`、`reconciled=true`，与执行前一致

**浏览器回归**：`e2e/m131-stock-gap-rebook.mjs` **14 断言全绿、0 异常**（前端本轮无改动，用于确认没被后端语义变化带坏）。

**文档**：设计文档新增 §8（biz_no 32 字符、FIXED 不翻转、符号按 quantity、六条真机判据、测试口径），`AGENTS.md` 追加坑 233/234/235。

---

## M133 缺口重记账的跨期落账（2027-01-01）

**起因**：M131/M132 把「可修范围」补齐了，但漏了一条运维前提——重记账的凭证日期取**流水发生日**，而 `FinanceService.post` 对非期末结转类凭证一律 `requireOpen(voucherDate)` 且重记账用的 biz_type 都不在豁免名单里。**原期间一关账，历史缺口每张都只能返回「期间 X 已关账」**，用户唯一的出路变成反关账整个月。真机 M131 那 10 张缺口就是 12 月底盘点时才发现的，凭证日期全在 12-21~12-31，一关账就全废。

**口径**：不引入 SAP 第 13 期/用友调整期（`fin_period` 是 `yyyy-MM`、报表与关账清单都按 `periodOf` 分组，改动面太大）。改为「原期间已关账 → 凭证日期落到今天（当期），备注写明原期间与原单号」，报表口径完全不变，溯源靠 `remark` + `biz_no`。

设计见 `docs/stock-gap-rebook-carry-forward-design.md`（含 §8 真机实证）。

**代码改动**
- `FinPeriodService.closedPeriods()`：一次取回 `status='CLOSED'` 的期间集合（逐单调 `requireOpen` 在生产族「一单两张凭证」时会翻倍查库）
- `StockGapRebookService.carried(original, closed)`：未关账 → 原日期（行为一字不变）；已关账 → 今天；**今天所在期间也关着 → 抛 `PERIOD_CLOSED` 并同时点出两个期间**（不替用户决定反哪一个）
- 两处 `setVoucherDate` 都改走 `carried`（`MISSING` 模板分支 + `VOIDED` 照抄分支）；`carriedNote` 拼进凭证备注；`buildFromVoidVoucher` 不再自己 `setVoucherDate`、也改为接收已查出的 `original`（少一次查询）
- `StockGapRebookResult` 加 `carriedForward`，`Item` 加 `carriedFrom/carriedTo`；`tally` 只算 `CREATED` 且 `carriedFrom != null` 的项；`message` 追加「其中 N 张因原期间已关账记入当期 YYYY-MM」
- `StockGapRebookService.isRepairable`：**`MISSING` 且已有重记账凭证 → 不可修**（真机实证：跨期后历史时点台账一直标「可修」，点下去只是幂等跳过）；`VOIDED` 不受此限（重记账凭证后来又作废，凭证载体确实又缺了）
- `VoucherGapService.fillRepairable`：**先设 `rebookedVoucherNo` 再算 `repairable`**（顺序反了这条判据永远读不到 null 之外的值——第一版就是这么错的，用例 5 直接红）
- 前端 `InventoryCost.vue`：结果条每行显示「跨期：原 2026-11 已关账 → 记入 2027-01」；批量确认文案补一句「原期间已关账的单会自动记入当期，并在凭证备注里写明原期间与原单号」

**测试**：新建 `StockGapRebookCarryForwardTest` **5 例**（已关账跨期/未关账原日期不变/VOIDED 也跨期/两期间都关→FAILED 且点出两个期间/跨期后历史时点不再标可修）。反向验证实红：把 `carried` 临时改回「一律返回原日期」→ 用例 1/3/4 **3 例红**，失败原因正是「期间 2026-11 已关账，不能记账或冲销该期间的凭证」。八类回归 `StockGapRebookCarryForwardTest,StockGapRebookTemplateTest,StockGapRebookTest,VoucherGapTest,InventoryCostLedgerTest,LedgerTest,LedgerReconcileTest,RevaluationRepairTest` **100 例全绿**。

**真机验收（2027-01-01，四条判据全过）**
- 重打 jar（`install inventory/report/finance` + `package admin`）→ 重启 18080；备份 `/tmp/m133-before.sql`（`fin_voucher` + `fin_voucher_line` + `fin_period`，618 KB）
- ① 造两张缺口流水（`inv_transaction` 直插）：`M133V-1`（`2026-11-30`）、`M133V-2`（`2026-12-31`）→ 台账两行 `repairable=true`；`docCount 222 / gap 60.0001`
- ② 关账 2026-11：**先被拦**——`30002 期间 2026-11 有 1 项关账例外：存货缺口单据（1 张缺凭证）`，`force + forceReason` 才放行（留痕：`force_reason`）
- ③ 一次 rebook 两张 → `repaired 2 / failed 0 / carriedForward 1`：`PZ20270101-011` 日期 **2027-01-01**、备注「原期间 2026-11 已关账，跨期记入 2027-01（原单号 M133V-1）」；`PZ20270101-012` 日期 **2026-12-31**（业务发生日、未跨期）；两张都是 借 5001 30 / 贷 1405 30
- ④ 台账两时点对照：`asOf=2026-12-31` 时 `M133V-1` 仍 `MISSING` + `repairable=false` + `rebookedVoucherNo=PZ20270101-011`（**这正是补丁的由来**）；`asOf=2027-01-01` 时 `gap 0.0001 / reconciled=true`
- ⑤ 反关账 2026-11（`reopen_reason` 留痕）→ 回 `OPEN`；清理 2 张凭证 + 4 行分录 + 2 条流水 → `docCount 220`、`gap 0.0001`、`reconciled=true`，与执行前逐字一致

**浏览器回归**：新增 `e2e/m133-carry-forward.mjs`（**自造数、自清理、可重复跑**：造 2026-11 缺口 → force 关账 → 页面点「一键重记账」→ 断言结果条含「其中 1 张因原期间已关账记入当期 2027-01」「跨期：原 2026-11 已关账 → 记入 2027-01」「PZ…」→ 台账转「已修过不可再修」→ 清理并反关账 → 缺口归零）**14 断言全绿、0 异常**；`e2e/m131-stock-gap-rebook.mjs` 同步复跑 **14 断言全绿**（页面没被带坏）。

**文档**：设计文档新增 §8（先造缺口再关账会被拦、五条真机实测、可修判据补丁、反向验证），`AGENTS.md` 追加坑 236/237。

## M134 缺口重记账：多行族补凭证（2027-01-01）

**起因**：M132 把「科目摆法唯一确定」的族补到 8 族 9 项，把两个多行族（销售退货四行、委外收货三行）刻意排除，理由写在 `NOT_REGISTERED` 里。回头核实：这两个族的**科目其实唯一确定**（照既有 poster 抄即可），卡住的只是「金额从哪来」——流水侧只有一个带符号金额，拆不出退货的收入冲减与委外收货的组件/加工费。而这两组金额**单据上早就落库了**（`sales_return.total_cost/total_amount`、`pur_subcontract_receipt.component_cost_amount/processing_amount/total_amount`）。补完覆盖 **10 族 11 项**，「可修」第一次覆盖全部真业务族。

设计见 `docs/stock-gap-rebook-multiline-design.md`（含 §8 真机实证与两处修正）。

**代码改动**
- `StockGapRebookService`：新增 `Side` / `DocField` / `DocLine` / `DocLinesTemplate` 与 `DOC_TEMPLATES`（两条：销售退货 借1405/贷6401 + 借6001/贷1122；委外收货 借1405 合计 / 贷1408 组件 / 贷2202 加工费）；`matchDocLines` / `hasDocLines`；`rebookOne` 增加多行分支；新增 `rebookDocLines`（幂等 → 单据存在 → 状态在允许集合 → **单据主金额与流水净额差 ≤1 分** → 0 金额行不加 → 借贷自平校验 → `carried` 定日期 → post）；`NOT_REGISTERED` 删两条
- `report/mapper/GapDocAmountMapper`（新建）：`@Select` 直查两张单据表的金额与状态。**report 不能依赖 sales/purchase**（AGENTS §3 依赖方向），用 SQL 只读取值
- `report/support/VoucherBizFamily`：补 `PURCHASE_SUBCONTRACT_RECEIPT` 中文名「委外收货」（此前台账显示族码）
- `isRepairable` / `whyNotRepairable`：认多行模板；「族没登记」与「流水类型没覆盖」文案区分开

**测试**：新建 `StockGapRebookMultiLineTest` **6 例**（四行/收入 0 只出两行/金额不一致拒绝/未审核拒绝/三行/加工费 0 只出两行）。反向验证实红：把模板压成两行 → **用例 1/5/6 三例红**，2/3/4 保持绿。既有 `StockGapRebookTemplateTest` 的「刻意不登记」守卫被正当推翻，改写为 `docLinesFamiliesRegisteredButNeedDoc`（只造流水不造单据 → `failed 2` + 原因含「查不到」，锁住「不凭空补」）。六类回归 **43 例 → 修正后全绿**。

**真机验收（2027-01-01，五条判据全过）**
- 备份 `/tmp/m134-before.sql`（`sales_return` + `pur_subcontract_receipt`，4.4 KB）→ 重打 jar → 重启 18080
- ① 造 `M134V-SR-1`（APPROVED，cost 100/amount 300）+ `SALE_RET` 流水 → 台账族名「销售退货」、`repairable=true`
- ② 造 `M134V-VR-1`（POSTED，350/150/500）+ `SUBCON_IN` 流水 → `repairable=true`
- ③ 一次 rebook → `repaired 2 / failed 0`：`PZ20270101-011` 三行 **1405 借 500 / 1408 贷 350 / 2202 贷 150**（日期 2026-12-18）；`PZ20270101-012` 四行 **1405 借 100 / 6401 贷 100 / 6001 借 300 / 1122 贷 300**（日期 2026-12-20）
- ④ `M134V-SR-2`（单据 cost 改 999、流水仍 100）→ `FAILED` 并同时点出 999 与 100，不落凭证
- ⑤ 幂等重放 → `repaired 0 / skipped 2`；再验跨期：金额改回 → force 关账 2026-12 → `PZ20270101-013` 四行、日期 2027-01-01、`carriedForward 1`、备注带原期间
- ⑥ 清理 3 凭证 + 11 分录 + 3 流水 + 3 单据 → 反关账 2026-12 回 `OPEN` → 台账 `docCount 220 / reconciled=true`，与执行前逐字一致

**浏览器回归**：新增 `e2e/m134-multiline-rebook.mjs` **18 断言全绿、0 异常**；`e2e/m133-carry-forward.mjs`（14）与 `e2e/m131-stock-gap-rebook.mjs`（14）复跑全绿。顺带修掉两个脚本的 id 精度隐患（19 位 id 走 JS 数字字面量会被舍入成 `…000`，M134 脚本因此两条流水撞主键），全部改字符串常量。

**文档**：设计文档补 §8（两处设计修正、五条实测、反向验证、连带修正的既有用例、e2e），`AGENTS.md` 追加坑 238（e2e 里 19 位 id 必须字符串）/ 239（多行模板的核对字段必须两侧都有）。

---

## M135 客户价格协议（数量阶梯 + 生效区间）— 2027-01-01

**选题依据（读代码确认）**：全仓无客户价格主数据（`价格表|priceList|价格协议|customerPrice` 在 `src`/`.sql` 均 0 命中）；物料只有全局参考价 `BaseMaterial.salePrice`，开单时前端把它当默认价带出（`SalesOrder.vue` / `Quotation.vue` 的 `@change="row.price = defaultPrice(...)"`），后端只校验非负——同一客户谈下来的协议价每次开单都要手敲。设计见 `docs/customer-price-agreement-design.md`（对标 SAP 条件价 VK11/PR00、Odoo pricelist、用友/金蝶价格本，只取「客户×物料 + 数量阶梯 + 生效区间」这一层）。

**迁移** `V102__sales_price_agreement.sql`
- 建 `sal_price_agreement`（继承 `BaseEntity` 全列：`doc_no/status/version/审计/deleted/remark`，坑 15）
- 唯一索引 `(tenant_id, customer_id, material_id, min_qty, COALESCE(valid_from, DATE '1900-01-01')) WHERE deleted=FALSE`；**`status` 不进索引**（停用行仍占键，D5）
- lookup 索引 `(tenant_id, customer_id, material_id)`；`sales_order_item` / `sales_quotation_item` 各加 `price_source / agreement_id / agreement_price` 三列
- 权限 `sales:price`（MENU `/sales/price-agreements`，sort 74）：一行一条 `INSERT ... VALUES`，id 用 `(SELECT COALESCE(MAX(id),0)+1 FROM sys_permission)` 动态取（坑 48/56），ADMIN 授权幂等

**后端**（7 个新文件 + 2 处改）
- 新增 `entity/SalesPriceAgreement`、`mapper/SalesPriceAgreementMapper`（`selectMatch` 取价 SQL：`ORDER BY min_qty DESC, valid_from DESC NULLS LAST LIMIT 1`）、`dto/SalesPriceAgreementRequest`、`dto/PriceQuoteView`、`service/PriceResolver`、`service/SalesPriceAgreementService`（`page/detail/quote/create/update/setStatus/delete` + `assertNoOverlap` + `fillNames`）、`controller/SalesPriceAgreementController`
- `SalesOrderService`：注入 `PriceResolver`，`validateRequest` 允许 `price` 为空，`saveItems` 取价并写三列；`SalesQuotationService` 同（`saveItems` 增 `customerId`，报价单取折扣前基价）
- 口径：协议命中 > 物料参考价（`salePrice>0`）> `NONE`（价 0，不阻断开单）；手工改价**不拦**，但留 `agreement_price` 快照

**测试** `PriceAgreementTest` 14 例全绿（阶梯命中/边界 99/生效区间两端/停用/参考价/参考价 0/冲突/首尾相接/订单取价/手工价/报价基价/历史单据不变），六类回归 `PriceAgreementTest,QuotationTest,SalesReturnTest,OpenApiSalesItemsTest,SalesOrderDeliveryDateTest,SalesPromiseAttainmentTest` = **71 例全绿**。

两条反向验证实红（详见设计 §5）：
- 排序 `DESC`→`ASC` → **只 `highTierHit` 1 例红**（低档两例测不出排序，原设计文档写「3 例」已据实修正）
- 注释掉 `assertNoOverlap` → **2 例红**，其中 `disabledNotMatchedButKeyOccupied` 抛的是数据库 `DuplicateKeyException` 原文——反证「校验必须含 DISABLED 行」

测试期修掉的真问题：① 报价单 `validateRequest` 仍拒绝空 `price`（→ 改为「仅显式负数报错」）；② mapper 里 `#{excludeId} IS NULL` 在 PG 参数类型未定（→ `CAST(#{excludeId} AS BIGINT) IS NULL`）。

**前端**
- `api/sales.ts` 追加类型与 6 个函数；新页面 `views/sales/PriceAgreement.vue`（toolbar + 阶梯说明 alert + 列表 + 编辑弹窗 + 启停/删除）
- `SalesOrder.vue` / `Quotation.vue`：物料/数量变动一律走 `quotePrice`，删掉本地 `priceMap`/`defaultPrice`（**界面默认价与保存落库价必须同一口径**）；`priceTouched` 标记（手工改价后不再被回填）、竞态按行维护 `__priceSeq`、提交时未改价的行**不传 `price`**；新增「来源」列（协议价/参考价/手工）
- 路由 `router/index.ts` + 侧栏 `views/layout/Index.vue` 两处补齐（坑 49）
- `npx vue-tsc --noEmit` 通过

**真机验收（2027-01-01，设计 §6 七条全过）**
- 备份：`sal_price_agreement` 验收前为空表（0 行），造数客户/物料自建自删
- ① 造 `M135V-C1/C2`、`M135V-M1`（`sale_price=20`）+ 两条档位（1→10、100→9）→ 页面/接口均可见
- ② `quote?quantity=50` → `10.0000 / AGREEMENT`；③ `120` → `9.0000`；换客户 C2 → `20.0000 / MATERIAL`
- ④ 订单不传价 → 落 `AGREEMENT 10`；手工传 8.5 → 落 `MANUAL 8.5` + `agreement_price 10`；报价单不传价 + 5% 折扣 → 基价 10、`unit_price 9.5`（D8）
- ⑤ 重叠档位 → `30002`「数量档位 1 已有一条生效区间重叠的协议（2027-01-01 ~ 不限，状态 ENABLED）」
- ⑥ 停用低档 → 取价回落 `MATERIAL 20`；重建同档位 → `30002` 且文案点名「状态 DISABLED」（应用层先于唯一索引拦下，用户不必看数据库原文）
- ⑦ 清理 2 协议 + 2 订单 + 2 报价 + 客户物料 → `sal_price_agreement` 回 0，与验收前一致
- 真机踩坑记录：直插业务数据写 `tenant_id=0` 时接口报「客户不存在」（业务表由租户拦截器按登录租户拼条件），改 1 后通过

**浏览器回归** `e2e/m135-price-agreement.mjs` **18 断言全绿、0 异常**：侧栏入口 → 建两条阶梯 → 重复档位被拒且弹窗保留 → 订单页数量 50 自动 10（tag「协议价」）→ 数量 120 切 9 → 手工改 8.5（tag「手工」）→ 保存后 psql 复核 `MANUAL / 8.5 / 协议价快照 10` → 停用低档 → 回落 20（tag「参考价」）→ 清理后归零。

回归期修掉一个真实缺陷：`PriceAgreement.vue` 的 `save/toggle/remove` 只有 `finally` 没有 `catch`，档位冲突被拒或删除弹窗点取消时抛 **unhandledrejection**（Playwright 只报 `pageerror: Object`，看不出根因），已按既有约定「提示由拦截器统一给、页面吞异常」补齐 `catch`。

**文档**：设计 §5 反向验证据实改写；`AGENTS.md` 追加坑 240/241/242；`docs/progress-log.md` 本段。

## M136 供应商价格协议 + 采购下单取价 + 最近成交价提示（2027-01-01）

**选题依据**：采购侧此前没有任何价格主数据（`price_list|pricelist|价格表|价格协议|supplier_price` 在 `pur_*` / 前端 0 命中），`BaseMaterial` 只有全局 `purchasePrice` 参考价，`PurchaseOrderService.validateRequest` 还硬性要求行价非空 —— 同一个供应商长期谈定的价，每次开单都得人肉记。设计见 `docs/supplier-price-agreement-design.md`（D1~D13）。

**迁移 `V103__purchase_price_agreement.sql`**
- 建 `pur_price_agreement`（`supplier_id/material_id/price/valid_from/valid_to` + 审计列）；唯一索引 `(tenant_id, supplier_id, material_id, COALESCE(valid_from,'1900-01-01')) WHERE deleted=FALSE` 刻意**不含 `status`**（停用行仍占键，防同起点两条互相矛盾的价）
- 查价索引 `(tenant_id, supplier_id, material_id, valid_from DESC NULLS LAST)`
- `purchase_order_item` 加 `price_source / agreement_id / agreement_price` 三列 + `COMMENT ON`
- 权限 `purchase:price`（MENU `/purchase/price-agreements`，sort_no 16）动态取号 + ADMIN 幂等授权

**后端（`yichen-erp-purchase`）**
- `PurchasePriceResolver`：只算价，链为 协议 > 物料参考进价 > 无（NONE 时价 0，不阻断开单），基准日取**单据日期**
- `PurchasePriceAgreementService`：CRUD + `assertNoOverlap`（区间相交即拒、含 DISABLED 行、首尾相接放行、两端都不限必须拒）+ `fillRecentDeals`（只认 `APPROVED` 入库行、倒序、近 90 天加权均价，**只提示不进取价链**）
- `PurchasePriceAgreementMapper.selectMatch`：`status='ENABLED'` + 区间包含 + `ORDER BY valid_from DESC NULLS LAST LIMIT 1`
- `PurchaseOrderService`：`validateRequest` 由「价必填」改为「仅显式负数报错」；`saveItems` **无条件算一次 quote**（手工价也要留协议价快照），按用户填没填决定 `price` 与 `price_source`
- `PurchaseOrderItem` 加三字段；控制器管理接口 `purchase:price`、取价接口 `biz:purchase`

**测试 `PurchasePriceAgreementTest` 14 例（14/14 绿）**：取价链、区间端点、停用占键、区间相交/首尾相接/两端不限、单据行来源与快照、最近成交倒序与加权均价、草稿入库被忽略、改协议不影响历史。
反向验证实测：`assertNoOverlap` 短路 → **3 例红**（其中两例抛的是数据库 `DuplicateKeyException` 原文，正说明应用层校验漏了用户就得看库报错）；取价 SQL 去掉 `status='ENABLED'` → **1 例红**；去掉 `APPROVED` 判定 → **1 例红**。

**前端**
- `api/purchase.ts`：`OrderItem` 补 `priceSource/agreementId/agreementPrice`，`price` 类型放宽为 `number | null`（null = 让后端取价）；新增协议 6 个接口与 `quotePurchasePrice`
- 新页面 `views/purchase/PriceAgreement.vue`（区间说明 alert + 列表 + 弹窗 + 启停/删除，`await` 全部带 `catch`，坑 242）
- `PurchaseOrder.vue`：行 `price` 初值改 `undefined`；选物料/换供应商走 `refillPrice`（手工价不被覆盖）；单价输入框下方小字显示价源（协议价/参考进价/手工/无价）——**不新增列**，弹窗 880px 装不下第 8 列（坑 59）
- 路由 `router/index.ts` + 侧栏 `views/layout/Index.vue` 两处补齐（坑 49）
- `npx vue-tsc --noEmit` 通过

**真机验收（2027-01-01，18080 + 15432，V103 执行成功）**：协议 2.5 元命中 `AGREEMENT`（参考进价 3.2）→ 重叠区间 `30002` 点名「2027-01-01 ~ 不限，状态 ENABLED」→ 下单不传价落 `2.5000/AGREEMENT/2.5000`（`PO20270101-001` 合计 25）→ 手填 3.1 落 `MANUAL` 且留快照 2.5 → 停用回落 `MATERIAL 3.2`、同起点重建 `30002` 点名 DISABLED、非法状态 `10001` → 最近成交用真机既有入库（12-17 9.0 / 12-16 0.5，`avg90d=4.75`）→ 清理 2 单 + 1 协议后回 0。详见设计 §6「实测记录」。

**浏览器回归 `e2e/m136-price-agreement.mjs` 15 断言全绿、0 pageerror**：侧栏入口 → 建协议 → 重叠被拒且弹窗保留 → 订单页自动带 2.5（价源「协议价」）→ 手改 3.1（价源「手工」）→ psql 复核 `MANUAL/3.1/2.5` → 停用后回落 4.0000（价源「参考进价」）→ 清理归零。

**文档**：设计 §5 反向验证与 §6 实测记录据实改写；`AGENTS.md` 追加坑 243/244/245；`.gitignore` 加 `e2e/m136/`；本段。

## M137 供应商绩效评分卡（交付准时率 + 价格偏差 + 退货率）

**设计**：`docs/supplier-performance-design.md`（12 条决策 D1~D12）。核查确认采购侧完全没有「准时/绩效」口径（`grep '准时|otd|绩效|scorecard|deliveryRate'` 在 purchase/report/迁移/前端 0 命中）。真机数据决定口径：`purchase_order_item` 85 行只有 18 行（21%）填了承诺交期，因此「无交期行单列不进分母」是硬需求。

**后端（`yichen-erp-report`，无迁移、无新权限）**
- 新 `SupplierPerformanceService`：期间入库聚合 → 首次入库日回查全部入库 → 一行只判一次（LATE / PARTIAL_LATE / 准时）→ 价格偏差（订单行快照优先，为空回查协议表，都无则单列）→ 退货按金额 → 评分（`产出 40/价格 30/退货 30`，缺维度按剩余权重归一）→ 汇总与排序
- 4 个 DTO：`SupplierLateRow / SupplierDeviationRow / SupplierPerformanceRow / SupplierPerformanceResponse`；明细带物料编码与名称（出口字段，坑 249）
- 新 `SupplierPerformanceController`：`GET /api/v1/reports/supplier-performance?from&to&supplierId`，权限复用 `report:analysis`
- 复用 purchase 的 6 个 mapper/实体（`AnalysisService` 已是同款跨模块写法）

**测试 `SupplierPerformanceTest` 13 例（13/13 绿，25s）**：准时 / 逾期 / 拆批只判一次 / 收不齐但交期已过 / 无交期不进分母 / 未收单列 / 价格偏差 / 快照优先 / 无协议单列 / 退货率 / 缺维度归一 / 样本不足 / 区间守卫。
开发期修掉 4 个真实缺陷（已写进设计 §5 与 AGENTS 坑 246~249）：`rate()` 当比率用算出 `−0.95`（新增 `share()`）、`@RequiredArgsConstructor` + `final` 集合跨请求污染（改方法局部）、`headMap.isEmpty()` 短路抹掉 `openRows`、明细物料未回填。
反向验证实测三条全红：去「一行只判一次」→ `两批到货只算一行 expected: <1> but was: <2>`；去掉 PARTIAL_LATE 分支 → 用例 4 红；恢复「无入库直接返回空表」→ `结果里没有供应商 885401`。恢复后 13/13 绿。

**前端**
- `api/report.ts` 追加 M137 段（4 个类型 + `supplierPerformance`）
- 新页面 `views/report/SupplierPerformance.vue`：区间 + 快捷（本月/本季/近90天）+ 供应商筛选；5 张汇总卡（整体准时率/退货率/无交期行/未收行/样本不足家数）；9 列表格（合并「交付行数」「三维得分」两列控总宽 1070px，坑 59）；行内「归一」标签与「样本不足」标签；下钻抽屉两张明细表
- 路由 `router/index.ts` + 侧栏 `views/layout/Index.vue` 两处补齐（坑 49，图标 `Medal`）；`npx vue-tsc --noEmit` 通过

**真机验收（2027-01-01，18080 + 15432）**：造 6 单 + 6 入库 + 1 协议（10）+ 1 退货（15）→ `dueRows=4 onTimeRows=2 lateRows=2 onTimeRate=0.5`、`noDueRows=1 openRows=1 partialLateRows=1`、`deviationRate=0.0263 / priceScore=94.7`、`returnRate=0.0385 / returnScore=80.8`、`50.0-94.7-80.8 → 72.6 / C`；明细 `PO-M137T-2 5 天 LATE`、`PO-M137T-4 5 天 PARTIAL_LATE`、`PR-M137T-1 11→10 = 10% AGREEMENT_TABLE`；`to=2027-03-01` 被 cap 到 `2027-01-01`；起始晚于截止 `10001`；未知供应商空表；清理后计数归 0。详见设计 §6.1。

**浏览器回归 `e2e/m137-supplier-performance.mjs` 20 断言全绿、0 pageerror**：侧栏入口 → 首屏带 `from/to`（坑 68）→ 全局口径汇总 → 筛选单行 → 行内六项数字 → 抽屉两条逾期 + 偏差（含物料、11→10、「协议表」）→ 「本月」右端点 = 今天。脚本自造数、自清理。

**文档**：设计 §5 改写为实测（含 4 个缺陷复盘）、新增 §6.1 实测记录；`AGENTS.md` 追加坑 246~249；`.gitignore` 加 `e2e/m137/`；本段。

## M138 供应商准入门禁（停用生效 + 暂停采购，V104，2027-01-01）

**为什么做**：采购侧四处报错写着「供应商不存在**或未启用**」，代码却清一色 `selectById(id) == null`——`base_supplier.status` 从建表起没被任何业务读过，供应商连「停用」按钮都不存在（`SupplierService` 的 `setStatus` 只在 create / 导入里硬写 `ENABLED`）。用户要停掉一个不合格供应商，只有「删档案」这一条路，而删档案会让历史单据失去主数据。

**口径（D1~D12）**：两层准入，`status=DISABLED` → `30007`（整档停用）、`blocked=true` → `30008`（暂停采购，必填原因 1~200 字）；两层正交，同时命中先报停用。拦截点只在**新建采购单据**（采购订单 / 报价单 / 价格协议 / 委外单；请购转单经 `purchaseOrderService.create` 天然受控），submit / approve / 收货 / 退货**一律放行**（存量履行不能因整改被卡死）。查不到供应商仍 `10001`（与坑 65 相反，这里没有供应商根本成不了单）。**不做**：M137 绩效分自动联动拦截、自动到期、暂停历史表、分级黑名单。

**后端**
- `V104__supplier_admission.sql`：`base_supplier` 加 `blocked / block_reason / blocked_at / blocked_by` + 5 条 `COMMENT`；`sys_permission` 加 `base:supplier:status`（BUTTON，parent 取 `biz:base`，动态取号 → 真机落地 `id=215`）+ ADMIN 幂等授权
- `ErrorCode` +`SUPPLIER_DISABLED(30007)` / `SUPPLIER_BLOCKED(30008)`；`BaseSupplier` +4 字段
- `SupplierService`：`requirePurchasable / block / unblock / disable / enable / changeStatus / currentUserId`；`update` 把准入六列一律清 null 再落库（坑 251 的后门）
- `BaseSupplierController`：`POST /{id}/block|unblock|disable|enable`，全部 `base:supplier:status`
- purchase 四处改调 `requirePurchasable`（`PurchaseOrderService` / `PurchaseQuotationService` / `PurchasePriceAgreementService` / `SubcontractService`）；`PurchaseRequisitionService` 的重复校验删除（反向验证证明它被 PO 服务兜住，坑 253）

**测试**：`SupplierAdmissionTest` **14 例全绿**（约 38~45s）。三条反向验证实测变红后恢复：删 `status` 分支 1 红、`unblock` 改回 `updateById` 1 红（坑 61 教科书）、删 `blocked` 分支 **7 红**（五个入口 + 重复暂停 + 正交）。回归两批 **131 例全绿**：`PurchasePriceAgreement/PurchaseQuotation/PurchaseRequisition/PurchaseReturn/CoreBusinessFlow` 79 例，`Subcontract/OpenApiSubcontract/CreditLimit/ZeroPriceDelivery` 52 例。踩点：`purchase_order_item` / `purchase_receive_item` 没有 `line_no` 列，测试排序改 `ORDER BY id`。

**前端**
- `api/base.ts`：`BaseData` +4 字段；`supplierApi` 由 `makeApi` 改为「通用 CRUD + block/unblock/disable/enable 四动作」
- `BaseList.vue`：新增 `extraActions`（按行 `visible`、可选 `confirm`、`perm` 门控、`rowLocked` 去重）；操作列宽度按「当前页最多同时出现几个动作」算（140 + n×72，坑 59）；状态列宽度 90→150，并在「启用/停用」后追加红色「暂停采购」标签（tooltip 带原因与日期）
- `views/base/Supplier.vue`：挂暂停（`ElMessageBox.prompt` 必填原因）/ 恢复（确认后清空）/ 停用 / 启用四个动作
- `views/purchase/PurchaseOrder.vue`、`PriceAgreement.vue`：供应商下拉标「（已停用）/（已暂停采购）」，选中不可采购供应商时出一行红字「保存会被拒绝」
- `npx vue-tsc --noEmit` 0 错

**真机验收（2027-01-01，18080 跑 M138 jar + 15432）**：Flyway `now at version v104`；11 条判据实测——空原因 `10001`、暂停落库（原因/时间/操作人齐全）、暂停后建 PO `30008`、恢复后四列全 `NULL` 且建单成功、停用后 `30007`、停用+暂停同时命中报 `30007`、编辑档案带 `status=ENABLED&blocked=true` 返回 `code=0` 但档案仍是 `DISABLED/false`（后门实测失效）、未知供应商 `10001`；判据 8 另做实证：暂停 `SUP-001` 前后 M137 绩效报表同样 4 行、该供应商仍在，验后已恢复（`blocked=f`）。造数（`M138-T1` 与草稿单）已逻辑删除。

**浏览器回归 `e2e/m138-supplier-admission.mjs` 16 断言全绿、0 pageerror、0 失败响应**：两档标签初始态 → 操作列三按钮不折行（单元格 30px）→ 暂停弹框空原因被 `inputValidator` 拦 → 双标签并存 → tooltip 带原因与日期 → 落库 `true|来料连续不合格，待整改` → 采购订单页下拉标注 + `.admission-warn` 提示 → 恢复后标签消失、落库 `false|NULL|NULL` → 停用后只剩「启用」→ 启用复原 → 编辑弹窗整行回填提交后准入字段不被带改。脚本自造数、自清理。踩点：行内文本断言会被同名按钮骗（要限定 `.el-tag`，坑 252）。

**文档**：设计 §4 改「4 处直连入口 + 请购经 PO」、§5 指向 §7、§6 写成实测（三条反向 + 第 4 条「不红」的结论）、新增 §7 真机与 e2e 实测记录；`AGENTS.md` 追加坑 250~253 与本段；`.gitignore` 加 `e2e/m138/`。

## M139 客户准入门禁（停用生效 + 暂停发货）

**为什么做**：与 M138 同一个缺口在销售侧 —— `SalesOrderService` / `SalesQuotationService` / `SalesPriceAgreementService` 的报错都写「客户不存在**或未启用**」，实现只判 `selectById`；`base_customer.status` 从建表起没被任何业务读过，客户档案连「停用」入口都没有（`create` 硬写 `ENABLED`，`update` 只把 `code` 置空）。客户欠款催收、合同到期、商务争议时，用户没有任何办法「暂停给这个客户发货」，只能删档案（历史单据失去主数据）。

**口径（D1~D12）**：两层准入，`status=DISABLED` → `30009`（整档停用）、`blocked=true` → `30010`（暂停发货，必填原因 1~200 字），两层正交、同时命中先报停用。**拦截点 = 建单 + 出库审核**（销售订单 / 报价单 / 客户价格协议 + `SalesDeliveryService.markApproved`）——这是与 M138 刻意不同的一处：暂停采购是「别再下单、在途货照收」，暂停发货是「别把货发出去」，只拦建单等于没做。放行 = 订单 `submit`/`approve`、销售退货、开票、核销、信用放行单申请。**与信用闸解耦**（D7）：放行单只豁免额度超限，暂停状态下出库照样 `30010`，且闸位顺序是「资质 → 金额 → 扣库存」。查不到客户仍 `10001`（与坑 65 相反）。**不做**：自动到期、暂停历史表、分级黑名单、与信用额度联动。

**后端**
- `V105__customer_admission.sql`：`base_customer` 加 `blocked / block_reason / blocked_at / blocked_by` + 5 条 `COMMENT`；`sys_permission` 加 `base:customer:delivery`（BUTTON，parent 取 `biz:base`，动态取号 → 真机落地 `id=216`）+ ADMIN 幂等授权（坑 48/56）
- `ErrorCode` +`CUSTOMER_DISABLED(30009)` / `CUSTOMER_DELIVERY_BLOCKED(30010)`；`BaseCustomer` +4 字段
- `CustomerService`：`requireShippable / block / unblock / disable / enable / changeStatus / requireExists / currentUserId`；`update` 把准入五列一律清 null 再落库（坑 251 的后门）
- `BaseCustomerController`：`POST /{id}/block|unblock|disable|enable`，全部 `base:customer:delivery`
- sales 四处：订单 / 报价单 / 客户价格协议改调 `requireShippable`；`SalesDeliveryService.markApproved` 在信用闸前加准入闸（注释写明「拒单时库存必须未动」）

**测试**：`CustomerAdmissionTest` **17 例全绿**（约 41s）。三条反向验证实测变红后恢复：删 `status` 分支 **2 红**、`unblock` 只清两列 **1 红**（坑 61 教科书）、删 `blocked` 分支 **7 红**（订单/报价/价格协议/出库/重复暂停/正交/D7 放行单一次全覆盖）。回归三批 **138 例全绿**：`CreditLimit/ZeroPriceDelivery/Quotation/PriceAgreement` 50 例，`SalesReturn/CreditRelease/SalesmanAging/CustomerBatchUpdate` 65 例，`CoreBusinessFlow/SalesTraceability/SalesOrderDeliveryDate/SalesPromiseWrite` 23 例。

**前端**
- `api/base.ts`：`customerApi` 由「通用 CRUD + 批量变更」扩成「+ block/unblock/disable/enable 四动作」
- `BaseList.vue`：冻结标签与 tooltip 前缀从写死的「暂停采购」抽成 `blockLabel` prop（默认沿用旧文案）——共用组件不许写死业务词（坑 255）
- `views/base/Customer.vue`：挂暂停发货（`ElMessageBox.prompt` 必填原因，提示里写明「未审核的出库单也审不过；订单审批与退货不受影响」）/ 恢复 / 停用 / 启用；传 `block-label="暂停发货"`
- `views/sales/SalesOrder.vue`、`Quotation.vue`、`PriceAgreement.vue`：客户下拉标「（已停用）/（已暂停发货）」，选中不可发货客户时出一行红字「保存会被拒绝」
- `npx vue-tsc --noEmit` 0 错

**真机验收（2027-01-01，18080 跑 M139 jar + 15432）**：Flyway `now at version v105`；`sys_permission` 落地 `216 / base:customer:delivery / BUTTON / parent 21 / sort 5`，ADMIN 授权 1 条。九组判据实测——空/空白/201 字原因 `10001`；暂停后建订单 `30010`（含编码与原因）；停用后 `30009`；**出库审核 `30010` 且库存 `112 → 112` 未动、单据仍 `DRAFT`、`delivered_qty=0`、凭证 0 张**；恢复后四列 `f|<null>|<null>|<null>` 并可发货（库存 → 109、单据 `APPROVED`）；`PUT` 带 `status=ENABLED&blocked=false` 返回 `code=0` 但档案仍 `DISABLED/true`（后门实测失效，`remark` 正常生效）；暂停后建退货单成功；停用→启用后 `blocked` 仍在、建单仍 `30010`。**现场收口走业务反向路径**（坑 256）：3 件出库后打 1 件 + 2 件两张退货并审核，库存 `112 → 109 → 110 → 112`、应收 `300 → 200 → 0 SETTLED`、凭证三张净额 0，未做任何改库回滚；客户档案复位 `ENABLED / blocked=f / 三列 NULL / remark 空`。

**浏览器回归 `e2e/m139-customer-admission.mjs` 17 断言全绿、0 pageerror、0 失败响应**：列表初始态 → **操作列按钮是「暂停发货」且整行不含「暂停采购」**（防共用组件串台）→ 操作列不折行（单元格 30px）→ 暂停弹框空原因被拦 → 双标签并存（启用 + 暂停发货）→ tooltip 带原因与日期 → 落库 `true|欠款催收中，暂停发货` → 销售订单页下拉标注 + `.admission-warn` 提示 → 恢复后标签消失、落库 `false|NULL|NULL|NULL` → 停用后只剩「启用」→ 启用复原 → 编辑弹窗整行回填提交后准入列不被带改。**反证**：临时去掉 `block-label` prop，脚本 5 通过 / 2 红（标签回落「暂停采购」），还原后 17/0。

**文档**：设计 §7 补完整实测（17 例判据表 / 三条反向 / 真机九组 / e2e 17 断言 + 反证 + 两处踩点）；`AGENTS.md` 追加坑 254（主数据无详情端点 → 405 被报 10005）、255（共用组件业务词要参数化）、256（验收造数走业务反向路径收口），§7 换成 M139 交付段；`.gitignore` 加 `e2e/m139/`。

## M140 销售毛利分析：四维度已实现毛利（无迁移，2027-01-01）

**为什么做**：`sales_delivery_item` 一行上并排放着收入 `amount` 与成本 `cost_amount`（V53 起 M44 回写），但全仓唯一读取点是 `SalesReturnService.resolveItemCost`——系统从没把两者相减。`report` 模块 9 张报表里没有一张回答「这单 / 这个客户 / 这个物料 / 这个业务员赚了多少」；采购侧有 `/reports/purchase-price`，销售侧没有对称物。

**口径**
- D1 基底只算**已审核出库行**（收入确认点 = 出库审核 `贷 6001 / 借 6401`）；订单行是承诺价，未发货没有收入
- D2 成本三段取值：`cost_amount` 有值直接用 → NULL 按同单据同物料 `SALE_OUT` 流水兜底 → 仍查不到保持 NULL
- D3 退货按原出库行**对称冲减**（数量/金额/成本取负），维度跟原出库单走（客户、业务员、价格来源）
- D4 归期按 `delivery_date` / `return_date`，不按 `created_time`
- D5 业务员取 `fin_receivable.salesman_id`（M84 D4「报表唯一口径」），NULL = 未分派单列，不回填
- D6 成本缺失**单列不伪装**：`costMissingLines` / `costMissingRevenue` + 页面黄条；静默按 0 会算出 100% 毛利
- D7 分母 ≤ 0 → `grossMarginRate = null`，页面显示 `—`
- D8 不含期末成本调整，页面固定说明，**不与利润表做对账**（不硬凑差额）
- D9 权限复用 `report:analysis`，但菜单必须 `router/index.ts` + `views/layout/Index.vue` 两处同改
- D10 不做导出 / 订单预期毛利 / 图表 / 负毛利告警
- D11 **合计跟筛选**（`keyword` 在累加前生效），与坑 41 的存货估值刻意相反——本表不与总账对账
- D12 行数上限 `MAX_LINES=50000`，超限给 `truncated=true` + 空 rows，宁可不给结论也不给半份数据

**后端（`yichen-erp-report`，无迁移）**：`SalesGrossMarginLine` / `Row` / `Response` 三个 DTO + `SalesGrossMarginMapper`（`outboundLines` 含 COALESCE 兜底子查询、`returnLines` 取负，**两条 `@Select` 不 UNION**——驱动表不同，UNION 里拦截器容易只补到第一张表的租户条件）+ `SalesGrossMarginService`（日期 cap 今天、维度白名单硬校验、行数上限、聚合、比率 null、`nameOf` 显式判空）+ `SalesGrossMarginController`（`GET /reports/sales-gross-margin`，`@PreAuthorize("hasAuthority('report:analysis')")`）。客户/物料/业务员名一律 SQL 里 join（`report` 不依赖 sales、system 模块）。

**测试**：`SalesGrossMarginTest` **18 例全绿**（63.5s，Testcontainers `postgres:18-alpine`）。三条反向验证实测变红后恢复：去掉 `status='APPROVED'` 过滤 → 2 红（草稿出库 0→1、草稿退货 400→320）；退货成本改成 `0 AS cost` → 1 红（480→600）；缺成本分支不计数 → 1 红（1→0）。**反向验证要的是断言失败不是异常**：第一版写成 `if (false)` 得到 NPE，换成等价写法才有干净的 failure。

**前端（`yichen-erp-ui`）**：`api/report.ts` 加 `salesGrossMargin()`；新建 `views/report/SalesGrossMargin.vue`（不可关闭口径说明条 + 4 汇总卡（缺成本转黄）+ truncated 红条 / 缺成本黄条 / 未分派提示 + 8 列明细表（定宽合计 934px，表体约 1125px）+ 毛利率 null 显示「—」+ 负毛利标红 + `quick()` 显式把区间传给 `load(next)` 避开坑 68）；`router/index.ts` 与 `views/layout/Index.vue` 两处加菜单（`icon: TrendCharts`、`group: 'overview'`，不新增权限码）。`vue-tsc --noEmit` 0 错。

**真机验收（18080，Flyway 仍 v105）**：同区间（2026-10-03 ~ 2027-01-01）接口与手写 SQL 逐客户完全一致——CUS-AN 4 行 960/200.6523、CUS-E2E 17 行 2558/962、CUS-INV 4 行 200/84、CUS-RL 1 行 160/2000（毛利 −1840）、CUST-001 8 行 282/162.7213，合计 **34 行 280 件 4160 / 3409.3736 / 750.6264 / 18.04%**；MATERIAL 7 行、SALESMAN 3 行（未分派 28 行 4008 元）、PRICE_SOURCE 2 行三项合计均对齐。

**真机抓到的缺陷（本里程碑唯一）**：点「按价格来源」返回 `10005`，日志 `NullPointerException: Cannot invoke "Object.hashCode()" because "pk" is null`——`Map.of(...)` 的 `get(null)` 会抛 NPE（不可变 Map 不接受 null 键），而 31 行历史出库行的 `price_source` 正是 NULL（V102 之前没这列）。修 `nameOf` 显式判空 → 「未记录」，补测试 `nullPriceSourceGroupedAsUnrecorded` 后才复跑。**教训：维度枚举必须逐个在真机上点一遍，测试造数全带值就抓不到。**

**合计口径的就地修正**：初版按坑 41 写成「合计全量」，真机 `?keyword=E2E` 返回 1 行 2558 而合计 4160，用户看到会先怀疑系统坏了。按坑 64 改为合计跟筛选（`kw` 在累加前生效），`scannedLines` 仍取全量；页面表尾文案同步改。测试 `keywordFiltersRowsAndTotals` 锁死（1500/600/900/60%）。

**缺成本与 0 元的真机验证（造数，验完即删）**：当期真实数据缺成本恰为 0，判据 6 未被覆盖 → 直插一组「未进账」数据（不审核、无流水、无凭证）：`cost_amount IS NULL` 且无 `SALE_OUT` 流水的行 → `costMissingLines=1` / `costMissingRevenue=1000`、该行毛利 100%；0 元行 → `zeroRevenueLines=1` 且 `grossMarginRate=null`。验完 DELETE 四张表，复核残留 0（单据/行/流水/凭证），接口回到基线。

**浏览器回归 `e2e/m140-sales-gross-margin.mjs` 30 通过 / 0 失败**：侧栏入口（坑 49）→ 口径说明不可关 → 4 汇总卡逐项等于接口 → 8 列表头 → 末列「缺成本」未被挤出（表 1531 / 末列右缘 1195）→ 负毛利标红（与正行颜色比对，不写死 rgb）→ 物料 7 行首行 SN-TEST-01 → **价格来源 0 错误且出现「未记录」**（真机 NPE 回归点）→ 业务员含「未分派」+ 提示条 → 关键字 E2E 后 1 行且合计 2558（≠ 全量 4160）→ 重置 → 无 pageerror / 无 code≠0。**反证**：注释掉 `Index.vue` 的「销售毛利」菜单项 → 29/1（侧栏入口红），恢复后 30/0。

**顺带修的可读性**：业务员未分派行首列原来只有一个「—」，分不清「没人」还是「没数据」→ `nameOf` 返回「未分派」，测试与 e2e 各加一条断言。

**文档**：设计 §4.2 按实现重写（DTO 三件、两条不 UNION 的理由、模块依赖边界）+ §7 补完整实测（7.1 测试 / 7.2 反向 / 7.3 真机四维度 / 7.4 NPE 缺陷 / 7.5 合计口径修正 / 7.6 缺成本造数 / 7.7 e2e 与反证）；`AGENTS.md` 追加坑 257（`Map.of` 的 `get(null)` 抛 NPE）与 258（报表合计跟不跟筛选），§7 换成 M140 交付段；`.gitignore` 加 `e2e/m140/`。

## M141 销售履约分析：客户要求日达成 + 三维度（无迁移，2027-01-01）

**为什么做**：M29 早有「承诺达成率」（`GET /api/v1/sales/promises/attainment` + `PromiseBoard.vue` + `SalesPromiseAttainmentTest` 14 例），但它只筛 `isNotNull(promised_date)`——真机 `sales_order_item` 75 行里**只有 10 行有承诺日（13%）**，另外 65 行客户真金白银下的单在系统里没有任何履约评价；`delivery_date`（客户要求日，75/75 全有值）一直躺在表里没人用；而且没有维度，答不了「哪个客户 / 物料 / 业务员老迟到」。按坑 62 的判据（口径不完整就地改对，不新建第二张表并存），M141 **就地扩展这张看板**。

**口径（D1~D10）**
- D1 一个入口两基准：`basis=REQUEST`（客户要求日，默认在页面）/ `COMMIT`（我方承诺日，默认在接口）。接口不带 `basis` 仍按 COMMIT —— 既有 14 例测试与订单页「承诺状态」筛选一行不改；页面显式传 REQUEST（覆盖率 100%，客户实际感受到的口径）
- D2 判定沿用 M29「**最后一批**出库日」不改：销售承诺的语义是「哪天能交完」，与 M137 供应商侧「首批」刻意相反，两边各有理由，本轮不动
- D3 分母 = 有基准日 + 已交完 + 能查到 APPROVED 出库日；分母 0 → `attainmentRate = null`（页面 `—`）
- D4 未填基准日单列 `missingBasisLines` / `missingBasisAmount`，**不进分母**，把「承诺没留痕」摆到台面上
- D5 三维度 `CUSTOMER / MATERIAL / SALESMAN`；业务员取 `sales_order.salesman_id`（订单头签单人），**与 M140 取 `fin_receivable.salesman_id` 刻意相反**：履约发生在订单阶段，一分未发的逾期行根本没有应收，用应收会把该追责的人全变成「未指派」（真机 37 行）
- D6 关键字匹配订单号 / 客户 code+name / 物料 code+name，先过滤再累加
- D7 维度行按 `lines` 降序
- D8 `CLOSED` 未发完的行单列 `closedUnfinishedLines`，既不进分母也不进逾期清单（否则永远清不掉）
- D9 合计跟筛选（坑 64 / 258）：本表不与外部账对账
- D10 不做评分、不做退货率、不加权限码与菜单（页面 `/sales/promises` 与侧栏入口 M29 既有）

**后端（`yichen-erp-sales`，无迁移）**：`SalesPromiseReportService` 加 `attainment(from,to,basis,dimension,keyword)` 三参重载（旧 `attainment(from,to)` 保留并委托）+ `lines(...)` 的 `basis` 重载；常量 `BASIS_REQUEST/BASIS_COMMIT/DIM_*/NULL_KEY/STATUS_CLOSED`；`basisColumn` 拼选行条件、`normalizeBasis`/`normalizeDimension` 白名单硬校验、`filterRows`、`aggregate`、`dimensionId`、`fillDimensionNames`（客户/物料/业务员一次批量回填）、`countClosedUnfinished`、`nullSafe`；`PromiseRow` record 增 `basisDate` 字段（坑 259）；`toRows` 加 basis 参数；新建 `PromiseBasisRow` DTO；`PromiseAttainmentView` 加 `basis/dimension/rows/missingBasisLines/missingBasisAmount/closedUnfinishedLines`；业务员名走 `ObjectProvider<UserDisplayPort>` + `orderedStream().findFirst()`（坑 53，不用 `getIfAvailable()`）。Controller 两个端点加 `basis`/`dimension`/`keyword`。

**测试**：新建 `SalesFulfillmentTest` **16 例全绿**（双基准各自的分母/按期/晚交天数、未填基准日单列且草稿不算、三维度之和等于总览、CLOSED 未发完单列、退货不回减已交量、关键字收窄、分母 0 返 null 等）；回归 `SalesPromiseAttainmentTest` 14 例 + `SalesPromiseWriteTest` 13 例全绿（向后兼容成立）。三条反向验证实测变红后恢复：把 `basisColumn` 与 `basisDate` 都恒取 `promised_date` → 4 失败 + 1 错误；`filterRows` 失效 → `keywordNarrowsTotals` 红（1 vs 2）；页面 `basis` 初值改 COMMIT → e2e 11/5。

**前端（`yichen-erp-ui`）**：`api/sales.ts` 加 `PromiseBasisRow` 与参数扩展；`PromiseBoard.vue` 顶部加基准 radio（默认客户要求日）+ 维度 `el-select`（总览/客户/物料/业务员）+ `.basis-hint` 口径提示，指标卡 label 随基准变（「履约行数」/「承诺行数」），维度表 8 列（定宽合计 630 + 弹性 200，未超表体 1125），新增「未填承诺日」「随关闭终止」两条 alert，清单文案「承诺逾期未发/承诺临期」改「逾期未交/临期」，剩余天数走 `basisDateOf(row)`，导出文件名带基准。`vue-tsc --noEmit` 0 错。

**真机验收（18080，Flyway 仍 v105，区间 2026-12-01 ~ 2027-01-01）**：两基准与手写 SQL 逐项一致 —— REQUEST **38 行 / 27 已结案 / 26 按期 / 1 晚交（均 3 天）/ 96.30% / 逾期未交 11 / 缺基准日 0 / 随关闭终止 1**；COMMIT **8 行 / 2 已结案 / 1 按期 / 1 晚交 / 50.00% / 逾期未交 6 / 缺基准日 28 行 2000.38 万 / 随关闭终止 0**。三维度（CUSTOMER 5 行、MATERIAL 10 行、SALESMAN 2 行：未指派 37 + 李四 1）的「行数 / 已结案 / 按期 / 逾期未交」四项之和均等于总览。

**真机抓到的两个缺陷（本里程碑主要价值）**
1. **未填基准日统计漏了「只算 APPROVED」**：首版只写三条件，真机跑出 52 行 / 20,012,475.001，而 SQL 按 APPROVED 口径只有 28 行——多出的 24 行全是未提交草稿。查出后走一次 `approvedOrders(...)` 过滤，金额修正为 20,003,838.0；测试补「同条件草稿行」并把缺口仍断言为 1（坑 260）。
2. **基准日在「选行」与「判定」两处各取一次**：反向验证只改 `basisDate` 恒取承诺日就触发 `NullPointerException: temporal`。修法是 `PromiseRow` 携带 `basisDate`，在 `toRows` 算一次、主循环与聚合都用它，并对 null 显式 `continue`（计入 `noDeliveryDateLines`，坑 259）。

**浏览器回归 `e2e/m141-sales-fulfillment.mjs` 16 通过 / 0 失败**：侧栏入口 → 两基准指标卡逐项等于接口 → 页面默认「客户要求日」 → 三维度切换后行数与接口一致 → 两条 alert 文案 → 逾期清单剩余天数按基准日算 → 导出文件名带基准 → 无 pageerror / 无 code≠0。首跑 8/7，修两处后 16/0：① 脚本写死区间 `2026-12-01~2027-01-01` 打接口，而页面默认区间是「今天−23 ~ 今天+7」（页面 33 vs 接口 38）→ 改为**先从页面两个日期 input 读实际区间**；② 维度断言时基准还停在上一步的「承诺日」（页面 3 行 vs REQUEST 5 行）→ 先切回客户要求日。**反证**：把页面 `basis` 初值改 COMMIT → 11/5，恢复后 16/0。

**文档**：`docs/sales-fulfillment-design.md`（§1 现状证据 75/75 vs 10/75、§2 对标 APICS/SCOR + SAP SD + Oracle OM + 用友金蝶、§3 D1~D10、§4 影响面、§5 判据 12 条、§6 反向验证计划、§7 实测七小节、§8 与 M29 的关系；D5 已按实现修正——维度行去掉 missingBasis 列、注明 `customer_id` NOT NULL 故 `__NULL__` 属防御）；`AGENTS.md` 追加坑 259（同一语义只算一次随行携带）、260（未填字段统计必须与分母同口径），§7 换成 M141 交付段；`.gitignore` 加 `e2e/m141/`。

## M142 应收坏账准备：账龄法计提 + 资负表备抵列示（V106，2027-01-01）

**为什么做**：整块能力缺失。勘察真机发现三处空白：① `fin_account` 里 12 开头科目只有 `1221 其他应收款`，**`1231 坏账准备`根本不存在**；② 资负表「应收账款」行只定义 `List.of("1122")`，是总额列示、不体现可收回金额；③ `fin_voucher` 里 `biz_type ILIKE '%IMPAIR%'` 只有 2 张且全是 M73 存货跌价，关账清单 12 项里 `IMPAIRMENT_NOT_PROVISIONED` 也只管存货。中小企业年底要做应收坏账估计，此前只能手工录凭证，且账龄一滚动就对不上。真机账龄数据现成：21 张未结应收 2570 元（0~30 `18/2418`、31~60 `3/152`）。

**口径（D1~D14，设计见 `docs/bad-debt-provision-design.md`）**
- D1 四档 `0-30/31-60/61-90/90+` **直接调 `AgingService`**，不自己写 SQL（坑 62）；档位边界含上界，30 落 0~30、31 落 31~60
- D2 计提基础 = 未结金额 `outstanding`（不是开票金额）
- D3 目标准备 = Σ(档金额 × 档比例)，默认 `1%/5%/20%/50%`；**常量不建配置表**，页面可改并随单快照落库
- D4 **按目标余额与 1231 现有余额的差额**补提/冲回（不按本期新增），`±0.005` 不出凭证
- D5 凭证两行、金额取 abs（坑 35：每条分录必须有且仅有一个正数金额）；D6 冲回/红冲换 `bizType`（坑 206）
- D7 凭证日期 = 期末 `asOf`，期间必须未关账；**未来基准日在入口直接拒 10001**（不 cap，cap 会悄悄改落账日期）
- D8 单据落四档金额 + 四档比例快照（账龄会滚，历史单据必须是当时的数）；D9 同期间一张有效单靠部分唯一索引（坑 25）
- D10 资负表「应收账款」行改 `List.of("1122","1231")`：备抵贷方在 `subjectBalance` 里是负数，直接相加即净额（与 1471/1602 同款，不写特判）
- D11 关账检查 `BAD_DEBT_NOT_PROVISIONED`（WARN，order 88），**判据用「余额 vs 目标」而不是「有没有单据」**，容差 0.01（坑 42）
- D12 间接法不新增 `cash_flow_category` 映射（1231 是备抵，不进经营活动调节）；D13 一期不做坏账核销；D14 权限 `fin:baddebts` / `fin:baddebts:post`，菜单三处同改（坑 49）

**后端（`yichen-erp-finance` + `common` + 迁移 V106）**：新建 `FinBadDebtProvision` 实体（8 个金额/比例字段带 `@TableField` 列名注解，坑 261）+ `FinBadDebtProvisionMapper.selectMaxDocNoIncludeDeleted`（坑 17）+ `BadDebtBucketRow` / `BadDebtPreviewView` / `BadDebtDocView` 三个 DTO + `BadDebtProvisionService`（`preview/generate/reverse/list/detail`，另开 `targetAmountAt` / `provisionBalanceAt` / `outstandingAt` / `findActive` 供关账检查复用）+ `BadDebtNotProvisionedCheck` + `BadDebtProvisionController`（五端点，前缀 `BP`）。`VoucherBizType` 加 `BAD_DEBT_PROVISION` / `BAD_DEBT_PROVISION_REVERSAL`（都不进 `CARRIER_BIZ_TYPES`，作废走单据自己的 `reverse()`）；`BalanceSheetService` 应收账款行加 1231；`PeriodCloseCheck` 加常量与 `ALL_CODES`（现 13 项）。V106 建表 + `1231` 科目种子（动态取号）+ 两个权限 + 角色 1 授权 + 两个唯一索引，菜单挂 `fin:manage` 下 sort_no 68。

**测试**：新建 `BadDebtProvisionTest` **18 例全绿**（四档取数、含上界分档、补提、只补差额、冲回、差 0.004 不出凭证、同期第二张拒、关账拒、作废红冲+可重提、重复作废、未来基准日拒、比例越界、无应收无准备、应收全收回冲回全部、资负表净额、比例快照、关账清单、**T18 当期关账检查必须算出结论**）；`ChartOfAccountsTest` 科目数 52→53、资产 20→21（坑 74）。关账/账龄/报表相关 **18 类 238 例全绿**。

**前端（`yichen-erp-ui`）**：`api/finance.ts` 加 `BadDebtBucket/Rates/Preview/Doc` 四类型与 5 个方法；新建 `views/finance/BadDebt.vue`（基准日 + 四档表格可改比例 + 4 个指标卡 + blockers/notes 两条 alert + 历史表 + 抽屉快照）；`router/index.ts` 与 `views/layout/Index.vue` 两处加菜单。`vue-tsc --noEmit` 0 错。

**真机验收（18080，Flyway v105→v106）**：预演 `2026-12-31` = 未结 `2570.00`、目标 `2418×1% + 152×5% = 31.78`、1231 余额 0、差额 +31.78 → `PROVISION`；生成 `BP20270101-002` → 凭证 `PZ20270101-016` 借 `6702` 31.78 / 贷 `1231` 31.78；资负表应收账款 `10238.22 = 10270.00 − 31.78` 且 `balanced=true`；作废 `BP20270101-001` 红冲 `PZ20270101-015`（借 1231 / 贷 6702）后 1231 净额归 0、预演回到 `generatable=true`，重提恢复 −31.78；关账清单 `2026-12` 该项 passed、`2027-01` 该项能算出「应提 151.30 / 实际 31.78 / 差 −119.52」（账龄右移自洽）。

**真机抓到的缺陷（本里程碑主要价值）**
1. **入口规则被关账检查复用 → 当期关账全部 `UnexpectedRollback`**：首版把「基准日不能晚于今天」写进 `compute()`，而关账检查复用 `targetAmountAt`，期末日必然晚于今天，于是该项永远 `failed + error`；异常被清单捕获后事务被标 `rollback-only`，`SettlementReversalTest` / `BillReceivableTest` / `BillPayableTest` / `ProductionVoucherTest` / `SettlementVoucherTest` 集体报 `Transaction rolled back because it has been marked as rollback-only`。修法：`compute(asOf,rates,checkFuture)` + `AgingService.summary(...,checkFuture)` 双重重载（入口 true、检查 false），T18 锁死。**这是坑 70 的第二次复现**。
2. **新增一条 WARN 会连带所有「造了未结应收又关账」的既有用例**：修完后 `BillReceivableTest` / `SettlementVoucherTest` 按设计变成「WARN 需放行」，显式传 `force=true + 原因` 并写明理由；另三例应收已结清自然通过。
3. **前端比例回显取错对象**：`BadDebtDocView` 的比例在 `rows` 里、实体顶层没有 `rate*`，首版读 `doc.rate0To30` 得到 `undefined→0`，表现「切基准日后目标准备变 0」。改读 `doc.rows`（同族坑 58）。

**浏览器回归 `e2e/m142-bad-debt.mjs` 29 通过 / 0 失败**：侧栏入口 → 页面进入 → 基准日默认上月末且真正传给接口 → 四档都保留行且档位名来自后端 → 有有效单时指标卡等于**单据快照**、比例输入锁定、页面说明「要重提请先作废」 → 切到无单据基准日后比例可改且目标准备 = 接口 `39.38`（第二档 152×10%=15.20 同步变化）→ 历史表两行（已计提 + 已作废）→ 抽屉四档快照 → **反证：未来基准日必须 10001** → 无 pageerror / 无 code≠0。首跑 19/4，四处失败全部是页面/断言口径问题（指标卡在有单据时应比单据、比例输入该锁定、改比例在锁定时无效、`rows` 取比例），修复后 29/0。

**文档**：`docs/bad-debt-provision-design.md`（§9 实测三小节：数据链路表、三处偏差、页面守卫行为）；`AGENTS.md` 追加坑 261/262 并把 §7 换成 M142 段；`.gitignore` 加 `e2e/m142/`。

## M143 资金计划：未来现金头寸预测（V107，2027-01-01）

**为什么做**：所有「未来要收/要付」的数据都在库里，但没有一处按时间轴摆在一起——`CashFlow.vue` 回答的是「过去这个期间的钱怎么流动」，未来头寸一张没有（全仓 `grep -i "forecast|资金计划|资金预测"` 零命中）。真机证据：现金合计 `2893.10`，而 `2027-01-20` 有单张应付 **60000**、未来 30 天应收才 1908——**不看这张表没人知道 1 月 20 日要筹 5.7 万**。债务侧还分散在 `fin_payable` / `fin_bill_payable` / `fin_prepayment` 三处，各算各的。

**口径（D1~D12，设计见 `docs/cash-forecast-design.md`）**
- D1 起点余额走总账：`fin_account.is_cash = true` 的科目经 `FinanceService.subjectBalance(asOf)` 汇总（真机 1001 −80 + 1002 2973.10 = **2893.10**）；不用银行对账单（只覆盖已导入期间）
- D2 **七个桶 + 一个单列**：`OVERDUE / 0-7 / 8-14 / 15-30 / 31-60 / 61-90 / 90+`，外加 `NO_DUE` 单列不并入；前 30 天拆两周粒度（§8 拍板结论），桶边界含上界
- D3/D5 应收应付只认 `status IN ('OPEN','PARTIAL')`，金额 `amount − settled_amount`（已结清的钱本来就在起点余额里，再算一次就是双算）
- D4 应收票据只认 `RECEIVED`（`COLLECTED`/`DISCOUNTED`/`ENDORSED` 钱已到账或已转成付款）；D6 应付票据只认 `ISSUED`，**`DISHONORED` 必须排除**——拒付票据已通过 `dishonor_payable_id` 生成了新的应付行，票据侧再算一次同一笔钱出现两遍
- D7 已预付未核销（真机 2 笔 176.00）只进 `notes`/`prepaidOpen`，**不进流出**（钱已经付出去，再算就是虚增）；D8 只覆盖已成立的债权债务，工资/房租/税金不进（猜出来的支出会让整张表失去可信度）
- D9 逾期默认计入累计 + `includeOverdue` 开关（逾期 ≠ 收不回；与账龄表口径一致，避免两个页面两个数）；**不做回收率加权**（样本不够、数字无法解释）
- D10 `position[i] = opening + Σ net[0..i]`（**累计必须加起点**），`position < 0` 的桶进 `gaps[]`（含桶名、缺口、最早到期日）；D11 不建快照表（建了就要跟随结算/票据动作重算），迁移只加权限 + 菜单；D12 `fin:cashforecast` 单权限（页面只读，无 `:post`）

**后端（`yichen-erp-finance` + 迁移 V107）**：新建 `CashForecastBucket` / `CashForecastItem` / `CashForecastView`（内含 `CashAccountRow`、`CashGap`）三个 DTO + `CashForecastService`（`forecast(asOf,includeOverdue,days)` / `static bucketOf(dueDate,asOf)` / `requireNotBeforeBooks`，客户供应商名走 `ObjectProvider<PartnerDirectory>` + `orderedStream()` 择一，坑 53）+ `CashForecastController`（单端点 `GET /api/v1/finance/cash-forecast`，`days` 默认 90、上限 3650，明细上限 2000 笔）。`V107` 只插一条 MENU 权限（`fin:cashforecast`，挂 `fin:manage`，sort_no 70）并授权角色 1，动态取号（坑 48/56），无建表。

**测试**：`CashForecastTest` **16 例全绿**（分档边界 0/7/8/14/15/30/31/60/61/90/91/昨天、起点只含 `is_cash`、`amount − settled`、`SETTLED` 排除、票据状态白名单两侧、拒付不双算、`NO_DUE` 单列不累计、累计含起点与缺口、`includeOverdue=false` 桶仍列金额但不进累计、预付只提示、`days` 只截明细不动汇总、早于账套 10001、零未结不计、汇总自洽 `positionEnd = opening + Σ 计入桶净额`、方向与名称回填）。受影响回归 **19 类 264 例全绿**（坏账/账龄/票据/结算/期初/关账/资负表/付款批）。

**前端（`yichen-erp-ui`）**：`api/finance.ts` 加 5 个类型 + `forecastCash`；新建 `views/finance/CashForecast.vue`（基准日默认今天 + 含逾期开关 + 明细范围选择 + 4 张指标卡 + 缺口红条 + 8 行桶表 + 起点余额构成 + 口径提示 + 逐笔明细可按类型/关键字筛）；`router/index.ts` 与 `views/layout/Index.vue` 两处加菜单（坑 49 三处同改）。`vue-tsc --noEmit` 0 错。

**真机验收（18080，Flyway v106→v107）**：起点 `2893.10`；逐桶与独立 SQL 重算**逐项相等**——逾期 `662/300 → 累计 3255.10`、0~7 `150/105 → 3300.10`、8~14 `610/1329.5 → 2580.60`、15~30 `1148/60160 → −56431.40`（1/20 那笔 60000 就在这一桶）、31~60 `100/208 → −56539.40`、61~90 `0/442.4 → −56981.80`、90+ 全 0、`NO_DUE` 30 不计入；汇总流入 2670、流出 62544.9、**期末 −56981.80**，`gaps[]` 4 条。`includeOverdue=false` → 期末 −57343.80 且逾期行显示「不计入」；`days=7` → 明细 54→12 笔、`truncated=true`、**汇总一个数都没变**；`asOf=2026-01-01` → `10001 预测基准日不能早于账套最早业务日期 2026-09-01`。

**抓到的问题（本里程碑主要价值）**
1. **两层冗余保护叠在一起时，反掉一层不会红**：原计划的反向验证 R3 是「去掉 `status IN ('OPEN','PARTIAL')` → `settledReceivableExcluded` 红」，实测**不红**——因为「未结金额 > 0 才计」这第二层把 `SETTLED` 行（`amount − settled = 0`）挡住了。改成针对「零金额保护」才红（`zeroOpenRowIgnored`）。**反向验证必须打真正生效的那一层，否则会得到一条永远绿的假验证。**
2. **恢复源码后没重装模块 → 批量回归假红**：恢复 `CashForecastService` 后直接跑批量，`admin` 测试用的还是本地仓库里那个故意改坏的 jar，`zeroOpenRowIgnored` 单跑绿、批量红，看起来像坑 50 的并发污染。重新 `mvn install -pl yichen-erp-finance` 后 16/16 全绿。
3. **`reload()` 只有 `try/finally` 没有 `catch` → 早于账套的基准日把页面打出 unhandledrejection**：e2e 只报一条 `pageerror: Object`（坑 242 的同款形态）。修法是显式 `catch` 并注明「提示由 `request.ts` 拦截器统一给，页面不再弹第二遍」。

**浏览器回归 `e2e/m143-cash-forecast.mjs` 28 通过 / 0 失败**：侧栏入口 → 页面进入 → 基准日默认今天**且真的传给接口**（坑 68）→ 桶表 8 行且桶名来自后端 → 首行流入流出与接口一致 → 末行「无到期日/不计入」→ 4 张卡片与接口一致 → 缺口红条点名桶与最早到期日 → 关「含逾期」后卡片跟着变且逾期行显示「不计入」→ 明细范围切 30 天只少明细、汇总不动 → 类型筛选只剩「未结应付」→ **反证：早于账套的基准日 10001 且页面弹原因** → 无 pageerror / 除反证外无 code≠0。

**文档**：`docs/cash-forecast-design.md`（状态改「已交付」、D2 改七档、D7 数字更正、§4 测试实测数、§6 反向验证改成实测表并记两条教训、§8 四项拍板结论、新增 §9 真机逐桶对账与三处偏差说明）；`AGENTS.md` 追加坑 263/264 并把 §7 换成 M143 段；`.gitignore` 加 `e2e/m143/`。

## M144 增值税一期：采购进项税 + 价税分离（2026-12-31 ~ 2027-01-01，V108）

**选题依据（真机证据）**：先按上轮建议方向（应付到期提醒）勘察，发现 M101 付款批已用 `due_date`、M50 账龄表能筛逾期 → 无空白。系统性缺口扫描（`grep budget/exchange/currency/uom/tax`）确认：预算 0 文件、外币/币种/汇率 0、计量单位换算 0、税率仅 2 处无关命中。真机列核查：`base_material` 只有单 `unit`（无 `tax_rate`）、全库无 `tax_rate` / `tax_amount`、`2221 应交税费` 凭证**借方 0 条 / 贷方 0 条**、采购入库行合计 **64195.30**（35 行）与 `1405` 余额 **72940.1788** 都是**含税**口径、应付/应收/发票金额同源。三份既有设计文档（`invoice-verification-design.md:29`、`purchase-quotation-design.md:203`、`expense-claim-design.md:127`）都把这块划出去过。据此定 M144 = 采购进项税一期。

**口径（D1~D14，设计见 `docs/vat-input-tax-design.md`）**
- D1 既有数据是价税合计口径，**历史不重算**（零数据迁移，读取侧兜底：税 0 / 净额=合计）
- D2 税率承载点 = `base_material.tax_rate`（`DECIMAL(6,4)`）→ **订单行快照** → 入库行**继承订单行**（不重新取物料当前值）→ 退货行继承来源入库行；供应商级不做
- D3 `amount` 语义不变（仍含税），新增 `net_amount` / `tax_amount`；D4 **价内拆分** `net = round(amount/(1+rate),4)`、`tax = amount − net`
- D5 入库凭证三行 `借 1405 净额 / 借 2221-01 进项税 / 贷 2202 合计`（税率 0 只两行）；D6 新增 `2221-01` / `2221-02` 明细科目（`2221` 保留父级不记账）
- D7 `fin_payable.amount` 仍含税、另加 net/tax 两列，结算 / 账龄 / 资金计划一行不改；D8 发票模块不动
- D9 成本口径**从本期起为净额**（新旧批次差 13%，只做口径说明不重算）；D10 新增关账检查 `TAX_SPLIT_INCONSISTENT`（WARN）
- D11 不新增页面 / 权限码；D12 统一 `TaxSplit` 工具；D13 退货与委外同批走 `TaxSplit`、MES 侧不动（实现期补：**委外加工费税率取成品物料税率**，组件成本不涉税）；D14 一期只做价内拆分（价外留 M145 与销售侧一起）

**后端**：迁移 `V108__vat_input_tax.sql`（`base_material.tax_rate`；`purchase_order_item` / `purchase_receive_item` / `purchase_return_item` / `pur_subcontract_receipt_item` 各加三列；`fin_payable` 加 net/tax；两个子科目种子**两条独立 INSERT 各自 `MAX(id)+1`**，坑 48/56）。勘察中确认 `pur_subcontract_return_item` 是**委外退料（我方组件退回）不涉税**，已从迁移里删掉那三列。新建 `common/util/TaxSplit`（`of` 价内拆分 scale 4 HALF_UP、`ofRow` 历史兜底、`rateOf`）。实体加字段 8 处（含 `ArapCreateRequest` 两个可选参）。`PurchaseOrderService.saveItems` 税率快照（请求优先 → 物料默认 → 0）+ 0~1 越界校验；`PurchaseReceiveService` 继承订单行税率、价内拆分落库、凭证三行、**新增 `netUnitPrice`**（库存按净单价入账，否则 1405 与凭证差一个税点）；`PurchaseReturnService` 继承来源入库行税率、凭证三行反向、`returnNetUnitPrice` 减库存；`SubcontractService` 在算 `unitCost` **之前**拆分、凭证四行、`taxRateOf(materialId)` 读成品税率。报表：`BalanceSheetService:87` 应交税费行改 `List.of("2221","2221-01","2221-02")`、`CashFlowIndirectService` 的 `AP_CODES` 同步并入。关账检查两个模块各一个实现（finance 查 `fin_payable`、purchase 查 `purchase_receive_item`），同 code 合并展示、WARN、容差 0.01。

**测试**：`PurchaseTaxTest` **14 例全绿**（价内不变式与尾差 99.99@13% → 11.5033、历史行兜底、订单快照物料税率、显式税率优先与越界 10001、物料改税率不动既有行、凭证三行与应付净税、库存净单价 10.00、零税率两行、退货按入库税率冲回、退货结存单价不漂、**退货同步回减应付净税**、资负表含子科目且负债行按「贷−借」显示 **−130**、篡改一行关账变红、历史行不误报）。既有回归 **6 批约 378 例全绿**。顺带修掉 `InvoicePriceDiffTest` 的 `TODAY` 硬编码（`2026-12-20` vs `LocalDate.now()` → 跨月作废守卫必红，与 M144 无关）。

**反向验证（5 条，全部实测变红后恢复并重装模块，坑 263）**
- R1 `TaxSplit.of` 写成价外（`tax = amount × rate`）→ `taxSplitKeepsGrossInvariant` 红
- R4 去掉 2221-01 税行、1405 借写含税 → `receiveVoucherSplitsTax` 红（第一版只改借方导致借贷不平被 `FinanceService.post` 拒，改成「去掉税行」才得到干净 Failure）
- R5 退货行税率硬改 6%（等价重取物料当前值）→ `returnReversesTaxAtReceiveRate` + `returnKeepsStockCostStable` 红
- R6 `TaxSplit.ofRow` 去掉兜底 → `legacyRowFallsBackToZeroTax` 红
- R7 去掉退货同步回减净税 → `returnSyncsPayableNetAndTax` 红（`净额同步冲到 700 ==> expected: <0> but was: <-1>`）

**真机验收（18080，Flyway v107→v108）**：`fin_account` 53→**55**、`2221-01` / `2221-02` 就位、`base_material.tax_rate` 有列。物料 `TAX-E2E-001` 13% → 采购订单 `PO20270101-001`（100 × 11.30，**不填税率**）→ 行 `taxRate 0.13 / net 1000 / tax 130`（物料默认快照生效）→ 入库 `RK20270101-001` → 凭证 `PZ20270101-017` 三行 `1405 借 1000 / 2221-01 借 130 / 2202 贷 1130`、应付 `amount 1130 / net 1000 / tax 130`、库存 `100 @ 10.00`（净单价）、资负表应交税费 **−130**（进项税借方余额按「贷−借」列示）、存货期末 74266.7336 / 年初 73266.7336（**+1000**）、资产 = 负债 + 权益、`unmapped` 空。退货 30 `PT20270101-001` → `PZ20270101-018` `2202 借 339 / 1405 贷 300 / 2221-01 贷 39`、库存 `70 @ 10.00`。历史 35 行入库明细 `tax_amount` 仍 NULL（**不重算**）、85 行订单明细与 27 行应付同。

**真机抓到的缺陷（本轮主要价值）**
1. **退货只冲含税金额、不同步净税 → 派生列与主列对不上**：关账检查报 `TAX_SPLIT_INCONSISTENT` 1 条、差额 **339.00**（`amount = 791` 而 `net + tax = 1130`）。修法 `reducePayable` 加净/税两个可选参，退货侧按入库单粒度汇总一起回减；真机复测第二张链路（`RK20270101-002` 退 30）自动得到 `791 / 700 / 91`，检查转 PASS。见坑 265。
2. **前端复刻后端算法时，默认值上的断言证明不了「算对了」**：e2e 首版只验 13% 时税额 130，写死 0.13 也能通过；补「改 6% → 税额 63.96」与「留空显示按物料」两步才真正锁住。见坑 266。

**前端（`yichen-erp-ui`）**：`views/base/Material.vue` 加「税率」列（0.13 → `13.0%`，空显示「未维护」）与「默认税率」表单字段；`views/purchase/PurchaseOrder.vue` 新建弹窗加**可编辑行税率**（留空=按物料、金额下方给「税 xxx」、合计条给「含税 · 其中税额」）、详情抽屉加「税额」列且单价下方给税率、金额下方给净额；`views/purchase/Receive.vue` 详情加「含税金额 / 其中税额 / 不含税金额」三项、明细单价与金额下方给税率与税额；`views/purchase/Return.vue` 详情加「冲回进项税 / 不含税金额」、可退行单价下方给税率；`api/base.ts` 与 `api/purchase.ts` 类型同步；`styles/theme.css` 加 `.doc-total__sub` / `.cell-sub` 全局小字。列宽按坑 59/38 重算（订单弹窗 880px、详情抽屉 820px 内不横滚）。`vue-tsc --noEmit` 0 错。

**浏览器回归 `e2e/m144-purchase-tax.mjs` 24 通过 / 0 失败**：物料列多「税率」且行显示 `13.0%` → 表单有「默认税率」→ 订单新建选物料后税率格 `13%` → 数量 100 × 单价 11.30 → 行金额 `¥1,130.00 税 130.00` → 合计条「其中税额 ¥ 130.00」→ **改 6% 后税额联动 63.96** → 清空显示「按物料」→ 订单详情单价下 13% / 金额下「净 1,000.00」/ 税额列 130.00 / 合计含税额 → 入库详情三项合计 → 退货详情「冲回进项税 39.00 / 不含税 300.00」→ 接口回读 `taxRate 0.13 / net 1000 / tax 130` → 无 pageerror / 无 code≠0。

**文档**：`docs/vat-input-tax-design.md`（状态改「已交付」、§9 真机实测与两处缺陷）；`AGENTS.md` 追加坑 265/266 并把 §7 换成 M144 段；`.gitignore` 加 `e2e/m144/`。

## M145 增值税二期：销售销项税 + 价税分离收口（2027-01-02，V109）

**选题依据（真机证据）**：M144 之后**成本侧已是净额、收入侧仍是含税**，毛利被系统性高估一个税点；`2221-02 应交增值税-销项税额` 凭证借钱 0 / 贷 0（M144 只建科目没写入点）；已审核销售出库 33 张 / 37 行金额合计 20,005,540.0000、退货 3 张合计 400.0000 全是含税。故 M145 = M144 的销售镜像，把收入拆成「不含税收入 + 销项税」，并把 M140 毛利的收入侧换成净额。

**口径（D1~D14，设计见 `docs/vat-output-tax-design.md`，用户以「继续」默认采纳四项推荐）**
- D1 历史不重算，读取侧按「税 0 / 净额=合计」兜底；D2 税率承载点沿用 `base_material.tax_rate`，**不新增客户级税率**，报价单不加列（转单走 `saveItems`）
- D3 `amount` 语义不变仍含税，三个销售行表与 `fin_receivable` 各加 `tax_rate` / `net_amount` / `tax_amount`；D4 价内拆分统一复用 M144 的 `TaxSplit`（`of` / `ofRow` 兜底）
- D5 出库凭证收入组三行 `借 1122 含税 / 贷 6001 净额 / 贷 2221-02 税额`（税率 0 两行）+ 成本组两行；D6 退货反向三行 `借 6001 净额 / 借 2221-02 税额 / 贷 1122 合计`，税率取来源出库行快照
- D7 应收仍含税、退货同步回减净税（`reduceReceivable` 7 参重载，M144 坑 265 的销售侧复现）；D9 M140 毛利收入改 `COALESCE(net_amount, amount, 0)`
- D10 两个关账检查（finance 查 `fin_receivable`、sales 查 `sales_delivery_item`）同 code 合并展示，WARN、容差 0.01；D11 不新增页面/权限码；D14 一期仍只做价内税

**测试**：`SalesOutputTaxTest` **16 例全绿**，覆盖 `TaxSplit` 复用与尾差（99.99@13%）、订单行快照、显式税率优先与 0~1 校验、出库行继承（物料事后改 6% 不影响）、出库凭证五行、应收含税 + 净税、零税率四行凭证、退货三行红冲 + 来源税率、退货应收 791/700/91 + 关账绿、物料改税率后退货仍 13%、毛利收入净额 + 历史行兜底、篡改应收税额后关账红、历史行不误报，另补两例兜底（`legacyDraftDeliveryFallsBackToZeroTax` / `legacyDeliveryReturnFallsBackToZeroTax`）。

**反向验证 R1~R7 全部实测变红后恢复并重装模块**：价外公式（R1）、收入组记含税致借贷不平（R2）、`|| true` 让零税率也出税行（R3）、`reduceReceivable` 传 null 不同步净税（R4）、退货税率写死 0.06（R5）、毛利取 `d.amount`（R6）、删 `ofRow` 兜底（R7）。R7 第一次打错层（打在走 `of` 的退货路径上仍绿），见坑 268。

**真机验收（18080，Flyway v108→v109）**：物料 `TAX-E2E-001` 13%（库存 140 @ 10）、客户 `CUS-E2E` → 订单 `SO20270102-001` 100×11.30 → 行 `0.1300/100/11.3000/1130/1000/130` → 出库 `SD20270102-001` 凭证 `PZ20270102-001` 五行（`1122 借 1130 / 6001 贷 1000 / 2221-02 贷 130 / 6401 借 1000 / 1405 贷 1000`）、应收 `1130/1000/130`、`2221-02` 余额 **−130**；退货 30 `XT20270102-001` 行 `0.13/30/339/300/39/成本300`、凭证五行（`1405 借 300 / 6401 贷 300 / 6001 借 300 / 2221-02 借 39 / 1122 贷 339`）、应收 `791/700/91`、`2221-02` 余额 **−91**；关账 `TAX_SPLIT_INCONSISTENT PASS`（14 项）、资负表 `balanced true / diff 0.0`（应交税费 −91）、毛利 `totalRevenue 700 / totalCost 700 / gross 0` 与 6001 净额一致。历史 6001 累计 4860 属含税口径，不作对比。

**过程事故**：R4 重跑时报 `could not extend file ... No space left on device`——Docker Desktop VM 盘 58.4G/56.1G 满（宿主盘还有 443G）。清 `label=org.testcontainers=true` 容器（2 个）+ `docker builder prune -f --keep-storage 6GB`（回收 15.34GB，Build Cache 曾 28.9GB）后恢复到 71% 可用。

**前端（`yichen-erp-ui`）**：`api/sales.ts` 三个行类型加税率/净额/税额、`DeliveryItem` 加 `materialName`；`SalesOrder.vue` 加可编辑行税率（留空=按物料）、金额下「税 x」副行、合计「含税 · 其中税额」、详情单价下税率 / 金额下净额 / 税额列，`refillPrice` 带出物料税率；`Delivery.vue` 详情加「含税金额 / 其中税额 / 不含税金额」三项 + 行税率与税额副行；`Return.vue` 退货金额下「含税 · 其中销项税」+ 行净额/税额列；`SalesGrossMargin.vue` 卡片与列改「收入（不含税）」、口径说明加 M145 段。`vue-tsc --noEmit` 0 错。

**浏览器回归 `e2e/m145-sales-output-tax.mjs` 26 OK / 0 FAIL**：首轮 21/26，5 条失败全在新建弹窗——按 `input` 序号取输入框把物料 `el-select` 搜索框当数量（明细行 td 顺序 `#0/物料1/数量2/单价3/交期4/税率5/金额6/来源7/操作8`），改 `td.nth(2/3/5).locator('input')` 后全绿，含「税率改 6% → 税额 63.96」这条反证。

**截图复核抓到四处超宽**（e2e 只读 `innerText`，看不到列被挤出可视区）：销售订单弹窗 880px 装 930px（「来源」「操作」被挤出、交期截成 `2027-01-d`）→ **1020px / 明细 904px**；订单详情抽屉 600px 装 804px（右侧单价/金额/税额全在视野外）→ **860px / 810px**（金额列 118px 让「¥1,130.00 / 净 1,000.00」不折三行）；出库详情 560px 装 600px（金额被挤出）→ **720px / 610px**；退货详情 640px 装 709px（成本金额被裁）→ **920px / 848px**；顺带毛利表「毛利率」90 → 112px（历史脏数据 `-1150.00%` 折成两行）。修正后重跑仍 26 OK / 0 FAIL，四张截图逐列复核无裁切。

**文档**：`docs/vat-output-tax-design.md`（状态改「已交付」、§8 标注已采纳、新增 §9 实测含 R1~R7 表与真机数字）；`AGENTS.md` 追加坑 267/268/269 并把 §7 换成 M145 段；`.gitignore` 加 `e2e/m145/`。

## M146 价税模式：单据级「含税 / 不含税」录入口径（2027-01-02，V110）

**选题依据（真机证据）**：M144 解决进项、M145 解决销项后，金额能拆对了，但**录入侧的单价到底含不含税，系统没有表达**——全库 `sales_order_item` 76 行只有 1 行有 `tax_rate`、`purchase_order_item` 87 行只有 2 行，金额合计 20,108,471.0010 / 926,359.5400 全是含税，任何表都没有 `tax_mode` / `price_mode` 列。业务员要按「净价 10.00 + 13% 税额」报价，只能填 11.30 让系统倒算，事后与客户对账/与供应商比价时**无法自证「我填的是不含税价」**。故 M146 只改「`price` 怎么解释」，`amount` 语义不动（仍含税）。

**口径（D1~D12，设计见 `docs/tax-mode-design.md`，四项待确认按推荐项由「继续」默认采纳）**
- D1/D2 模式放**单据级**（一张单一个口径），头表 `purchase_order` / `sales_order` 加 `tax_mode VARCHAR(12) NOT NULL DEFAULT 'INCLUSIVE'` + CHECK；D3 行表落快照（8 张行表共 10 处 ALTER），下游单据**继承下来源行口径**而非读头（出库/入库/退货头本无 `tax_mode` 列）
- D4 价内仍走原 `TaxSplit.of`（逐位不变）；价外新增 `TaxSplit.ofExclusive`：`net = quantity × price` 精确等式、`tax = round(net × r, 4)`、`amount = net + tax`
- D5 出库/入库/退货沿用 M145/M144 的凭证模板，只是 `net/tax` 来源换成价外算式；D6 退货红冲金额亦按来源行口径
- D7 委外收货固定 `INCLUSIVE`（无订单行可继承，加工费国内习惯谈含税）；D8 **价格表统一按含税**，价外单自动取价时把含税价折成净价（手工价不折算，前端切换时已换算）；D9 前端切换口径**换算单价、金额不变**；D10 历史行 `tax_rate IS NULL` 按「无税」兜底、全额进收入（不去物料表现取税率，否则历史金额会随物料税率漂移）
- D11 不新增页面/权限码；D12 不引入税码体系（免税/简易计税属税收优惠扩展，不排期）

**测试**：`TaxModeTest` **16 例全绿**——算术 4 例（价外精确、两口径等价、`net = q × p`、非法模式 `PARAM_ERROR`）、销售链路 4 例（订单净税、出库凭证五行 + 应收含税、部分出库两次各 65 无尾差、退货继承 `EXCLUSIVE`）、采购链路 2 例、历史兼容 1 例、D8 折算 4 例。与 M144/M145 合并回归 **46 例全绿**（判据 3：价内行为不许有任何数字变化）。`setUp` 末尾加 `UPDATE base_material SET sale_price=NULL, purchase_price=NULL` 防跨用例污染（`base_material` 跨类不清，坑 74 同源）。

**反向验证 R1~R6 全部实测变红后恢复并重装模块（坑 263）**：`ofExclusive` 公式改坏（R1）、销售 `saveItems` 价外分支漏写（R2）、出库行固定 `INCLUSIVE`（R3）、前端 `onModeChange` 不换算单价（R4，e2e 3 条红，**金额虚高到 1,276.90 / 税 146.90** 正好实证「不换算就多收 13%」）、退货行不继承口径（R5）、取价折算按 `false`（R6）。

**真机验收（18080 换 M146 jar，Flyway v109→v110）**：价外 `SO20270102-002` 100×净价 10.00@13% → 行 `10.0/1130/1000/130/EXCLUSIVE`；价内对照 `SO20270102-003` 100×11.30 → `11.3/1130/1000/130/INCLUSIVE`，**两单逐位相同**（判据 1）；价外出库 `SD20270102-002`（库存仅剩 70 报 `30001`，`POST /inventory/stocks/adjust` IN 200@10.00 补足后审核）凭证 `PZ20270102-004` 五行、应收 `1130/1000/130`；价外采购 `PO20270102-001` 50×10.00 → `total 565`，入库 `RK20270102-001` 凭证 `PZ20270102-005` 三行（`1405 借 500 / 2221-01 借 65 / 2202 贷 565`）、`inv_stock.cost_price = 10.0000`；D8 真机折算：物料临时 `sale_price = purchase_price = 11.30`，价外开单**不传价** → 行 `price 10.0 / source MATERIAL`，验后已复位 `NULL`。

**前端（`yichen-erp-ui`）**：`SalesOrder.vue` / `PurchaseOrder.vue` 明细标题右侧加口径切换器（`el-radio-button` 用 `value` 而非 `label`）+ 提示文案；`isExclusive` / `rowAmount` / `formNet` / `totalHint` / `onModeChange` 换算单价；单价列 label 动态「单价(含税) / 单价(不含税)」、合计条双口径；`Delivery.vue` / `Return.vue`（销售）与 `Receive.vue` / `Return.vue`（采购）详情加口径 tag（读**行快照** `items[0].taxMode`，因为头表没这列）；`api/{sales,purchase}.ts` 补类型。`vue-tsc --noEmit` 0 错。

**浏览器回归 `e2e/m146-tax-mode.mjs` 28 OK / 0 FAIL**：默认含税 → 100×11.30 金额 1,130.00/税 130.00 → 切不含税**单价换算成 10**、金额不变、表头变「单价(不含税)」、合计条「不含税 ¥1,000.00 + 税额 ¥130.00」→ 切回含税单价回 11.30（判据 7）；价外单详情「单价(不含税) + 净 1,000.00」、出库详情标签「单价不含税」、价内退货 `XT20270102-001` 仍是「单价含税」；采购弹窗同构；接口对账 `taxMode=EXCLUSIVE`、`1000 + 130 = 1130`、`tax = net × 13%`。首轮 27/28，唯一红是退货页搜索框 placeholder 是「搜索退货单号...」不是「搜索单据号...」。

**截图复核抓到三处（`innerText` 看不到）**：① 采购订单弹窗 880px 装 838px 定宽列，「数量」显示成 `100.000(`、「税率」成 `0.130(` → **弹窗 880→1020px**（与销售页一致）+ 数量 110→118、税率 96→112（实测元素 input 由 55px→63px/57px 才够 `100.0000`，坑 59 的临界）；② 销售订单弹窗信用条在 `level === 'NONE'` 时把「该客户未设信用额度」渲染两遍（tag 旁 nums 一遍、`creditTip.message` 一遍）→ 红字那条只在非 NONE 时显示；③ 修正后重跑仍 28 OK / 0 FAIL，六张截图逐列复核无裁切。

**文档**：`docs/tax-mode-design.md`（状态改「已交付」、§8 标注已采纳、新增 §9 实测含 R1~R6 表 / 真机数字 / 28 断言 / 落地文件清单）；`AGENTS.md` 追加坑 270/271 并把 §7 换成 M146 段；`.gitignore` 加 `e2e/m146/`。

## M147 增值税申报底稿：主表账载 + 附表单据 + 留抵重算（2027-01-02，无迁移）

**选题依据（真机证据）**：M144 进项、M145 销项、M146 录入口径把「税额怎么算、记到哪」全打通，但**没有任何出口回答「这个月该交多少税」**——`grep -rl "增值税" yichen-erp-ui/src` 零命中、`/finance/*` 15 个页面无申报类、`yichen-erp-finance` 无任何 vat 端点；2221-01/02 的金额只能去科目余额表里翻两个子科目再心算。真机 2027-01：`fin_voucher_line` 里 2221-01 借 325 / 贷 78、2221-02 借 39 / 贷 260，单据侧同类四张（采购入库税 325、采购退货 78、销售出库 260、销售退货 39）**账载与单据逐分对齐**，而 `fin_period` 只有 2026-11/2026-12 两行 OPEN——数据是全的，缺的是汇总层。按坑 62 先 grep 确认「没有既有报表口径错」，故这是**缺能力**，新开只读底稿。

**后端（`yichen-erp-finance`，零迁移、零新表、零权限码）**：`VatFilingMapper` 三段裸 SQL——`selectVatLines(from,to)`（join `fin_voucher`，`status='POSTED'`、`COALESCE(biz_type,'') <> 'PERIOD_CLOSING'`、`subject_code IN ('2221-01','2221-02')`）、`selectOpeningVatBalance(before)`（`2221%` 本期之前借 − 贷）、`selectDocRateRows(from,to)`（SD/SR/PR/PT 四段 UNION，按行 `tax_rate` 分组，退货 `SUM(-i.xxx)` 取负，NULL 税率不提前过滤——坑 47/267）；`VatFilingService`：`销项净 = 贷 − 借`、`进项净 = 借 − 贷`、`应纳 = 销项净 − 进项净 − 上期留抵`、`期末留抵 = max(0, −应纳)`，`docDiff = 主表 − 附表`（`TOLERANCE = 0.01`，坑 42）、`periodStatus` 三态 `NONE/OPEN/CLOSED`（无期间行照样出数）；`VatFilingController` 挂 `/api/v1/finance/vat-filing`、`@PreAuthorize("hasAuthority('fin:report')")`。

**测试 `VatFilingTest` 10 例全绿**：真机 2027-01 复刻（221/247/−26/26）、全额退货归零、上期留抵跨期（手记上月借 2221-01 100 → `openingCredit 100`、应纳 −100）、期间三态、非法期间 `2027-13` 报 `10001`、行快照税率（改物料 6% 仍出 13%）、未拆税历史行（三列整体置 NULL → `historyRows` 1 行、`docDiffOutput 130`）、附表 = 主表（判据 8）、`PERIOD_CLOSING` 不冲销项、手工调账进 `docDiff`。与既有税回归合并 `TaxModeTest(16)+SalesOutputTaxTest(16)+PurchaseTaxTest(14)` **46 例全绿**。

**反向验证 R1~R5（全部实测变红后恢复，坑 263 重装）**：R1 销项取借方 → 净额 `-221.0000`；R2 附表退货不取负 → 销项档合计 `299.0000`；R3 留抵写加号 → 应纳 `100.0000`；R4 附表取物料现值 → 税率 `0.0600`（第一版改法被 PG `subquery uses ungrouped column` 挡在 SQL 层，改 `MIN(子查询)` 才落到断言）；R5 不排结转 → 销项净额 `0.0000`。

**真机验收（18080 换 M147 jar，Flyway 仍 v110）**：`GET /api/v1/finance/vat-filing?period=2027-01` → `outputNet 221 / inputNet 247 / payable -26 / closingCredit 26 / docDiff 0 / periodStatus NONE`，`rows` 两档（进项 1900/247、销项 1700/221），`historyRows` SD 1 行 300 + SR 2 行 −300；`2026-12` 切换后应纳 0、历史行 58 行 / 66,752.80。**踩到坑 272**：`mvn package -pl yichen-erp-admin` 没带 `clean`，fat jar 的 `BOOT-INF/lib` 里留着 09:45 的旧 finance jar（908319 字节 vs m2 926866），启动后恒定 `No static resource api/v1/finance/vat-filing` → 全局异常翻成 `10005`。

**前端**：`views/finance/VatFiling.vue`（5 张指标卡 + 一致性 tag + 分税率表 + 未拆税历史行表 + 五条口径说明；期间状态只提示不拦截）、`api/finance.ts`（`VatFiling`/`VatRateRow`/`VatHistoryRow` + `vatFiling`）、`router/index.ts`（`fin:report`）、`views/layout/Index.vue` 手写菜单加「增值税申报」（坑 49 三处）。`npx vue-tsc --noEmit` 通过。

**浏览器回归 `e2e/m147-vat-filing.mjs` 24 OK / 0 FAIL**：侧栏入口 → 接口基线（真机四数硬断言）→ 5 张卡逐卡比对 → 「未建期间行」+「账载与单据一致」且不弹 warning → 分税率表行数/档位金额/百分比 → 历史行表行数与脚注合计 → 口径说明五条 → 切 2026-12（状态「开放」、应纳归零）→ 无 pageerror / 无 `code≠0`。**踩到坑 273**：`.el-date-picker` 是面板类名，输入框在 `.el-date-editor input`，且月份面板三级点击很脆，改为 `removeAttribute('readonly') + fill('2026-12') + Enter`。截图 `e2e/m147/01-vat-filing-2027-01.png`、`02-vat-filing-2026-12.png`，按坑 274 把历史行的「说明」列从整句重复改成短文案「缺税率 / 税额，不可反推」，完整解释下沉到脚注。

**文档**：`docs/vat-filing-design.md`（转已交付、§8 标注三项已按推荐采纳、新增 §9 实测含 10 例表 / R1~R5 表 / 真机输出 / 24 断言 / 落地清单）；`AGENTS.md` 追加坑 272/273/274 并把 §7 换成 M147 段；`.gitignore` 加 `e2e/m147/`。

## M148 附加税费计提：城建税 / 教育费附加 / 地方教育附加（2027-01-02，V111）

**选题依据（真机证据）**：M144 进项、M145 销项、M146 录入口径、M147 申报底稿把「增值税怎么算、记到哪、这个月该交多少」打通了，但**这笔增值税带出来的附加税在系统里没有任何落点**——`fin_account` 里 `2221` 只有 `01/02` 两个子科目（无 `2221-03/04/05`），利润表「税金及附加」行首列化前**恒为 0**，全库没有任何附加税单据、没有 `surcharge` 字样的表/页面/端点；月结时三个税率只能手工算、手工录凭证。按坑 62 先 grep 确认「没有既有附加税口径」，故这是**缺能力**，新开一张计提单。

**口径（D1~D10，设计见 `docs/surcharge-provision-design.md`，三项待确认按推荐项由「继续」默认采纳）**
- D1 **基数直接读 M147 的应纳额正数部分**（`max(0, payable)`），不重算销项进项——两处算法必然分叉；税局回填手工数不采用（要人工录且无接口）
- D2 三档税率落**单据快照**、零配置表：城建 7%（市区）/5%（县城、镇）/1%，教育 3%、地方教育 2%；默认取上一张单快照、无则 7%
- D3 三项**各自**四舍五入到分再相加（不是「基数 × 合计税率」一次取整）
- D4 同一期间只允许一张有效单（`uk_fin_surcharge_provision_period` 部分唯一索引，`WHERE status='POSTED'`，坑 25），反计提后才能重提
- D5 凭证「借 6403 税金及附加（合计 1 行）/ 贷 2221-03、2221-04、2221-05（各 1 行）」，金额 `signum()>0` 才拼行（坑 35）
- D6 留抵/持平/三项各自不足 1 分/将来期间 → `skipped` 且**不落库不出凭证**（坑 60）
- D7 关账检查 `SURCHARGE_NOT_PROVISIONED`（finance/WARN/order 89）**判据是「基数对不对」而不是「有没有单」**
- D8 `asOfDate = min(期间月末, 今天)`——本月未过完不写未来凭证
- D9 反计提**换 bizType** `SURCHARGE_PROVISION_REVERSAL`（坑 206）、`reversed_date` 单独存列（坑 63）
- D10 本期不做消费税、小规模减免与缴税凭证

**后端（照 M142 坏账范式，新增 7 个类）**：`FinSurchargeProvision`（实体，含状态常量）、`FinSurchargeProvisionMapper`（`selectMaxDocNoIncludeDeleted` 自定义 `@Select` 绕坑 17）、`SurchargePreviewView` / `SurchargeDocView`、`SurchargeProvisionService`、`SurchargeProvisionController`（`/api/v1/finance/surcharge-provision`，5 端点 preview/generate/reverse/list/detail）、`SurchargeNotProvisionedCheck`。**`compute()` 刻意不带「期间不能晚于今天」这类入口校验**（坑 70，关账检查要复用）；`generate` 依序判 existing `30002` → 已关账 `30004` → skipped 直接返回不落库 → `DuplicateKeyException` 兜并发；`reverse` 查 `updateById` 返回行数（坑 52）。**三处联动改动**：`VoucherBizType` +2 常量、`common.spi.PeriodCloseCheck` 加常量并进 `ALL_CODES`（12→15）、`BalanceSheetService` 应交税费行 code 清单并入 3 个子科目。

**迁移 `V111__surcharge_provision.sql`**：建 `fin_surcharge_provision`（`DECIMAL(18,4)` 金额、`DECIMAL(9,6)` 税率）+ 两个唯一索引；动态取号（坑 48/56）种 3 个科目 + 2 个权限（`fin:surcharge` MENU sort 69 / `fin:surcharge:post` BUTTON）+ role 1 授权（`MAX(id)+ROW_NUMBER() OVER (ORDER BY p.id)` + `NOT EXISTS` 幂等）。

**测试 `SurchargeProvisionTest` 12 例全绿**：正应纳 260→18.20/7.80/5.20/31.20 与凭证 4 行、留抵 skipped 不建单、重复 30002 + 作废后重提 + 已作废再作废 30002、反计提红冲方向与余额归零、5% 快照与非法税率 10001、基数 0.79→分项取整 0.10、基数 0.06 不足 1 分、上期留抵 100→基数 160、已关账 30004（计提与反计提都拦）、清单 WARN→PASS→基数变化再 WARN→重提恢复、留抵月份清单 PASS、6403 与三子科目余额。造数用**手工凭证**（`MANUAL_ADJUST` 借 1122 / 贷 2221-02 造销项，借 2221-01 / 贷 2202 造进项），刻意不复刻销售全链路。`ChartOfAccountsTest` 同步 55→58 / LIABILITY 11→14（坑 74）。与 M147/M142/M144~M146 回归 **73 例全绿**。

**反向验证 R1~R5 全部实测变红后恢复并重装（坑 263）**：R1 基数忽略期初留抵（期望 160 实得 260）、R2 合计取整（0.09 vs Σ0.10，实跑用 `base=0.79`）、R3 留抵仍建单、R4 反计提复用原 bizType（借 2221-03 实得 0）、R5 清单只看有没有单（基数变化仍 PASS）。

**真机验收（18080 换 M148 jar，Flyway v111）**：留抵期 `preview skipped`（应纳 −26）→ 造一张价外销售单 `SO20270102-005`（CUS-E2E / TAX-E2E-001 / 200×10@13%）→ 出库 `SD20270102-003` 审核 → 增值税底稿 2027-01 变 销项 481 / 进项 247 / 应纳 **234** → 计提 `SF20270102-001` + 凭证 `PZ20270102-007`（借 6403 28.08；贷 2221-03 16.38 / 04 7.02 / 05 4.68）→ 重复计提 `30002` → 反计提 `REVERSED` + 红冲 `PZ20270102-008`（四科目净额归 **0**）→ 重提 `SF20270102-002` + `PZ20270102-009`。关账清单 `SURCHARGE_NOT_PROVISIONED passed=true`（checkable 15 / warn 3 / block 0）；资负表 `balanced=true` 应交税费 **262.08**；**利润表「税金及附加」28.08**（首列化前恒 0）。

**前端**：`api/finance.ts` 加 4 个函数与 3 个类型；新页 `views/finance/SurchargeProvision.vue`（期间 + 城建税率选择器 + 5 张指标卡 + 三项税额表 + 计提台账 + 六条口径说明，样式全部沿用 `VatFiling.vue` 的 CSS 变量与类名）；`router/index.ts` 加路由（`fin:surcharge`）；`views/layout/Index.vue` 手写菜单加「附加税费计提」（坑 49 三处齐改）。`npx vue-tsc --noEmit` 通过。

**浏览器回归 `e2e/m148-surcharge.mjs` 31 OK / 0 FAIL**：侧栏入口 → preview 真机六数硬断言 → 5 张卡逐卡比对（应纳为正不标红）→ 「已计提 SF…」tag + 计提按钮置灰 → 三项明细表三行（税率显示百分比、应交科目列）+ 合计行 28.08 → 台账两行（`POSTED` 行带作废按钮、`REVERSED` 行显示作废日期）→ 口径说明六条 → 切 2026-12（skipped、提示「无需计提」、按钮置灰）→ 无 pageerror / 无 `code≠0`。**截图复核抓到列宽**：作废日期塞在「操作」列（100px）折成两行，改成独立「操作 / 作废日期」（132px）后「基准日」又被压成两行——按「最长值 + padding」重算 10 列（坑 59 第三次复现）。

**文档**：`docs/surcharge-provision-design.md`（§8 三项标注已采纳、新增 §9 实测含真机步骤表 / 12 例 / R1~R5 / 31 断言 / 两处读数坑）；`AGENTS.md` 追加坑 275/276/277 并把 §7 换成 M148 段；`.gitignore` 加 `e2e/m148/`。

## M149 税款缴纳：增值税月末结转 + 缴纳 + 附加税率配置（2027-01-02，V112）

**选题依据（真机证据）**：M147 把「这个月该交多少」算清了（销项净 481 / 进项净 247 / 应纳 234 / 附加 28.08），但**这两笔钱在系统里都没有出口**——`2221-01` 净借 **247**、`2221-02` 净贷 **481** 常年挂在年度累计上，`2221-03/04/05` 只有计提贷方 16.38 / 7.02 / 4.68 从不付出，`1001/1002` 无一条缴税分录，**连增值税结转都没有**；月结只能手写凭证把 2221 轧平。按坑 62 grep 确认无既有缴税口径，故这是缺能力。

**口径（D1~D10，设计见 `docs/tax-payment-design.md`，四项待确认按推荐项由「继续」默认采纳）**
- D1/D2/D3 **增值税月末结转纳入本期**：`2221-01/02 期间净额 → 2221-06 未交增值税`，结转日 = 期间月末 `cap` 到今天，同期间已有有效单 `30002`，已关账 `30004`
- D4 结转金额**直接取 M147 底稿**，不重算（两处各算一遍必然分叉）
- D5/D8 **缴纳按科目余额驱动、不关联计提单**，逐科目不超额；四项全 0 → `10001`
- D6 留抵月份差额落 `2221-06` 借方；销项进项都为 0 → `skipped` 不落库不出凭证（坑 60）
- D7 已缴纳的期间**不能反结转**（2221-06 已被冲掉），先作废缴纳单
- D9 反做一律换 bizType（`VAT_TRANSFER_REVERSAL` / `TAX_PAYMENT_REVERSAL`，坑 206），`reversed_date` 单独存列（坑 63）
- D10 税率配置落**单行租户表**（`doc_no` 固定 `SURCHARGE-RATE`，幂等 PUT），城建限 7%/5%/1%

**迁移 `V112__tax_payment.sql`**：建 `fin_vat_transfer`（`uk_fin_vat_transfer_period` 部分唯一 `WHERE status='POSTED'`，坑 25）、`fin_tax_payment`（无期间唯一，允许多次缴）、`fin_surcharge_rate`（单行/租户 + BaseEntity 全套列含 `status`，坑 15）；动态取号种 `2221-06 应交增值税-未交增值税`（id 59）+ 两个权限（`fin:tax-payment` id 222 / `:post` id 223）+ role 1 授权 2 条（坑 48/56）。

**后端（新增 12 个类 + 4 处联动）**：`FinVatTransfer` / `FinTaxPayment` / `FinSurchargeRate` 三实体，四个 mapper（含 `TaxSubjectBalanceMapper` 查四科目余额），四个 view，`VatTransferService`（preview/transfer/reverse/list/detail/findActive）、`TaxPaymentService`（preview/pay/reverse/list/detail/listPosted）、`SurchargeRateService`、`TaxPaymentController`（`/api/v1/finance/tax-payment` 共 11 端点）、`VatNotTransferredCheck`（finance/WARN/order 90）。**联动四处**：`VatFilingMapper` 两处排除清单加 `VAT_TRANSFER / VAT_TRANSFER_REVERSAL`、`BalanceSheetService` 应交税费行并入 `2221-06`、`CashFlowIndirectService.AP_CODES` 并入四个子科目、`SurchargeProvisionService.compute()` 取值链改 `given → cityRateOrNull → lastCityRate → DEFAULT`。结转凭证三行按「借方正数」拼（坑 278），`assertWithin` 容差方向踩过一次（`want − balance > EPS` 才判超额）；两个服务都抽出私有 `of(entity)`、`list()` 返回 `IPage<View>`，避免坑 58「列表显示单号、详情显示 id」。

**测试 `TaxPaymentTest` 20 例全绿**：结转三行凭证、结转后底稿不变、重复结转 30002、留抵差额落借方、零业务 skipped、反结转、反结转两次、缴 234+28.08 五行凭证、超额、四项全 0、只缴部分附加、反缴纳、已缴后反结转被拒、关账、零业务 pass、税率配置生效、非法税率、单行配置、资负表应交税费 0 且 balanced、间接法 AP=481/OTHER=0/reconciled。首轮 6 错：`assertWithin` 容差方向写反 + `fin_surcharge_rate` 缺 `status` 列（坑 15）。`ChartOfAccountsTest` 同步 58→59 / 负债 14→15（坑 74）。

**反向验证 R1~R5 全部实测变红后恢复并重装（坑 263）**：R1 删 `VAT_TRANSFER` 排除（outputNet 0 vs 481）、R2 结转不分方向（凭证不平被拒）、R3 资负表去 `2221-06`（234 vs 0）、R4 间接法去 `2221-06`、R5 跳过余额校验（超额未抛）。回归两批 **52 + 53 = 105 例全绿**。

**真机验收（18080 换 M149 jar，Flyway v111 → v112）**：结转预览 481/247/234 → `VT20270102-002` + `PZ20270102-014`（借 2221-02 481 / 贷 2221-01 247 / 贷 2221-06 234）→ 底稿仍 **481/247/234**（排除清单生效）→ 缴纳 `TF20270102-002` + `PZ20270102-015`（借 2221-06 234 + 03 16.38 + 04 7.02 + 05 4.68 / 贷 1002 262.08）→ `2221%` 全树净额归 **0**、资负表应交税费 **0** 且 `balanced=true`（资产 96292.9736 = 负债 93393.9 + 权益 2899.0736）、利润表税金及附加仍 **28.08** 净利润仍 **1971.92**。**反做链**：已缴后反结转 `30002`「2221-06 当前只有 0.0000，本次结转 234.0000 已被缴纳…」→ 作废缴纳红冲 `PZ20270102-012`（余额回 262.08）→ 反结转 `PZ20270102-013`（`2221-01` 回 247、`2221-02` 回 481、`2221-06` 归 0）→ 重复反结转 `30002` → 再结转 `VT…002`、同期间再结转 `30002` → 再缴纳 `TF…002`，留存「已结转 + 已缴清」态。**关账项反证（坑 279）**：软删有效结转单 → `VAT_NOT_TRANSFERRED passed=false` 并点名 234，恢复后 `passed=true`。**税率配置（坑 281）**：PUT 0.05 → 1 行 / `configured=true`，再 PUT 0.01 仍 1 行；配置 5% 时计提预览城建 11.7 / 合计 23.4，而 `SF20270102-002` 快照仍 0.07 / 16.38 / 28.08；非法 0.5 → `10001`。

**前端**：`api/finance.ts` 加 7 个类型 + 10 个函数；新页 `views/finance/TaxPayment.vue`（结转五卡 + 结转台账 + 缴款两行表单 + 四科目余额卡 + 缴纳台账 + 六条口径说明 + 与底稿对应段 + 税率配置弹窗）；`router/index.ts` 与手写菜单同步（坑 49 三处）；`SurchargeProvision.vue` 加一行「默认税率来自税率配置 + 去设置」。`npx vue-tsc --noEmit` 通过。

**浏览器回归 `e2e/m149-tax-payment.mjs` 42 OK / 0 FAIL**：侧栏入口 → 结转/缴纳接口 6 项硬断言 → 五卡与两张台账逐项比对 → 工具条「开放 / 已结转 VT…」+ 结转按钮置灰 → 「按余额填充」后合计 0 + 缴纳按钮置灰 → 口径说明六条 + 底稿对应段 → 税率弹窗（7% / 0.0300 / 0.0200 / 不再提示未配置）→ 切 2026-12（「无需结转」、台账空态、按钮置灰）→ 无 pageerror / 无 `code≠0`。**截图复核抓到两处版面（坑 280）**：两张台账右侧各有一条空列头（定宽总和 1080/1114 < 内容区 1250）→ 「单号」改 `min-width`；「缴纳税款」按钮掉到下一行左侧 → `.pay-row` 拆成「四个金额」与「日期/方式/合计/按钮」两行。

**文档**：`docs/tax-payment-design.md`（§5 判据 1 按真机修正为「2221-02 净 0」、§8 四项改陈述句、新增 §9 实测）；`AGENTS.md` 追加坑 278/279/280/281 并把 §7 换成 M149 段；`.gitignore` 加 `e2e/m149/`。


## M150 企业所得税季度预缴（2027-01-02，V113）

**选题依据（真机证据）**：M147/M148/M149 已把增值税「算清楚 → 计提附加 → 结转并缴掉」打通，但**企业所得税在企业账上完全不存在**——真机 `6801 所得税费用` **零条分录**、`2221` 下没有企业所得税子科目、利润表「减：所得税费用」**恒为 0**、净利润恒等于利润总额（1971.92）。也就是说这套账答不了「税后赚了多少」，月结只能再手写一张计提凭证。按坑 62 grep 确认无既有口径，故这是缺能力。

**口径（D1~D10，设计见 `docs/income-tax-design.md`，十项按推荐项全部采纳）**
- D1 基数**直接取利润表「三、利润总额」本年累计**（`1 月 1 日 → min(季末, 今天)`；组合取数必须传 `checkFuture=false`，坑 70）
- D2 入参任意月**规范化到季末月**（`period` 存 `2027-03`、另存 `quarter` = `2027Q1`）
- D3 `max(0, 利润) × 税率` 四舍五入到分（亏损不预缴）
- D4 **按季累计口径**：`本次 = 年累计应纳 − 本年已预缴`（按「本季利润 × 税率」算会在第二季把第一季重复计一遍，R1 锁死）
- D5 税率**随单快照、不建配置表**（默认 25%，小微 5%/10%；取值链 `入参 → 最近一张有效单 → 25%`；非法率 `(0,1]` 外 `10001`）
- D6 凭证`借 6801 / 贷 2221-07`
- D7 **缴纳复用 M149 缴款单第五项**（两个缴纳入口会让「本期已缴多少」出现两个数，坑 62）
- D8 反做换 bizType + `reversed_date` 单独存列（坑 206/63）
- D9 关账检查**只在季末月判**（非季末 pass「本项不适用」）
- D10 本期不做汇算清缴 / 递延所得税 / 税会差异 / 申报表导出

**迁移 `V113__income_tax.sql`**：建 `fin_income_tax`（`period`/`quarter`/`as_of_date`/`year_profit`/`tax_rate`/`tax_amount`/`provisioned_before`/`current_amount`/`voucher_id`/`status`/`reversed_voucher_id`/`reversed_date` + BaseEntity 全套），两个唯一索引（`uk_fin_income_tax_doc` 普通 + `uk_fin_income_tax_quarter` = `(tenant_id, quarter) WHERE status='POSTED' AND deleted=FALSE` 部分唯一，坑 25）；`ALTER TABLE fin_tax_payment ADD COLUMN income_tax_amount DECIMAL(18,4) NOT NULL DEFAULT 0`；动态取号种 `2221-07 应交企业所得税`（LIABILITY，科目 id 60）+ 权限 `fin:income-tax`（MENU `/finance/income-tax`，id 224）/ `:post`（BUTTON，id 225）+ role 1 授权 2 条（坑 48/56）。

**后端（新增 9 个类 + 4 处联动 + 缴款扩第五项）**：`FinIncomeTax` / `FinIncomeTaxMapper`（`selectMaxDocNoIncludeDeleted`，坑 17）/ `IncomeTaxPreviewView` / `IncomeTaxView` / `IncomeTaxService`（preview·generate·reverse·list·detail·findActive·provisionedBefore·yearProfit）/ `IncomeTaxController`（`/api/v1/finance/income-tax` 五端点）/ `IncomeTaxNotProvisionedCheck`（finance/WARN/order 91）。**联动四处**：`VoucherBizType` 加 `INCOME_TAX_PROVISION` / `_REVERSAL`、`PeriodCloseCheck` 加 `INCOME_TAX_NOT_PROVISIONED`（`ALL_CODES` 16→17）、`BalanceSheetService` 应交税费行并入 `2221-07`、`CashFlowIndirectService.AP_CODES` 并入 `2221-07`。**`TaxPaymentService` 扩第五项**：`preview` 加 `incomeTaxBalance` / `paidIncomeTax` 并进 `availableTotal`，`pay(...)` 变 9 参、`postVoucher` 加所得税行、`assertWithin` 加第 5 参 `hint`（所得税指向「去企业所得税页面」），`FinTaxPayment` / 两个 view / `TaxPaymentController.PayRequest` 同步加字段。

**测试 `IncomeTaxTest` 13 例全绿**（T1 算式 1971.92→492.98、T2 亏损 skipped 不落库、T3 凭证两行 + 利润表 INCOME_TAX/NET_PROFIT、T4 **R1** 下一季 current=0、T5 同季二次 30002、T6 反做红冲 + 重复作废、T7 季末/非季末、T8 作废后又变红、T9 税率 5% 快照与非法率、T10 缴纳第五项、T11 超额 30002 且 hint 指向季度预缴、T12 资负表 492.98 且 balanced、**T13 台账按申报月查季末月单**）；`ChartOfAccountsTest` 同步 59→60 / 负债 15→16（坑 74）；`TaxPaymentTest` 7 处 `pay(...)` 补 `null`。回归 6 类 **79 例全绿**。

**反向验证 R1~R6 全部实测变红后恢复并重装（坑 263）**：R2 `current = taxAmount`（不减已预缴）→ T4 报「期望 0 实际 492.98」；R3 去掉季末月判断 → T7 报「非季末月不该红」；R4 资负表去掉 `2221-07` → T12 报「期望 492.98 实际 0.0000」；R5 删掉 `assertWithin(income,...)` → T11 报「Expected BusinessException to be thrown」；**R6 去掉 `list` 的期间归一化 → T13 报 `expected: <1> but was: <0>`**（坑 282 的反证）。

**真机验收（18080 换 M150 jar，Flyway v112 → v113）**：`fin_account` 59→**60**（`2221-07`）、权限 224/225 授权 2 条 → 预览 1971.92 × 25% = **492.98**（`period 2027-03` / `quarter 2027Q1` / `asOf 2027-01-02`）→ 计提 `IT20270102-001` + `PZ20270102-016`（借 6801 492.98 / 贷 2221-07 492.98）→ 利润表所得税费用 **492.98**、净利润 **1478.94**；资负表应交税费 **492.98**（`codes` 含 `2221-07`）、`balanced=true`、负债 93886.88 / 权益 2406.0936 → 缴纳 `TF20270102-003` + `PZ20270102-017`（借 2221-07 / 贷 1002），`2221%` 全树净额归 **0**、`1002` 净额 2711.02 → **2218.04**。**反做链**：作废缴纳 → `PZ20270102-018`（2221-07 回 492.98）→ 作废预缴 → `PZ20270102-019` + `reversed_date=2027-01-02`、利润表回 **1971.92**、`6801`/`2221-07` 归 0 → 重提 `IT20270102-002` / `PZ20270102-020`（税率走快照 25%）→ 重缴 `TF20270102-004` / `PZ20270102-021`，留存「2027Q1 已预缴 + 已缴清」态。**关账项**：2027-03（季末月）未预缴时 `passed=false`「季度 2027Q1 年累计应纳税额 492.98（利润 1971.92 × 税率 25%）…」；作废后重新变红、重提后 `passed=true`。**边界**：同季二次 `30002`、超额缴 999 → `30002`「应交企业所得税（2221-07）当前余额 0.00，本次企业所得税 999.00 超额；请先到「企业所得税」页面做季度预缴或核对已缴金额」。

**本轮实测暴露并修掉三处**（详见坑 282/283/284）：① `list` 的 `period` 未归一化 → 页面默认本月查不到季末月的单（台账显示「还没有做过所得税预缴」而库里有 2 张）；② `reason` / 关账 `summary` / 超额提示直接 `toPlainString()` → 露出 `492.9800` 与「税率 0.25」，改 `money()` + `pct()`；③ 预缴台账凭证号 136px 折成两行 → 152px；税款缴纳页 6 张卡 label 带科目号断在括号中间 → 科目号下沉副标（`2221-05 · 来自附加税费计提`），并同步把「本期已缴合计」副标改成「含增值税、附加税与所得税」、路由 desc 补「五项缴纳」。

**前端**：`api/finance.ts` 加 4 类型 + 4 函数与 3 处字段；新页 `views/finance/IncomeTax.vue`（工具条：月份 + 税率选择（25%/10%/5%/沿用上一张）+ 季度 + 两枚状态 tag；5 张指标卡；算式行；10 列预缴台账；7 条口径说明；`reload(next?)` 显式传参规避坑 68）；`TaxPayment.vue` 加所得税输入与第五项（六卡 + 台账所得税列 + 五卡合计口径）；`router/index.ts` 与手写菜单同步（坑 49 三处）。`npx vue-tsc --noEmit` 通过。

**浏览器回归 `e2e/m150-income-tax.mjs` 37 OK / 0 FAIL**：侧栏入口 → preview/台账接口硬断言（含「季初月能查到季末月单」）→ 五卡逐卡比对 + 算式行 + 提示条 → 工具条两枚 tag + 计提按钮置灰 → 台账两行（有效行 25%/492.98/凭证；作废行状态 + 作废日期 + 原凭证）+ 列头齐 → 口径说明七条 → **税率切 5% → 年累计应纳 98.60**、本次仍 0 → 切 2027-04（季度 2027Q2、已预缴仍 492.98、台账空态）→ 税款缴纳页第五项（六卡 + 所得税输入 + 台账所得税列 + 已缴合计 755.06）→ 无 pageerror / 无 `code≠0`。`e2e/m149-tax-payment.mjs` 同步到新基线后 **44 OK / 0 FAIL**。截图 `e2e/m150/`。

**文档**：`docs/income-tax-design.md`（§9 实测改为实测值并补「本轮修正」三条）；`AGENTS.md` 追加坑 282/283/284 并把 §7 换成 M150 段；`.gitignore` 加 `e2e/m150/`。
