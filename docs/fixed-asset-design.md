# M39 固定资产（资产卡片 + 月度折旧 + 报废处置）

> 状态：已交付（2026-12-21，V49）
> 对标：SAP FI-AA（`ANLA` 资产主数据 / `ANLB` 折旧范围 / `ANLC` 累计值 / `AFAB` 折旧运行）、用友/金蝶「固定资产」模块、Odoo `account.asset`
> 关联：M32 期间关账、M33 期末结转、M35-A 资产负债表、M36 现金流量表、M37 收付款记账

---

## 1. 背景：买设备的钱现在无处可去

现有系统的资产侧只有 `1405 库存商品`（存货，进销存口径）和货币资金。厂房里那台 20 万的加工中心，今天只有两种记法：

1. 记成 `1405 库存商品` —— 把固定资产混进存货，存货周转率、库存金额全部被污染；
2. 记成费用（`6602` 之类）—— 当期利润被打穿，且违背「资本化后按受益期摊销」的基本会计原则。

同时资产负债表没有「固定资产」行：`BalanceSheetService.ROWS` 里资产只有货币资金 / 应收账款 / 存货三项，真机资产合计 90163.0287 全部是流动资产——不是账套没设备，是**设备从来没有入账的地方**。

M39 把这条链路补起来：**登记卡片 → 启用入账 → 按月计提折旧 → 报废清账**，并且让资产负债表自动出「固定资产」行。

---

## 2. 决策

### C1 资产卡片一张表 `fin_asset`，**不建资产类别主数据表**

SAP 用 `ANLA`（主数据）+ `ANLKL`（资产分类，分类上挂默认折旧码/年限/科目），用友/金蝶也都有「资产类别」表。本项目**不建**：

- 中小企业的资产类别就那几类（房屋建筑 / 机器设备 / 运输工具 / 电子设备 / 办公家具 / 其他），类别字段用枚举即可，不需要一张可配置的主数据表；
- 建类别表的价值在于「一类资产统一默认年限与科目」，但本项目**折旧费用科目统一固定为 `6602`**（见 C3），默认年限对几台设备来说还不如在卡片上直接填一次；
- 留位：`asset_category` 是 `VARCHAR`，将来对接 SAP 时映射 `ANLA-ANLKL` 资产分类码，不改列。

### C2 折旧方法只做**年限平均法（STRAIGHT_LINE）**

SAP 的折旧码体系（`AFASL` 直线法 / `AFADG` 递减法 / 工作量法）是它最复杂的部分之一；用友/金蝶提供平均年限法、工作量法、双倍余额递减、年数总和四种。

本项目**只做直线法**，理由：中小企业与税务实务 90% 以上按直线法；工作量法要有产量计量（MES 有，但那是另一套口径），双倍余额递减/年数总和属于加速折旧，是税务筹划工具而非日常核算必需。

字段留 `depreciation_method VARCHAR DEFAULT 'STRAIGHT_LINE'`，写入时只接受 `STRAIGHT_LINE`，其他值报 `10001「暂只支持年限平均法」`——**留位不写多态分支**（同 C1 思路：能加值不能加语义）。

### C3 月折旧额、残值在**启用时算好落卡片**，不做「每期现算」

`monthly_depreciation = (original_value − residual_value) / useful_life_months`，`residual_value = original_value × residual_rate`。

**为什么存快照而不是每期现算**：和 M38 的 `due_date` 同一个道理——卡片上的年限/残值率将来可能被修正（哪怕是修历史录错的），如果每期现算，已经出过报表的历史月份折旧额会跟着变，折旧明细表与凭证永远对不上。启用时定格，之后只读。

**除数不整除怎么办**：`monthly_depreciation` 按 4 位小数存（`DECIMAL(18,4)`），每月按它提；**最后一期取「剩余应提」补差**：`remaining = (原值 − 残值) − 已提累计`，`amount = min(monthly_depreciation, remaining)`。这样无论除不尽还是四舍五入累积，最后一期一定把账面提到「原值 − 残值」，残值永远不被提掉。

### C4 折旧按**月度批次**计提：明细落 `fin_asset_depreciation`，凭证只出一张汇总

`POST /finance/assets/depreciation?period=yyyy-MM`：

1. 取 `status='IN_USE'` 且 `in_service_date <= 期间末` 的资产；
2. 排除本期已有折旧行的（幂等）；
3. 排除 `remaining <= 0`（已提满残值）的；
4. 逐台算本期金额，插一行 `fin_asset_depreciation`（资产、期间、本期金额、计提后累计、计提后净值），并回写卡片 `accumulated_depreciation` / `net_book_value`；
5. 汇总生成**一张**凭证：借 `6602 管理费用`（汇总一行）、贷 `1602 累计折旧`。

**为什么凭证只汇总一行、不按部门/类别拆多行**：拆行要先有「部门 → 费用科目」的映射配置，而本项目连部门主数据都还没进财务侧。汇总一行 + 凭证备注写「本期 N 台、合计 ¥X」是中小企业通行做法（用友默认也是按「折旧分配表」汇总后生成一张）。**这是明确的简化**：将来要按部门进「制造费用 / 管理费用 / 销售费用」，加一张映射表即可，不动本表结构。

**`biz_id` 用 `period` 去横线的 `yyyyMM` 整数（如 `202612`）**，不是 `fin_period.id`：

- M32 定「`fin_period` 无行 = 未关账」，而月度折旧通常在月末计提、**此时期间还没关账、`fin_period` 里根本没有行**，拿不到 id；
- `yyyyMM` 整数天然表达「一期一张」，`uk_fin_voucher_biz (tenant_id, biz_type, biz_id)` 就是这条约束，不建批次表（同 M35-B 否决 `fin_fiscal_year` 的理由：不造与凭证不同步的第二真值源）；
- 不学 `OPENING` 用 `biz_id=0`：那是「账套级一辈子一张」的哨兵，折旧是每期一张，全用 0 第二个月就撞索引。

### C5 反计提 = **逻辑删除折旧行 + 逻辑删除凭证**，不是置 VOID

与 M33 反结转同一条坑：`uk_fin_voucher_biz` 是 `WHERE deleted = FALSE` 的部分索引，把凭证置 `VOID`（不删行）会占住索引位，重新计提直接 `DuplicateKeyException`。

反计提的三个守卫：
1. 只能反**最近一个已计提期间**（`max(period)`），不能跳着反；
2. 该期间必须仍 `OPEN`（已关账的月份不许动账）；
3. 反向回滚：逐行减回 `fin_asset.accumulated_depreciation`，重算 `net_book_value`，把卡片状态保持 `IN_USE`。

### C6 处置只做**报废**，不做出售

报废凭证（净值转营业外支出）：

```
借 1602 累计折旧   （该资产已提全额）
借 6711 营业外支出 （账面净值）
贷 1601 固定资产   （原值）
```

`biz_type='ASSET_DISPOSAL'`、`biz_id = fin_asset.id`（**一台资产只能处置一次**，天然唯一）。

**不做出售**：出售要处理售价、增值税销项、营业外收入/支出差额，还牵出「固定资产清理」过渡科目（`1606`）。这是一整套独立流程，本期不做；报废是本项目中小企业场景里真实发生的那个动作（设备坏了、超期淘汰）。

### C7 资产负债表加一行「固定资产」= `1601 + 1602`，**零特殊代码**

`FinanceService.subjectBalance` 的 `balance` 是按科目 `category` 方向给的符号：1602 是 `ASSET` 类，贷方余额表现为**负数**。所以 `1601`（借）+ `1602`（负）相加恰好就是净值——与「货币资金 = 1001 + 1002」完全同一个模式：

```java
new RowDef(ASSET, "固定资产", List.of("1601", "1602"), false)
```

**不需要为「备抵科目要相减」写任何特判**。同时因为 `sumByCategory(ASSET)` 是按整类科目求和，明细行与合计行会同步变化，不会破坏平衡校验。

### C8 只有「启用」才记购入凭证

卡片新建是 `DRAFT`（登记态，可改可删，不记账）；`POST /finance/assets/{id}/activate` 才：
- 校验 `in_service_date`、原值、年限；
- 算残值 / 月折旧额 / 净值，落卡片；
- `status='IN_USE'`；
- 生成购入凭证 借 `1601` 贷 `1002 银行存款`（`biz_type='ASSET_ACQUISITION'`、`biz_id=asset.id`）。

**为什么不在新建时直接记账**：资产卡片常「先建档、后验收」，未验收就入账会虚增资产；先记 DRAFT 让人能反复改购置价与年限，启用是一次性动作。

**购入贷方固定 `1002`**：银行付款是中小企业买设备的主要方式。要支持「挂应付（2202）/ 其他货币资金」，得先有「取得方式 → 贷方科目」映射，本期不做，`acquire_type` 只作描述字段。

---

## 3. 改动清单

### 3.1 迁移 `V49__fixed_asset.sql`

**表 1：`fin_asset`（继承 `BaseEntity`：`id` / `tenant_id` / `doc_no` / `status` / `version` / 审计 / `deleted` / `remark`）**

| 列 | 类型 | 说明 |
|---|---|---|
| `asset_name` | `VARCHAR(200) NOT NULL` | 资产名称 |
| `asset_category` | `VARCHAR(32) NOT NULL` | `HOUSE`/`MACHINE`/`VEHICLE`/`ELECTRONIC`/`FURNITURE`/`OTHER` |
| `spec` | `VARCHAR(200)` | 规格型号 |
| `dept_id` | `BIGINT` | 使用部门 id（可空） |
| `dept_name` | `VARCHAR(100)` | 部门名称快照（前端从 `/system/orgs` 选，finance 不依赖 system） |
| `location` | `VARCHAR(200)` | 存放地点 |
| `acquire_type` | `VARCHAR(32) NOT NULL` | `PURCHASE`/`SELF_BUILT`/`INVEST`/`DONATE`（C8：仅描述） |
| `acquire_date` | `DATE NOT NULL` | 取得日期 |
| `in_service_date` | `DATE` | 启用日期（启用时写入） |
| `original_value` | `DECIMAL(18,4) NOT NULL` | 原值 |
| `residual_rate` | `DECIMAL(8,4) NOT NULL DEFAULT 0.0500` | 残值率（0~1） |
| `residual_value` | `DECIMAL(18,4)` | 残值（启用时算） |
| `useful_life_months` | `INT NOT NULL` | 使用月数 |
| `depreciation_method` | `VARCHAR(32) NOT NULL DEFAULT 'STRAIGHT_LINE'` | 折旧方法（只允许直线法） |
| `monthly_depreciation` | `DECIMAL(18,4)` | 月折旧额（启用时算） |
| `accumulated_depreciation` | `DECIMAL(18,4) NOT NULL DEFAULT 0` | 累计折旧 |
| `net_book_value` | `DECIMAL(18,4)` | 净值（启用时 = 原值，计提后递减） |
| `supplier_id` | `BIGINT` | 供应商 id（可空） |
| `supplier_name` | `VARCHAR(200)` | 供应商名称快照 |
| `voucher_no` | `VARCHAR(40)` | 购入凭证号（展示用快照） |
| `disposal_date` | `DATE` | 处置日期 |
| `disposal_type` | `VARCHAR(32)` | 本期只 `SCRAP` |
| `disposal_voucher_no` | `VARCHAR(40)` | 处置凭证号（展示用快照） |
| `external_no` | `VARCHAR(64)` | 对接映射位 |

索引：`uk_fin_asset_doc_no (tenant_id, doc_no) WHERE deleted = FALSE`、`idx_fin_asset_status (tenant_id, status)`、`idx_fin_asset_category (tenant_id, asset_category)`。

**表 2：`fin_asset_depreciation`（继承 `BaseEntity`，`status` 固定 `POSTED`，`doc_no` = `{资产编号}-{期间}`）**

| 列 | 类型 | 说明 |
|---|---|---|
| `asset_id` | `BIGINT NOT NULL` | 资产 id |
| `asset_doc_no` | `VARCHAR(40) NOT NULL` | 资产编号快照 |
| `asset_name` | `VARCHAR(200) NOT NULL` | 资产名称快照 |
| `period` | `VARCHAR(7) NOT NULL` | `yyyy-MM` |
| `depreciation_amount` | `DECIMAL(18,4) NOT NULL` | 本期折旧额 |
| `accumulated_after` | `DECIMAL(18,4) NOT NULL` | 计提后累计折旧 |
| `net_book_value_after` | `DECIMAL(18,4) NOT NULL` | 计提后净值 |
| `voucher_no` | `VARCHAR(40)` | 凭证号快照 |

唯一索引：`uk_fin_asset_dep_period (tenant_id, asset_id, period) WHERE deleted = FALSE`。

**科目种子（4 个，`WHERE NOT EXISTS` 兜重复）**

| code | name | category | 现金流归类 |
|---|---|---|---|
| `1601` | 固定资产 | ASSET | INVESTING |
| `1602` | 累计折旧 | ASSET | INVESTING |
| `6602` | 管理费用 | EXPENSE | OPERATING |
| `6711` | 营业外支出 | EXPENSE | OPERATING |

（`1602`/`6602`/`6711` 的现金流归类实际不参与计算——折旧与报废凭证没有现金分录，M36 的 `cashNet=0 整张跳过`。填上是为了「非现金科目都有归类」这条一致性，避免将来加现金对手科目时漏配。）

**权限种子（`sys_permission` max id 现为 136，新占 137~140，parent 均 `100` 财务管理）**

| id | parent | code | type | 用途 |
|---|---|---|---|---|
| 137 | 100 | `fin:asset` | MENU `finance/assets` | 菜单 + 台账查询 |
| 138 | 137 | `fin:asset:write` | BUTTON | 新建/修改/删除卡片、启用 |
| 139 | 137 | `fin:asset:depreciate` | BUTTON | 计提折旧 / 反计提 |
| 140 | 137 | `fin:asset:dispose` | BUTTON | 报废处置 |

### 3.2 后端（`yichen-erp-finance`）

新增：
- `entity/FinAsset.java`、`entity/FinAssetDepreciation.java`
- `mapper/FinAssetMapper.java`（含 `selectMaxDocNoIncludeDeleted`，自定义 `@Select`，**不手写 tenant_id**）、`mapper/FinAssetDepreciationMapper.java`
- `dto/AssetRequest.java`（新建/修改）、`AssetView.java`（列表行，含 `depreciatedMonths` / `remainingMonths` 计算字段）、`AssetDetailView.java`（卡片 + 折旧明细）、`DepreciationRunResult.java`（本期台数、金额、凭证号、跳过数）、`DepreciationRollbackResult.java`、`AssetSummaryView.java`（按类别/部门汇总）
- `service/FixedAssetService.java`、`controller/FinAssetController.java`

改动：
- `BalanceSheetService.ROWS` 加「固定资产」行（C7，一行代码）
- `FinanceService` 的 `BIZ_TYPE_*` 常量区加 `ASSET_ACQUISITION` / `ASSET_DEPRECIATION` / `ASSET_DISPOSAL` 三个常量（**不进** `PERIOD_CLOSED_EXEMPT`，这三类都必须落未关账期间）

### 3.3 前端（`yichen-erp-ui`）

- `api/finance.ts`：`listAssets` / `getAsset` / `createAsset` / `updateAsset` / `deleteAsset` / `activateAsset` / `runDepreciation` / `rollbackDepreciation` / `listDepreciation` / `disposeAsset` / `assetSummary`
- `views/finance/FixedAsset.vue`（新页）
- `router`：`/finance/assets`，`meta.permission = 'fin:asset'`
- `views/layout/Index.vue` 的 `menus` 财务段加 `{ path: '/finance/assets', title: '固定资产', permission: 'fin:asset' }`（**坑：只加路由不加 menus，页面能直连进但侧边栏没入口**）

---

## 4. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/finance/assets` | `fin:asset` | 分页；筛选 `keyword` / `assetCategory` / `status` / `deptId` |
| GET | `/finance/assets/{id}` | `fin:asset` | 卡片 + 折旧明细（按期间倒序） |
| POST | `/finance/assets` | `fin:asset:write` | 新建（DRAFT，不记账） |
| PUT | `/finance/assets/{id}` | `fin:asset:write` | 修改（仅 DRAFT） |
| DELETE | `/finance/assets/{id}` | `fin:asset:write` | 删除（仅 DRAFT） |
| POST | `/finance/assets/{id}/activate` | `fin:asset:write` | 启用 + 购入凭证 |
| POST | `/finance/assets/depreciation?period=2026-11` | `fin:asset:depreciate` | 计提本期折旧 |
| POST | `/finance/assets/depreciation/rollback?period=2026-11` | `fin:asset:depreciate` | 反计提 |
| GET | `/finance/assets/depreciation?period=2026-11` | `fin:asset` | 某期折旧清单 |
| POST | `/finance/assets/{id}/dispose` | `fin:asset:dispose` | 报废处置 |
| GET | `/finance/assets/summary` | `fin:asset` | 按类别 / 部门汇总（原值、累计折旧、净值） |

---

## 5. 实现要点

1. **凭证失败必须整批回滚**：`runDepreciation` 全程 `@Transactional`，`financeService.post` 抛 `30004`（期间已关账）时，已插的折旧行与卡片累计折旧全部回滚，返回错误而不是「提了一半」。
2. **欠期必须拦住**：计提某期前，校验该资产从「启用日期所在期」到「目标期的上一期」是否每期都有折旧行；缺期直接 `10001「资产 FA… 尚有未计提期间 2026-01、2026-02，请先补提前期」`。**不自动补齐**——自动补会一次生成多张凭证，用户看不出账是怎么来的。
3. **已提满跳过而非报错**：`remaining <= 0` 的资产不进本期清单（正常到期），结果里计入 `skippedFullyDepreciated`。
4. **幂等**：本期已有折旧行的资产直接排除；整期重复计提返回「0 台」并说明（不是报错）。
5. **尾差补到最后一期**：`amount = min(monthly, remaining)`，保证 `accumulated_final = original − residual`。
6. **处置不强制补提**，但返回 `pendingPeriods` 提示「尚有 N 期未计提，按当前账面净值处置」；前端确认框必须显示这句话（不静默）。
7. **处置先后校验**：`status` 必须 `IN_USE`；已 `DISPOSED` 拒绝；`disposal_date` 不得早于 `in_service_date`。
8. **卡片启用后禁改**：`original_value` / `useful_life_months` / `residual_rate` / `asset_category` 在 `IN_USE` 后一律拒绝修改（要改就走「报废 + 重新登记」），报 `10001` 并说明原因。
9. **单据号生成走 `selectMaxDocNoIncludeDeleted`**（坑 17：逻辑删除会让 max 回退撞唯一索引）。编号格式 `FA` + `yyyyMMdd` + 3 位流水，与 PO/RK/YS 一致。
10. **列表回填划算字段不做 N+1**：`depreciatedMonths` = 已有折旧行数，`remainingMonths` = `useful_life_months − depreciatedMonths`，一次 `group by asset_id count(*)` 批量取。

---

## 6. 自审

**Q1 为什么不建资产类别主数据表？将来接入 SAP 怎么办？**
A：见 C1。中小企业的类别是枚举，不是可配置数据；建表的唯一价值是「一类统一默认年限/科目」，但折旧费用科目本项目统一 `6602`，年限在卡片上填一次也不费事。对接 SAP 时 `asset_category` 直接映射 `ANLA-ANLKL`，不需要加表。

**Q2 `biz_id = yyyyMM` 会不会和别的 bizType 撞？**
A：不会。`uk_fin_voucher_biz` 是 `(tenant_id, biz_type, biz_id)` 三元组，`ASSET_DEPRECIATION + 202612` 这个组合只有月度折旧会用。真正要小心的是**同一 bizType 内部的语义一致性**：`ASSET_ACQUISITION` / `ASSET_DISPOSAL` 用 `asset.id`（一台一张），`ASSET_DEPRECIATION` 用 `yyyyMM`（一期一张）——两者混用才会出问题，已在常量注释里写清。

**Q3 折旧凭证汇总一行，财务上说得过去吗？**
A：说得过去但要注意局限。汇总一行的代价是**无法从凭证反查「哪些部门承担了多少折旧」**——凭证备注只写台数和总额，部门维度要去 `fin_asset_depreciation` 明细表按 `asset.dept_id` 聚。这对中小企业够用（折旧明细表就是这个用途），但比 SAP 的「按成本中心分摊折旧」粗一档。已在 C4 明确标为简化。

**Q4 除不尽怎么保证最后净值等于残值？**
A：`amount = min(monthly_depreciation, remaining)`，`remaining = (原值 − 残值) − 已提累计`。例：原值 1000、残值 100、7 个月 → 月额 128.5714，前 6 期共 771.4284，第 7 期 `remaining = 128.5716 > 128.5714` 所以按 128.5714 提……这里**会差 0.0002**！

   —— 修正：最后一期必须判断「本期之后是否到期」，到期则直接取 `remaining` 而不是 `min`。实现上：`isLastPeriod = (已提月数 + 1 >= useful_life_months)`，`amount = isLastPeriod ? remaining : min(monthly, remaining)`。这条要写进测试（Q4 的用例就是 `1000 / 100 / 7` 验证 7 期后累计恰好 900.0000）。

**Q5 启用日期在过去（1 月启用，6 月才第一次计提）怎么办？**
A：见实现要点 2——**拦住并列出缺期，让人按顺序补**，不自动补齐。理由：一次点击生成 5 张凭证，凭证日期各不相同，用户会不知道账从哪来；按月补虽然点 5 次，但每张凭证都对得上一个具体月份。

**Q6 反计提能连反两个月吗？**
A：不能，只能反**最近一期**（C5）。反完 11 月再反 10 月是两次独立操作，中间没有任何「反计提也必须连续」的额外限制——因为反完 11 月后，10 月自然成了最近的已计提期。

**Q7 处置为什么不扣「当月照提折旧」？**
A：中国准则「当月减少的固定资产当月照提、下月起不提」。严格做法是处置前要求把处置当月也提完。本期**不强制**（见实现要点 6），只在返回值里提示未提期数。理由：中小企业报废常常是「设备已经拉走了才来记账」，强拦会让人绕过系统手工做凭证，反而更失真。这条取舍写进文档，将来若要严起来，把「提示」改成「拦截」即可。

**Q8 资产负债表加行会不会破平衡？**
A：不会。`sumByCategory(ASSET)` 本来就已把 1601/1602 算进资产合计（只是原先没有明细行展示，会落进 `unmapped[]`）。加行后明细行 = 1601 + 1602（1602 为负数），与合计口径一致。**验证点**：M35-A 的 `BalanceSheetTest` 8 例必须仍全绿，且 `unmapped` 里不再出现 1601/1602。

**Q9 折旧凭证会不会污染现金流量表和利润表？**
A：现金流量表不会——M36 的规则是「凭证内没有现金科目则 `cashNet=0` 整张跳过」，折旧凭证只有 6602/1602。利润表会**正确计入**：6602 是 EXPENSE，`profitReport` 按 `category IN (INCOME, EXPENSE)` 汇总，折旧进管理费用本来就是它的归宿。

**Q10 资产卡片入库前能不能改原值？**
A：能，`DRAFT` 状态随便改。`IN_USE` 后禁止（实现要点 8）。这条限制会让「当初录错原值」很难修——但允许改会连带改月折旧额、已提折旧、已出报表，是更大的坑。想修就报废重登记，账上留痕。

**Q11 同一期重复点「计提」会怎样？**
A：返回 0 台（幂等，见实现要点 4），不报错。因为「本月已经提过」是正常状态，不是错误；报错会让人以为系统坏了。

**Q12 期初余额里有 1601 怎么办？**
A：M34 期初余额允许 `ASSET` 类科目，所以账套启用时可以直接录「1601 固定资产 20 万 / 1602 累计折旧 4 万」。此时 `fin_asset` 卡片是空的（历史资产不入卡片）——**这是允许的**，资产负债表按科目余额出数不依赖卡片。但会有一个后果：这类历史资产**无法通过本模块计提折旧**，只能继续手工做凭证。文档要写清这条（`docs/opening-balance-design.md` 的读者会问）。

**Q13 前端「计提」按钮默认期间？**
A：默认**上个月**（`yyyy-MM` 减一月）。会计惯例是「月初提上月折旧」，默认当月会让人在 12 月 3 日提 12 月的折旧，账期错位。

**Q14 需要给 MES 或开放平台暴露接口吗？**
A：不需要。固定资产是纯财务对象，MES 不关心；将来要对外（比如资产盘点设备扫码）再单独设计，本期不做。

---

## 7. 测试计划（`FixedAssetTest`，14 例）

| # | 用例 | 断言要点 |
|---|---|---|
| 1 | 新建卡片 | DRAFT、`doc_no` 以 `FA` 开头、原值/年限落库、`monthly_depreciation` 仍为 null |
| 2 | 启用 | 残值 = 原值×残值率、月折旧额 4 位、净值 = 原值、`status='IN_USE'`、购入凭证 借1601 贷1002 |
| 3 | 启用幂等 | 二次 enable 抛 `30002`（状态不对）或直接返回原凭证，不生成第二张 |
| 4 | IN_USE 后改原值 | `10001`，且库里原值未变 |
| 5 | 计提一个月 | 折旧行 1 条、凭证 1 张、`accumulated` = 月额、`net` = 原值 − 月额 |
| 6 | **尾差** | 原值 1000 / 残值率 0.1 / 7 期 → 提满 7 期后累计 **恰好 900.0000**、净值 **100.0000** |
| 7 | 重复计提 | 第二次返回 0 台，折旧行仍 1 条、凭证仍 1 张 |
| 8 | 已提满 | 提满后再计提，该资产不进清单 |
| 9 | 反计提 | 折旧行逻辑删除、凭证逻辑删除、`accumulated` 归 0、`net` 回原值 |
| 10 | 反计提后重提 | 不撞 `uk_fin_voucher_biz`，凭证号正常递增 |
| 11 | 处置 | 借1602（已提全额）+ 借6711（净值）贷1601（原值），借贷平衡；`status='DISPOSED'` |
| 12 | 处置后计提 / 修改 | 都不进清单 / 报 `10001` |
| 13 | 期间已关账计提 | `30004`，且**折旧行 0 条、卡片累计折旧未变**（整批回滚） |
| 14 | 欠期拦截 | 资产 1 月启用，直接提 3 月 → `10001` 且 message 含 `2026-01`、`2026-02` |

**回归**：`BalanceSheetTest` 8 例（C7 加行）、`CashFlowTest` 10 例（折旧不进现金流）、`ProfitTransferTest` 8 例（6602 进损益）、`FinPeriodCloseTest` 7 例（关账拦截）。

---

## 8. 不做

- 双倍余额递减法 / 年数总和法 / 工作量法（C2 只做直线法）
- 资产出售（要增值税销项 + 固定资产清理过渡科目，C6）
- 资产变动：启用后改原值 / 改年限 / 改残值率（实现要点 8）；追加投资、改良支出资本化
- 资产转移（跨部门/跨地点调拨）、资产盘点单
- 资产减值准备（`1603`）、在建工程转固（`1604`→`1601`）
- 按部门/成本中心分摊折旧费用（C4 的简化，要做得先有「部门→费用科目」映射）
- 资产卡片与采购订单/发票的自动关联（本期只留 `supplier_id` / `external_no` 手工填）
- 税会差异（税法折旧年限 vs 会计年限的两套台账）
- 资产台账导出 Excel / 条码打印

---

## 9. 交付记录（2026-12-21）

### 9.1 改动文件

**新增（后端）**
- `yichen-erp-admin/src/main/resources/db/migration/V49__fixed_asset.sql`：`fin_asset` / `fin_asset_depreciation` 两张表、4 个科目种子（id 12~15 / `tenant_id=1`）、4 个权限（137~140）、ADMIN 授权
- `yichen-erp-finance/.../entity/FinAsset.java` / `FinAssetDepreciation.java`
- `yichen-erp-finance/.../mapper/FinAssetMapper.java`（含 `selectMaxDocNoIncludeDeleted`）/ `FinAssetDepreciationMapper.java`（刻意为空）
- `yichen-erp-finance/.../dto/AssetRequest.java` / `AssetDetailView.java` / `DepreciationRunResult.java` / `DepreciationRollbackResult.java` / `AssetSummaryView.java`
- `yichen-erp-finance/.../service/FixedAssetService.java`
- `yichen-erp-finance/.../controller/FinAssetController.java`
- `yichen-erp-admin/src/test/java/com/yichen/FixedAssetTest.java`（17 例）

**新增（前端）**
- `yichen-erp-ui/src/views/finance/FixedAsset.vue`
- `docs/images/m39-assets.png` / `docs/images/m39-depreciation.png`

**修改**
- `FinanceService`：加 `BIZ_TYPE_ASSET_ACQUISITION` / `BIZ_TYPE_ASSET_DEPRECIATION` / `BIZ_TYPE_ASSET_DISPOSAL` 三个常量
- `BalanceSheetService.ROWS`：资产段加「固定资产」行（`1601 + 1602`）
- `BalanceSheetTest`：行数断言 11 → 12（加行的预期回归）
- `yichen-erp-ui/src/api/finance.ts`：11 个方法 + 6 个类型
- `yichen-erp-ui/src/router/index.ts` + `views/layout/Index.vue`：`/finance/assets` 路由与侧边栏入口

### 9.2 与设计的偏离（都是实现时发现、已修）

| # | 设计原文 | 实际做法 | 原因 |
|---|---|---|---|
| 1 | 尾差靠 `min(月额, 剩余)` | 末期为 `isLastPeriod ? remaining : min(monthly, remaining)` | 原值 1000 / 残值 100 / 7 期时提满只有 899.9998，0.0002 永远挂账（自审时已改，实现确认） |
| 2 | 反计提只校验「最近一期 + 期间未关账」 | 追加：该期含已报废资产则拒绝（`30002` 并点名） | 报废凭证已把当时的累计折旧定格进 1602，反计提会让卡片与凭证不符（自审 Q15） |
| 3 | 报废分录固定三行 | 累计折旧为 0 时不出 1602 行 | `FinanceService.post` 要求每条分录恰好一个正数金额，0 元行会被拒 |
| 4 | `pendingPeriods` 提示 | 改为 `pendingDepreciationMonths` 计数，含处置当月 | 前端只需一句「尚有 N 个月未计提」，不需要期间列表（本版不追补） |

### 9.3 测试

`FixedAssetTest` **17 例全绿**（设计计划 14 例 + 反计提非最近一期 + 已报废期间反计提 + 台账汇总）。
回归：`BalanceSheetTest` 8（含行数 11→12）、`CashFlowTest` 10、`ProfitTransferTest` 8、`FinPeriodCloseTest` 7 —— 全部通过。
全量：**45 个测试类 321 例**。

### 9.4 真机验收

真机 2026-12 已关账 + 已结转 + 已年结，因此启用与计提都落在 **2026-11**（`OPEN`）。

| 步骤 | 结果 |
|---|---|
| 建卡 A 数控车床 12000 / 残值率 5% / 24 期 | `FA20261221-001`，`DRAFT`，`monthly_depreciation` 为空 |
| 启用 A（2026-11-15） | 残值 600、月额 475、净值 12000、凭证 `PZ20261221-033`（借 1601 12000 / 贷 1002 12000） |
| 建卡 B 办公电脑 6000 / 0 / 12 期 + 启用（2026-11-10） | 月额 500、凭证 `PZ20261221-034` |
| 计提 2026-11 | 2 台 975、凭证 `PZ20261221-035`（借 6602 975 / 贷 1602 975），`biz_id=202611` |
| 重复计提 2026-11 | 0 台，`skippedAlreadyDone=2`，凭证仍 1 张 |
| 反计提 2026-11 → 重提 | 凭证 `PZ20261221-036` 正常生成，不撞 `uk_fin_voucher_biz` |
| 报废 A（2026-11-28） | 凭证 `PZ20261221-037`：借 1602 475 + 借 6711 11525 / 贷 1601 12000 |
| 资产负债表 2026-11-30 | 固定资产 17025（报废前）→ 5500（报废后），`diff=0`、`balanced=true` |
| 12 月计提 | `30004 期间 2026-12 已关账` |
| 直接提 2027-01 | `10001 存在未计提的前期…缺 2026-12` |
| 报废后再反计提 11 月 | `30002 该期折旧含已报废资产（FA20261221-001）…` |

### 9.5 浏览器回归

`e2e/m39-check.mjs` **36 项全 OK、0 控制台错误**：侧边栏入口、4 个汇总指标（1 台 / 6000 / 500 / 5500）、分类卡只统计在用、表格 2 行与状态标签、在用行「1 / 12 个月」进度、新建表单 5 个必填项与月额公式提示、折旧弹窗默认上月 2026-11 且列 2 行合计 975、明细抽屉折旧记录与购入凭证、报废按钮只在在用行出现、状态下拉三项。

### 9.6 已知缝隙

M34 期初余额里录的 `1601` 不进本模块的卡片（历史资产没有卡片就没有月折旧额可提），资产负债表按科目余额出数不受影响。将来要支持历史资产，需要一条「按余额倒推建卡」的迁移工具，本版不做。

