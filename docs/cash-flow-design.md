# M36 现金流量表（直接法）设计

> 状态：**设计待确认**（自审疑点见 §7）
> 日期：2026-12-21
> 前置：M32 期间关账 / M33 结转损益 / M34 期初余额 / M35-A 资产负债表 / M35-B 年度结转（均已交付）

## 1. 目标与对标

补齐财务三大报表的最后一张：**现金流量表（直接法）**，与资产负债表（M35-A）、利润表（既有）同源，数据全部来自 `fin_voucher` + `fin_voucher_line`，不建快照表。

| 维度 | 本设计对齐谁 |
|------|-------------|
| 报表结构 | 中国《企业会计准则第 31 号》主表（直接法），经营活动 / 投资活动 / 筹资活动三节 + 净增加额 + 期初期末余额 |
| 归类机制 | SAP **FSV（Financial Statement Version）挂在科目上** 的瘦身版：`fin_account` 上配「活动类别 + 项目名」，按对方科目自动归类 |
| 与主流的**刻意差异** | 用友/金蝶/SAP 是「凭证分录上人工指定现金流项目」（同一科目不同用途能分开）；本设计是「科目级自动归类」（零维护，但同科目不同用途分不开）。**预留覆盖位**：将来精细化只需在 `fin_voucher_line` 加 `cash_flow_item` 覆盖科目配置，不用改报表结构 |
| Odoo | Odoo 标准版**没有**现金流量表（社区模块 `account_cash_flow` 也是按科目归类），本设计不比它差 |

**不做间接法**（净利润调节表）。中国准则主表是直接法，间接法只在报表附注，中小企业基本不看；真要做时它是另一张表（从 `profitReport` + 非现金项目调整出发），与本表共用「现金及现金等价物净增加额」一个数。

## 2. 五条核心口径（最容易被改坏）

### C1 现金流 = 含现金科目的凭证，按**对方科目**归类
不是「按现金科目的发生额猜」，也不是「按科目余额差」。分组单位是**一张凭证**：

```
cashNet(voucher) = Σ(debit) − Σ(credit)   over lines where subject ∈ 现金科目
```

- 现金科目由 `fin_account.is_cash = TRUE` 认定（`1001 库存现金`、`1002 银行存款`，V47 预置）；
- `cashNet = 0` 的凭证**整张跳过**——「借 银行存款 / 贷 库存现金」是账户内部划转，不是现金流；
- `cashNet > 0` 是流入、`< 0` 是流出，**一张凭证只算一笔净现金流**（同凭证内既有收又有付的情况在真实记账中不存在，强行走净额也不会错）。

### C2 一笔现金流按对方科目**金额占比**拆项目
```
cashNet > 0:  denom = Σ credit over 非现金分录
cashNet < 0:  denom = Σ debit  over 非现金分录
每行 amount = cashNet × (该行 credit 或 debit) / denom
最后一行补差（cashNet − 已分摊合计），消除舍入
```
凭证平衡（Σ借 = Σ贷）保证 `denom = |cashNet|`，所以分摊后合计恒等于 `cashNet`。

> 为什么不是「现金科目逐行配对对方行」：多借多贷时根本无法确定谁对谁，按占比分摊是唯一稳定且有会计解释的做法（Odoo 社区模块、SAP 的 `FSEG` 比例拆分同思路）。

### C3 归类挂在**非现金科目**上
`fin_account` 新增两列 `cash_flow_category`（`OPERATING` / `INVESTING` / `FINANCING`，null = 不参与）和 `cash_flow_item`（项目名）。

- 现金科目本身**不配归类**（它的方向由 `cashNet` 决定，不需要项目）；
- 同一个非现金科目在借方和贷方归同一个项目——这在一维科层下是必然的简化（`2202 应付账款` 贷方是「购买商品支付的现金」的对手，借方也是同一项的流出，方向由 `cashNet` 给）；
- **没有归类的非现金科目 → 进 `unmapped[]`**，金额仍进 `netIncrease`。否则「新增科目忘配归类」会变成静默少算，而报表看起来仍然平衡（M35-A 同款教训）。

### C4 `OPENING` 期初凭证不是现金流，但它的现金余额要算进期初
M34 的期初是**一张 `biz_type='OPENING'` 的普通凭证**，日期为「启用期间首日 − 1 天」。若报表期间恰好覆盖那一天，它会被当成「收到投资款」这类流入——**必须显式排除**。

```
期初现金余额 = Σ 现金科目余额(voucher_date < from)  +  Σ 现金科目净额(OPENING 凭证，不限日期)
期末现金余额 = Σ 现金科目余额(voucher_date ≤ to)     （含 OPENING）
现金流量     = POSTED 且 from ≤ voucher_date ≤ to 且 biz_type <> 'OPENING'
```

三条一起才自洽：`OPENING` 在期初、期末两侧都计入（互相抵消），既不进流量、也不丢余额。

### C5 恒等式自证，不平照实返回
```
经营净额 + 投资净额 + 筹资净额 + unmapped 合计  ==  期末现金 − 期初现金
diff = 左 − 右；balanced = (diff == 0)
```
理论上恒成立（C2 的补差 + C4 的口径保证）。**不平不抛异常**，照实返回 `diff` 并在页面红字提示——正常账套不平只剩「凭证借贷不平衡被绕过」或「现金科目被改成 `is_cash=false`」两种原因，让人看得见比 500 好（M35-A 同款）。

## 3. 表结构（V47）

```sql
ALTER TABLE fin_account ADD COLUMN is_cash BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE fin_account ADD COLUMN cash_flow_category VARCHAR(16);
ALTER TABLE fin_account ADD COLUMN cash_flow_item VARCHAR(64);
```

**预置归类（`WHERE NOT EXISTS` 幂等，按 code 匹配，不写死 id）**：

| code | 科目 | is_cash | category | item |
|------|------|---------|----------|------|
| 1001 | 库存现金 | ✅ | – | – |
| 1002 | 银行存款 | ✅ | – | – |
| 1122 | 应收账款 | | OPERATING | 销售商品、提供劳务收到的现金 |
| 1405 | 库存商品 | | OPERATING | 购买商品、接受劳务支付的现金 |
| 2202 | 应付账款 | | OPERATING | 购买商品、接受劳务支付的现金 |
| 6001 | 主营业务收入 | | OPERATING | 销售商品、提供劳务收到的现金 |
| 6401 | 主营业务成本 | | OPERATING | 购买商品、接受劳务支付的现金 |
| 4001 | 实收资本 | | FINANCING | 吸收投资收到的现金 |
| 4103 | 本年利润 | | – | –（结转专用，永不含现金） |
| 4104 | 未分配利润 | | – | – |
| 5001 | 生产成本差异 | | – | –（成本重估，非现金） |

**不新增权限**，复用 `fin:report`（与资产负债表一致，报表是同一类功能）。

**本设计的现金流实际会命中哪几张凭证**（真机现有业务链）：

| 业务 | 分录 | 现金流 |
|------|------|--------|
| 采购入库审核 | 借 1405 / 贷 2202 | 无现金，跳过 |
| 采购付款 | 借 2202 / 贷 1002 | 流出 · 经营 · 购买商品支付的现金 |
| 销售出库审核 | 借 1122 / 贷 6001；借 6401 / 贷 1405 | 无现金，跳过 |
| 销售收款 | 借 1002 / 贷 1122 | 流入 · 经营 · 销售商品收到的现金 |
| 期初 | 借 1002 / 贷 4001 | **排除**，进期初余额 |
| 成本重估 | 借/贷 5001 与 1405 | 无现金，跳过 |
| 结转损益 / 年结 | 借 6001,6401 / 贷 4103 等 | 无现金，跳过 |

## 4. 接口

`GET /api/v1/finance/reports/cash-flow?from=&to=`（`fin:report`），`from` 必填（没有起点算不出期初），`to` 省略取今天。

```jsonc
{
  "from": "2026-12-01", "to": "2026-12-31",
  "sections": [
    { "category": "OPERATING", "categoryName": "经营活动产生的现金流量",
      "rows": [ { "item": "销售商品、提供劳务收到的现金", "amount": 1560.0000 } ],
      "net": 815.2287 },
    { "category": "INVESTING", "categoryName": "投资活动产生的现金流量", "rows": [], "net": 0 },
    { "category": "FINANCING", "categoryName": "筹资活动产生的现金流量", "rows": [], "net": 0 }
  ],
  "netIncrease": 815.2287,
  "openingCash": 20000.0000,
  "closingCash": 20815.2287,
  "diff": 0, "balanced": true,
  "unmapped": []
}
```

- `sections` 恒为 3 节（空节也返回，页面上显示「本期无发生」）；
- **项目顺序写死在 `CashFlowService.ITEM_ORDER`**（准则顺序），配置了不在列表里的自定义项目名追加到该节末尾；
- 只有金额非 0 的项目才出行（0 行不占版面，但 `net` 一定给）。
- **`from` 不传报 `10001`**，不默认成「本月 1 号」——报表口径不能靠猜（M35-A 的 `date` 可以省略是因为它天然有「今天」，这里没有）。

## 5. 后端实现

新建文件（3 个）：

| 文件 | 内容 |
|------|------|
| `dto/CashFlowRow.java` | `item` + `amount` |
| `dto/CashFlowSection.java` | `category` + `categoryName` + `rows[]` + `net` |
| `dto/CashFlowView.java` | 上列全部字段 |
| `service/CashFlowService.java` | `report(from, to)`，约 200 行 |

改动文件（3 个）：

| 文件 | 改动 |
|------|------|
| `entity/FinAccount.java` | +`isCash` / `cashFlowCategory` / `cashFlowItem` 三字段（**注意 `is_cash` 的 getter 是 `getIsCash()`，由 MyBatis-Plus 正常映射**） |
| `controller/FinanceController.java` | +1 个接口（10 行），**不新建 Controller**——与 `balance-sheet` / `profit` 同在报表区 |
| `FinVoucherLineMapper` | **不改**，用 `BaseMapper.selectList(in(voucherId, ids))`，`IN` 按 500 分片 |

内部私有方法（结构对齐 `BalanceSheetService`）：`loadAccounts()` / `loadVouchers(from, to)` / `cashNet(lines)` / `allocate(...)` / `cashBalance(date, includeOpening)` / `classify(code, amount, buckets, unmapped)`。

## 6. 前端

新建 `views/finance/CashFlow.vue`，参照 `BalanceSheet.vue` 的骨架（日期区间 + 三节卡片 + 平衡标签 + 提示条）：

- 顶部：`el-date-picker` 两个（区间），默认「本月 1 日 → 今天」；
- 三节卡片纵向排列，每节标题右侧给 `net`，节内 `el-table` 三列（项目 / 金额 / 占本节比例？——**不要比例**，准则表没有，加了反而看不懂）；
- 底部汇总条：`现金及现金等价物净增加额` + `期初余额` + `期末余额` + 平衡标签（`balanced ? 借贷/口径自洽 : 差额 X`）；
- `unmapped` 非空时黄色 warning：「以下科目有现金流但未配置归类，金额已计入净增加额但未进项目：…」；
- **必须同时改 `router/index.ts` 和 `layout/Index.vue` 的 `menus` 数组**（M34 踩过的坑），菜单挂在「财务管理」组、「资产负债表」之后。

## 7. 自审疑点（Q1..Q8）

| # | 疑点 | 结论 |
|---|------|------|
| Q1 | 一张凭证里现金科目有多行（如借 1002 银行 5000 / 借 1001 现金 3000 / 贷 1122 8000），怎么处理？ | 按 `cashNet = 8000` 一笔流入，对方 1122 全额 → 销售收现 8000。**不做「按账户拆」**，报表不关心收在哪个账户。✅ |
| Q2 | 凭证里**同时**有现金流入和流出（借 1002 10000 / 贷 1002 3000 / 贷 1122 7000）？ | `cashNet = 7000` 一笔流入。真实记账不会这样（同一账户一进一出应分两张凭证），净额处理不会错，只是「10000 收 / 3000 付」被并成 7000。✅ |
| Q3 | 对方科目是现金科目（转账）时 `denom` 会算错吗？ | 不会——`denom` 只累加**非现金**分录。纯账户划转 `cashNet = 0` 已提前跳过。✅ |
| Q4 | 一个非现金科目在同一张凭证里既有借方又有贷方（如借 1405 100 / 贷 1405 20 / 贷 1002 80）？ | 按行分摊：`denom = 100+20 = 120`，两行各分 80×100/120 与 80×20/120，同归类 → 合起来仍是 80。✅ |
| Q5 | 期初凭证日期落在报表区间内时会不会重复计？ | 不会——C4 显式 `biz_type <> 'OPENING'`，同时期初余额把 OPENING 加上。已推演：`from=2026-11-01, to=2026-11-30`，期初凭证 11-30 → 期初现金 20000、期末现金 20000、流量 0、diff 0。✅ |
| Q6 | `is_cash` 加默认 `FALSE`，会不会把历史 `1001/1002` 漏掉？ | 迁移里显式 `UPDATE ... SET is_cash = TRUE WHERE code IN ('1001','1002')`，不依赖默认值。**新加货币资金科目（1009 其他货币资金等）必须同步配 `is_cash`**，否则那笔钱直接消失——写进 AGENTS.md 坑。 |
| Q7 | 报表期间跨年（`from=2026-01-01, to=2026-12-31`）与年结凭证冲突吗？ | 不冲突：年结凭证借贷都是权益科目、无现金 → 跳过。✅ |
| Q8 | 需要「上期对比列」吗？ | **第一版不做**。资产负债表有「年初列」是因为它有天然的「年初」概念；现金流量表要对比只能让用户切换区间，加两列会让表格宽度和口径都变复杂。列为「不做」。 |

## 8. 测试计划（`CashFlowTest`，10 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | `emptyLedger` | 空账套：3 节全在、net 全 0、期初期末 0、`balanced=true` |
| 2 | `operatingInflow` | 借 1002 / 贷 1122 → 经营·销售收现 = 金额，`netIncrease` 正确 |
| 3 | `operatingOutflow` | 借 2202 / 贷 1002 → 经营·购买商品支付 = −金额 |
| 4 | `nonCashVoucherIgnored` | 借 1405 / 贷 2202（无现金）→ 三节全 0 |
| 5 | `internalTransferIgnored` | 借 1002 / 贷 1001 → 三节全 0、期初期末不变 |
| 6 | `openingExcludedButInBalance` | OPENING 借 1002 / 贷 4001，报表区间**覆盖该日** → 流量 0、期初 = 期末 = 该金额 |
| 7 | `multiLineAllocation` | 借 1002 1000 / 贷 1122 600 / 贷 6001 400 → 两项各 600/400（同归类合并成 1000） |
| 8 | `unmappedReported` | 对方科目未配归类 → 进 `unmapped[]`、金额仍进 `netIncrease`、`balanced=true` |
| 9 | `investmentAndFinancing` | 借 1601（造一个 INVESTING 科目）/ 贷 1002；贷 2001 借款 → 分节正确、恒等式成立 |
| 10 | `requiresFrom` | `from` 为空 → `10001`；`from > to` → `10001` |

## 9. 不做

- **间接法**（净利润调节表）与报表附注；
- **凭证级现金流项目覆盖**（`fin_voucher_line.cash_flow_item`）——预留位，不在本组件；
- **科目档案管理页**（增删改科目 + 维护归类）——独立组件，本组件只靠 V47 预置 + DB 维护；
- 上期/去年同期对比列；
- 汇率变动对现金的影响（无外币核算）；
- 现金流量表导出 Excel/CSV（等报表导出统一做）；
- 现金流量表快照落库；
- 按「现金流量项目」建子弹表（本项目选「科目上配项目名」，不建 `fin_cash_flow_item` 主数据表）。

补充：**交付时发现一个既有账务缺口**，见 §10.6——本报表能算，但真机没有现金流数据源。

## 10. 交付记录

### 10.1 改动文件（9 个）

| # | 文件 | 类型 | 内容 |
|---|------|------|------|
| 1 | `yichen-erp-admin/src/main/resources/db/migration/V47__cash_flow_columns.sql` | 新增 | `fin_account` 加 `is_cash` / `cash_flow_category` / `cash_flow_item` + 预置归类 |
| 2 | `yichen-erp-finance/.../entity/FinAccount.java` | 改 | +3 字段 |
| 3 | `yichen-erp-finance/.../dto/CashFlowRow.java` | 新增 | 项目 + 金额 |
| 4 | `yichen-erp-finance/.../dto/CashFlowSection.java` | 新增 | 三节之一 |
| 5 | `yichen-erp-finance/.../dto/CashFlowView.java` | 新增 | 视图 + 内部 `Unmapped` |
| 6 | `yichen-erp-finance/.../service/CashFlowService.java` | 新增 | 约 380 行，凭证级配对 + 分摊 + 归类 |
| 7 | `yichen-erp-finance/.../controller/FinanceController.java` | 改 | +1 接口（报表区，不新建 Controller） |
| 8 | `yichen-erp-admin/src/test/java/com/yichen/CashFlowTest.java` | 新增 | 10 例 |
| 9 | `yichen-erp-ui/src/views/finance/CashFlow.vue` + `api/finance.ts` + `router/index.ts` + `layout/Index.vue` | 新增/改 | 页面 + 3 个 interface + 1 个方法 + 路由 + 菜单 |

**顺带修的一处框架 bug**（不在原计划）：`GlobalExceptionHandler` 补 `MissingServletRequestParameterException` / `MethodArgumentTypeMismatchException` → `10001`。原先缺必填参数会落到通用 `Exception` 分支变成 `10005 系统内部错误`，让调用方以为服务端崩了。

### 10.2 与计划的偏差（2 处）

| # | 计划 | 实际 | 原因 |
|---|------|------|------|
| 1 | 设计文档写「改动 6 个文件」 | 实际 9 个（含前端 4 处） | 前端路由 + 菜单必须同批改（M34 的坑），`api/finance.ts` 要 3 个 interface |
| 2 | `from` 用 `@RequestParam` 必填，Service 校验 null 返 10001 | Controller 改 `required = false` | Spring 在 Controller 层就抛 `MissingServletRequestParameterException`，Service 的 null 检查走不到，文案变成「系统内部错误」；同时补了全局异常处理 |

### 10.3 测试（`CashFlowTest` 10 例，一次全绿 22.54s）

| # | 用例 | 断言 |
|---|------|------|
| 1 | `emptyLedger` | 三节都在、net 全 0、期初期末 0、`balanced` |
| 2 | `operatingInflow` | 借 1002 / 贷 1122 1560 → 销售收现 1560、期末现金 1560 |
| 3 | `operatingOutflow` | 借 2202 / 贷 1002 500 → 购买商品支付 −500 |
| 4 | `nonCashVoucherIgnored` | 借 1405 / 贷 2202 → 三节全 0 |
| 5 | `internalTransferIgnored` | 借 1002 / 贷 1001 300 → 三节全 0、现金合计仍 0 |
| 6 | `openingExcludedButInBalance` | OPENING 12-01 区间 → 期初 = 期末 = 20000、流量 0；**11 月区间覆盖期初日** → 同样期初 20000、流量 0 |
| 7 | `multiLineAllocation` | 借 1002 1000 / 贷 1122 600 / 贷 6001 400 → 同项目合并 1000 |
| 8 | `unmappedReported` | 对方 4103 未配归类 → 进 `unmapped`、金额仍进净增加额、仍平 |
| 9 | `investmentAndFinancing` | 1601（测试插入的 INVESTING 科目）−3000 + 吸收投资 10000 → 净 7000 |
| 10 | `requiresValidRange` | `from` 为空 / from > to → 都 10001 |

**回归**：M32+33+34+35-A+35-B 五类 **41 例全绿**（`BalanceSheetTest` 没被测试插入的 1601 科目影响——它无余额就不进 `unmapped`）。全量口径升到 **42 个测试类 285 例**。

### 10.4 真机接口验收（8 项，全部符合）

| # | 动作 | 结果 |
|---|------|------|
| 1 | V47 迁移 | `Successfully applied … now at version v47`，11 个科目归类全部按表命中 |
| 2 | `?from=2026-12-01&to=2026-12-31` | 三节全 0、`netIncrease=0`、期初 20000、期末 20000、`diff=0`、`balanced=true` |
| 3 | `?from=2026-11-01&to=2026-11-30`（**区间覆盖期初日 11-30**） | 期初 20000、期末 20000、流量 0——**C4 边界正确**：期初凭证没被算成流入 |
| 4 | `?from=2026-01-01&to=2026-12-31` | 同上，全年 0 流量 |
| 5 | 不传 `from` | `10001 请指定报表起始日 from`（**修前是 `10005 系统内部错误`**） |
| 6 | `from=2026-13-99` | `10001 参数格式错误：…`（修前是 10005） |
| 7 | `from > to` | `10001 起始日不能晚于截止日` |
| 8 | 真库核对 | `fin_account` 11 行归类与 §3 表格逐行一致；含现金科目的 POSTED 凭证只有 1 张 `PZ20261221-009`（OPENING） |

### 10.5 浏览器回归（`e2e/m36-check.mjs`，全部通过）

- 侧边菜单「现金流量表」存在且高亮（在「资产负债表」与「经营利润表」之间）；
- 本月（12-01~12-21）：三节标题齐、各「本期无发生」、净增加额 `—`、期初/期末 `¥ 20,000.00`、标签「口径自洽」；
- 切到 11 月（覆盖期初日）：**期初仍 `¥ 20,000.00`、流量仍 0**——前端也验证了 C4；
- 点「本年」：同上；
- 0 个 `.el-message--error`、0 条 console/pageerror。

截图：`docs/images/m36-cash-flow.png`（本月）、`m36-cash-flow-nov.png`（11 月，覆盖期初日）。

### 10.6 **已知缺口：收付款核销不生成凭证（本报表暂无业务数据源）**

交付时核对真库发现：

- `fin_settlement` 有 **15 条**核销记录（应收 9 / 应付 6），但 `fin_voucher.biz_type` 里**没有任何核销类凭证**；
- `ArapService.settle()` 只做两件事：改 `fin_receivable` / `fin_payable` 的 `settled_amount` 与 `status`，插一条 `fin_settlement`；**不调 `financeService.post`**。

后果有两层：

1. **现金流量表能算但没有数据**——现金科目只在 OPENING 里有余额，真实收付款一分现金凭证都没有，所以三节恒为 0。本组件的口径已被 10 例测试锁死，接上记账后立即出数；
2. **更严重：资产负债表 / 利润表的应收应付是虚高的**——核销 15 次，凭证里的 `1122` / `2202` 一分没动，`subjectBalance` 取的是凭证余额，所以「已收款的应收」仍挂在账上。这不是本组件引入的问题，是一直存在。

**为什么没在本轮一起补**：`settle` 记账要决定「核销日期 → 凭证日期、method → 1001/1002/其他、一张核销单一张凭证的 bizType 与幂等键、核销作废如何冲销」四件事，属于独立组件（建议 **M37 收付款记账**），按「一次只做一个组件」拆开。**建议 M37 优先于其他财务功能**，否则三张报表都建立在「应收应付不动」的地基上。
