# M56 库存流水记账口径三分（已记账 / 不记账·中性 / 应记未记）+ 记账范围自检

> 结论先说：**调拨（`TRANSFER_IN/OUT`）与六种库存状态转移（`*_TO_*`）本来就不该出凭证**。
> 它们在同一物料上成对出现、金额一正一负、合计恒为 0——仓库之间搬货、质量状态换桶，存货总额一分没变。
> SAP 里 311/312（库存转储）、321/322（质检→非限制）都**不产生 FI 凭证**，只是 IM 层面的移动。
> 所以本条里程碑不是「补两笔凭证」，而是把这两类从「未记账业务」里**摘出来单独成桶**，
> 让估值对账页不再永久挂着一笔假缺口，并顺手把「哪种流水该记账」这件事从三处散落的口头约定收成一份清单。

## 1. 现状与问题

`InventoryCostService.valuation()` 现在把库存流水按「在不在 `BOOKED_TRANS_TYPES` 里」分成两类：

```
businessAmount = totalAmount − openingInvAmount       // 本期业务金额
unbookedAmount = businessAmount − bookedAmount        // 「还没进总账的部分」
```

`BOOKED_TRANS_TYPES`（`InventoryCostMapper`）目前是：

```
PUR_IN, PUR_RET, SALE_OUT, SALE_RET, COST_ADJ, MES_IN, MES_OUT, CHECK_IN, CHECK_OUT, OTHER_IN, OTHER_OUT
```

于是调拨与状态转移落进 `unbookedAmount`。三个具体后果：

1. **报表长期显示一笔永远消不掉的「未记账金额」**。真机账套里做过几次调拨之后，这个数字就再也回不到 0，
   财务每次打开估值页都要重新判断「这笔是不是漏账」——而它其实是结构性的、恒为 0 的一对。
2. **`bookedVariance` 的解释成本被抬高**。真正要对账的差异是对的，但旁边挂着一个同样大的「未记账」，
   看的人第一反应是「先把这个补掉」。
3. **「哪种流水该记账」没有单一出处**。判断散在三处：SQL 白名单常量、各业务的 poster 类、
   AGENTS.md 的文字约定。M39/M41/M42 三次「补记账」都是先漏了白名单或先漏了取数，才在真机上发现
   （坑 39/40/47）。下一次新增移动类型（例如跨组织调拨、报废出库）还会重演一次。

## 2. 对标

| 系统 | 做法 | 对本设计的含义 |
|------|------|----------------|
| SAP MM/FI | 移动类型决定是否产生 FI 凭证：311/312 转储、321/322 状态转移都不产生；只有涉及价值的移动（101/201/261/551…）才过账 | 中性类型是**标准做法**，不是省事 |
| SAP 期末对账 | MM 期间与 FI 期间分别结账，用 MB5L/MM 与 FI 的差异表找**没传到 FI 的移动** | 「应记未记」是独立口径，不能与「本就不记」混在一起 |
| Oracle EBS | 库存组织内 Transfer 不产生分配/GL；只有 `Transaction Type` 上勾了 `Costed` 才进成本 | 类型级配置决定记账，与我们的白名单同构 |
| 用友/金蝶 | 调拨单「不生成凭证」是单据模板上的固定选项，状态转换单同理 | 业务用户视角：调拨本来就不该有凭证 |

所以我们的方向是「把口径写清并可视化」，而不是「给调拨补凭证」。

## 3. 决策

### D1 三桶，不是两桶

| 桶 | 含义 | 类型 |
|----|------|------|
| `BOOKED` | 已记账，总账有对应凭证 | 现有 11 类 |
| `NEUTRAL` | **不记账**，成对出现、净额恒 0 | `TRANSFER_IN`、`TRANSFER_OUT`、`UN_TO_QC`、`UN_TO_BLOCK`、`QC_TO_UN`、`QC_TO_BLOCK`、`BLOCK_TO_UN`、`BLOCK_TO_QC` |
| `UNBOOKED` | 应记账但还没记（含**未登记的新类型**） | 其余全部 |

**未登记类型一律算 `UNBOOKED`，绝不默认 `NEUTRAL`**：默认「不记账」会把真的漏账静默隐藏；
默认「未记账」只是让报表难看，方向是安全的（与坑 65「风控默认放行」相反——那是放行侧，这是记账侧）。

### D2 恒等式改成三段自证

```
businessAmount = bookedAmount + unbookedAmount + neutralAmount
```

三个数都由 SQL 一次算出（`booked_amount / neutral_amount` 两列 + 总额），Java 侧只做加总与断言，
**不允许**用「总额减两项」倒挤任何一个桶（倒挤等于把校验目标当输入，坑 73 的同型问题）。

### D3 对账判定公式不动

`variance` 与 `bookedVariance` 保持原样。中性对在同一物料上净额为 0，进不进 `variance` 结果都一样；
不动公式 = 不给这次改动引入新的口径风险。`balanced` 仍只看 `bookedVariance`。

### D4 分类只有一个出处：`TransTypeScope`

新增 `report/support/TransTypeScope`：

- `BOOKED_TYPES`（有序集合）、`NEUTRAL_TYPES`、`LABELS`（类型 → 中文名，坑 39 要求所有展示路径都认新码）；
- `scopeOf(type)` → `BOOKED / NEUTRAL / UNBOOKED`；
- SQL 用的 `'A','B',...` 字符串常量由这三个集合拼出来，Mapper 的 `@Select` 直接引用**编译期常量**，
  不再各自手写一份列表；
- 明细账/估值行/自检三处的中文名统一走 `LABELS`。

放在 `report` 模块而不是 `common`：只有报表侧需要「分类」，业务侧只负责写对 `trans_type`；
将来 inventory 要用中文名，再把 `LABELS` 上提到 `common`（不提前抽象）。

### D5 自检接口：让下一次「忘了登记」立刻可见

`GET /api/v1/reports/inventory/trans-scope?from=&to=`

返回按 `trans_type` 聚合的：笔数、数量、金额、`scope`、中文名、`registered`（是否已登记）。
再给汇总：`bookedAmount / neutralAmount / unbookedAmount / unknownTypes[] / neutralNetCheck`。

- `unknownTypes` 非空 → 页面黄条：「有 N 种流水类型没登记记账口径，已按『应记未记』处理」；
- `neutralNetCheck` = 中性类型全期间的净额，应为 0；非 0 → 说明某一侧被改坏（例如调拨只扣不加、
  或 `TRANSFER_IN` 用了不同的单价），黄条点明「中性流水净额不为 0，请查调拨/状态转移」。

这是**机制**而不是报表：以后新增移动类型，忘登记就会在这里露头，不用等真机对账时才发现。

### D6 按仓库过滤时中性对会分到两行（已知且必须写在页面上）

调拨的一对腿分属两个仓库，`warehouseId` 过滤后每一行只看到自己那一侧，净额自然不为 0。
所以：

- **全仓视图**的中性净额才是判定依据；
- 自检接口在带 `warehouseId` 时把 `neutralNetCheck` 标为 `null` 并附说明，**不给出一个会被误读的数字**；
- 估值页的说明里写清「按仓库看，调拨的一侧会落在这里，全仓口径才为 0」。

### D7 0 金额不特殊处理，但不是「跳过」

无成本物料（成本单价为 0）的调拨金额为 0，`neutralAmount` 自然为 0，不影响任何等式。
这里**不需要**像补账那样单列 `skippedZeroAmount`——那一套是为了「补了几张凭证」的计数，这里没有凭证。

## 4. 后端改动

| 文件 | 改动 |
|------|------|
| `report/support/TransTypeScope.java` | **新增**：三集合 + `LABELS` + `scopeOf` + 拼 SQL 的常量 |
| `report/mapper/InventoryCostMapper.java` | 白名单常量改为引用 `TransTypeScope`；`selectOpening`/`selectValuation` 增加 `neutral_amount` 聚合列 |
| `report/dto/ValuationResponse.java` | 增加 `neutralAmount`；`note` 重写为三分口径 |
| `report/service/InventoryCostService.java` | 三段汇总 + 恒等式断言（不平抛 10005 而不是静默）；`unbookedAmount` 改按 `UNBOOKED` 桶计算 |
| `report/mapper/InventoryCostMapper.java` | **新增** `selectTransScope(from,to,warehouseId)`：`GROUP BY trans_type` |
| `report/dto/TransScopeResponse.java` + `TransScopeRow.java` | **新增** 自检结果 |
| `report/service/TransScopeService.java` | **新增**：分类标注、`unknownTypes`、`neutralNetCheck` |
| `report/controller/InventoryCostController.java` | **新增** `GET /reports/inventory/trans-scope` |

**无数据库迁移**（不新增表/列）。权限沿用 `report:inventory-cost`（M40 已种），不新增菜单。

## 5. 前端改动

`yichen-erp-ui/src/views/report/InventoryCost.vue`：

1. 汇总条加一格「不记账·净额0」`neutralAmount`，与「已记账 / 未记账」并列；
2. 右上「记账范围自检」按钮 → 抽屉：表格（类型 / 中文名 / 口径 / 笔数 / 金额），
   未登记类型整行标黄、`unknownTypes` 摘要条；
3. 页面 `note` 跟着后端 `note` 走（不前端硬编码口径），仓库过滤时追加 D6 的说明。

`api/report.ts` 加 `transScope(params)`。

## 6. 测试（12 例，`TransScopeTest`）

| # | 用例 | 断言要点 |
|---|------|----------|
| 1 | 调拨后中性桶 | `neutralAmount` 绝对值 = 调拨金额；`unbookedAmount` 不含它 |
| 2 | 状态转移后中性桶 | 同上（`UN_TO_QC` 一对） |
| 3 | 三段恒等式 | `businessAmount == booked + unbooked + neutral` |
| 4 | 中性净额全仓为 0 | 调拨 + 状态转移后 `selectTransScope` 的 `neutralNetCheck == 0` |
| 5 | 判定公式不受影响 | 有中性流水与无中性流水时 `bookedVariance` 相同、`balanced` 不变 |
| 6 | 自检列出全部类型 | 出现过的每一种 `trans_type` 都在结果里且 `scope` 正确 |
| 7 | 未登记类型归 `UNBOOKED` | 直插一条 `FOO_IN` → `unknownTypes=[FOO_IN]` 且计入 `unbookedAmount` |
| 8 | 期初不进中性/未记账 | 有 `OPENING_IN` 时它只进 `openingInvAmount` |
| 9 | 物料过滤仍三分 | `materialId` 过滤后三段恒等式仍成立 |
| 10 | 仓库过滤口径 | 两仓各查一次，两行 `neutralAmount` 互为相反数；`neutralNetCheck == null` |
| 11 | 0 成本调拨 | 物料无成本价时 `neutralAmount == 0`，不出现 `NaN`/`null` |
| 12 | 中文名齐全 | `LABELS` 覆盖 `BOOKED_TYPES ∪ NEUTRAL_TYPES`，无原始码透出（防坑 39） |

## 7. 自审 Q&A

**Q1 `neutralAmount` 会不会掩盖真的漏账？**
不会：`unbookedAmount` 仍按「不在任何已登记集合里」计算；只有显式登记进 `NEUTRAL_TYPES` 的码才被摘出去，
而这份清单是**封闭枚举**（8 个码），新增码默认落在 `UNBOOKED`。

**Q2 为什么不干脆让调拨出凭证，把数字做成 0？**
那会造出「借 1405 / 贷 1405」的同科目对冲凭证，总账不产生任何信息，却让 1405 的明细账翻倍、期末结账变慢，
并且与 SAP/Oracle 的标准行为相反。数字要清零只能靠「本来就不该记」这个事实，不能靠凭证凑。

**Q3 状态转移里 `QC_TO_BLOCK`（质检→冻结）在别的系统要记跌价准备，我们为什么也不记？**
跌价准备（存货跌价）是期末按成本与可变现净值孰低**计提**的业务，不是「换个库存状态」这个动作的后果。
本期不做，见 §8。

**Q4 `unknownTypes` 用 `UNBOOKED` 兜底，会不会让报表又变成长期不平？**
会显示「未记账」，但自检抽屉同时点名是哪个码——用户能一眼看到「这是新类型没登记」，而不是面对一个无主的数字。

**Q5 恒等式不平为什么抛 10005 而不是静默？**
三段金额都来自同一次查询的两个聚合列，不平只可能是代码写错（例如漏加一个桶）。
这种错必须当场炸，否则报表会带着错的数字继续被人引用——与坑 65「报表算错就分叉」相反，这里是「算错就停」。

**Q6 为什么自检接口按 `from/to` 而不是 `asOf`？**
自检回答的是「这段时间里都发生过哪些类型」，是流量口径；估值页是时点口径。两者刻意不同参数，
避免又一个「一个字段两个口径」（坑 54）。

**Q7 `LABELS` 放 report 模块，明细账（inventory 侧）显示怎么办？**
明细账现在的中文名在 inventory 侧已有自己的映射（M40 建的 `TRANS_TYPE_NAMES`）。本次**不合并**两处，
但这会留下一个隐患：新增类型时两边都要加。落地做法是让自检用例 12 断言 `BOOKED ∪ NEUTRAL` 全有中文名，
并在 AGENTS 里写明「新增类型要同时改 `TransTypeScope.LABELS` 与 inventory 侧映射」。合并留给真正需要的那次。

**Q8 会不会影响 M40 已定的「汇总一律全量、过滤只影响展示」（坑 41）？**
不影响：`neutralAmount` 与 `bookedAmount` 一样是按 `aggs` **全量**累加的，`qty=0` 的行照样计入。

**Q9 和「业务单据↔凭证缺口对账」（暂缓项）什么关系？**
自检接口是它的前置能力：先能回答「哪些类型的流水该有凭证」，才谈得上「单据有没有对应凭证」。
本期只做到类型级，不到单据级。

**Q10 真机上已经存在的调拨/状态转移流水需要处理吗？**
不需要补数据、不需要回填：分类是**读时**判断（按 `trans_type`），历史流水下一次打开报表就自动进中性桶。

## 8. 不做（本期明确排除）

1. **给调拨/状态转移生成凭证**（理由见 Q2）。
2. **跨组织/跨法人调拨的内部交易与内部利润**：需要组织间结算价与内部往来科目，属另一条业务线。
3. **库存跌价准备计提**（按状态或库龄计提跌价）：需要可变现净值数据源。
4. **单据级「业务单据 ↔ 凭证」缺口对账**：本期只到类型级（见 Q9）。
5. **按仓库/批次维度的总账核算**（GL 只到 1405 总数）：会改变整个账套结构。
6. **自动修复/自动补账**：本里程碑只做识别与展示，不做任何写操作。
7. **中间件式「移动类型主数据表」**：把三集合落到数据库表里会引入配置界面与版本管理，本期用代码常量。
8. **自检结果导出 Excel**、**按物料维度的类型分布图**：报表美化，留到有需求时。

## 9. 交付记录

**后端**（零迁移、零新表、零新权限、零新菜单）

| 文件 | 改动 |
|---|---|
| `report/support/TransTypeScope.java` | 新增。`BOOKED_SQL` / `NEUTRAL_SQL` 两个字面量常量（`@Select` 要编译期常量），`BOOKED_TYPES` / `NEUTRAL_TYPES` / `LABELS` 由它们反解，另有 `scopeOf` / `registered` / `labelOf`；原 `InventoryCostService` 的私有中文名 Map 整体迁入，服务改为委托 |
| `report/mapper/InventoryCostMapper.java` | `BOOKED_TRANS_TYPES` 改为引用 `TransTypeScope`，新增 `NEUTRAL_TRANS_TYPES`；`selectValuation` 增 `neutral_amount` / `unbooked_amount` 两列（`ValuationAggRow` 同步）；新增 `selectTransScope(from, to, warehouseId)` + `TransScopeAggRow` |
| `report/dto/ValuationResponse.java` | 加 `neutralAmount` |
| `report/service/InventoryCostService.java` | 三段汇总（三桶各由 SQL 聚合，禁止倒挤）+ 恒等式断言（不平抛 `10005`）+ `note` 重写 |
| `report/dto/TransScopeRow.java`、`TransScopeResponse.java` | 新增 |
| `report/service/TransScopeService.java` | 新增。默认区间 30 天、`from > to` 抛 `10001`、`unknownTypes` 汇总、`neutralNetCheck` 在带仓库过滤时为 `null` |
| `report/controller/InventoryCostController.java` | `GET /api/v1/reports/inventory/trans-scope`（`report:analysis`） |

**前端**：`api/report.ts` 加 `neutralAmount`、`TransScopeRow/Response` 与 `transScopeReport`；`views/report/InventoryCost.vue` 指标卡改「已记账 / 不记账 + 不记账净额 · 应记未记」、两条提示条（中性桶 / 应记未记）、工具栏「记账范围自检」抽屉（区间 + 三档指标 + 未登记告警 + 明细表）。提示文案放在 `computed` 里而不是模板内联模板字符串（模板里写嵌套反引号会被 `vue-tsc` 解析错）。

**测试**：`TransScopeTest` 12 例全绿（三桶分类、中文名覆盖、纯已记账、调拨一对、单仓过滤、未登记类型、状态转移、半开区间、`from > to`、估值全仓、估值单仓、期初三桶皆不含）。同批改 `InventoryCostLedgerTest` 两处旧断言：调拨 400 从 `unbookedAmount` 改为 `neutralAmount`（这是 M56 的**口径变更**，不是回归）。相关 6 类 68 例全绿。

**真机**（`yichen_erp`，2026-12-23）：自检 16 行 —— 已记账 10 类合计 `66,071.0507`、不记账 6 类净额 `0`、应记未记 `0`、`unknownTypes=[]`；`TRANSFER_IN 169.5 / TRANSFER_OUT −169.5`、`UN_TO_QC` 等状态转移净额 0。估值 `totalAmount = bookedAmount = 66,071.0507`、`neutralAmount = 0`、`unbookedAmount = 0`、`variance = bookedVariance = −896.2`（与 M56 之前逐位一致，属已知未分类差异，见坑 73）。按仓库过滤（`warehouseId=1`）：`neutralAmount = −169.5`、`unbookedAmount = 0`、`booked + neutral + unbooked = 62,718.6287 = totalAmount − openingInvAmount`，恒等式成立；自检 `neutralNetCheck = null` 且 note 点明「按仓库过滤不参与判定」。

**浏览器回归**：`yichen-drama/e2e/m56-check.mjs` **24 项全 OK**（指标卡三桶、全仓两桶为 0、自检抽屉调用与 16 行、标签「已记账 / 不记账」、无未登记告警、切仓库后「中性净额不判定」、无接口与页面异常），截图 `e2e/m56-trans-scope.png`、`e2e/m56-trans-scope-wh.png`。
