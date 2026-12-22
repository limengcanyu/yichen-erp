# M50 应收应付账龄表

> 版本：v1（2026-12-22）
> 前置：M12 应收应付、M37 收付款记账、M38 往来账期与到期日、M45 核销作废红冲
> 对标：用友 U8「账龄分析」、金蝶 K/3「应收应付账龄分析表」、SAP `S_ALR_87012178`（Customer Aging）/ `S_ALR_87012085`（Vendor Aging）、Odoo「Aged Receivable / Aged Payable」

## 1 为什么做

### 1.1 现在的空白

| 已有 | 缺什么 |
|---|---|
| 应收/应付列表能看到「未结金额」和单张单的到期日 | 看不出「这 12 万欠款里，多少是刚发生的、多少已经挂了半年」 |
| 客户主数据有信用额度、账期，M47 有敞口检查 | 催收与排款没有依据：不知道哪家最该先催、逾期集中在哪个账龄段 |
| 资产负债表有应收/应付总额 | 总额对了但结构不明，无法回答「逾期占比多少」 |

一句话：**现在的数字是「一共欠多少」，缺的是「欠了多久」**。账龄表是往来管理的核心报表，也是中小企业老板每月必看的那一张。

### 1.1.1 已有的那张账龄表错在哪（M50 的真实起点）

写这份设计时才发现 `report` 模块早有一张账龄表（`AnalysisService.aging` + `/api/v1/reports/aging` + 经营分析页的 tab），
它不是「没有」，而是**三处口径都是错的**：

| 缺陷 | 现状 | 后果 |
|---|---|---|
| ① 读当前状态与当前已核销额 | `WHERE status IN ('OPEN','PARTIAL')` + `amount − settled_amount` | **传任何历史截止日都返回「今天没结的部分按历史日期分档」**，报表看起来对、数字全错 |
| ② 按逾期天数分档而非账龄 | `ChronoUnit.DAYS.between(dueDate, asOf)` | 与用友/金蝶/SAP 的「账龄」语义不同；到期日缺失的单据直接进「未到期」 |
| ③ 没有业务日期 | 只有 `created_time` | 月末出库、次月审核的单据凭空少 30 天 |

所以 M50 是**把那张表做对**，不是再造一张。两套账龄表会给出不同数字，比没有更糟。

### 1.2 与 M47 信用敞口的分工

M47 的 `creditExposure` 回答「现在还能不能接这张新单」，实时、按客户、含未开票待发。账龄表回答「存量款项的时间结构」，按账龄段、含逾期、支持历史时点。**两者口径不同，不互相替代，也不共用 SQL**（坑 54 的同类判断：履行口径与风险口径分开算）。

## 2 对标与取舍

| 能力 | 用友 U8 | 金蝶 K/3 | SAP | 本设计 |
|---|---|---|---|---|
| 账龄分档 | 可配区间（默认 1-30/31-60/61-90/90+） | 可配 | 自定义 interval | **固定 4 档 0-30/31-60/61-90/90+** |
| 账龄基准 | 按单据日期 / 按到期日 | 按单据日期 | 基准日期 `ZFBDT` | **两种都支持，默认按业务日期** |
| 是否含已核销 | 可选 | 可选 | 只含未清项 | **只含未结清（口径②）** |
| 历史时点 | 可选截止日 | 可选截止日 | 任意 key date | **支持 `asOf`，靠核销流水重放（口径③）** |
| 逾期单列 | 有 | 有 | 有（Net Due Date） | **有：其中逾期金额 + 最长逾期天数** |
| 钻取明细 | 双击到明细 | 双击到明细 | 到行项目 | **点行开明细抽屉** |
| 分档区间可配 | 是 | 是 | 是 | **不做**（配置化不追，见 §3） |

**为什么固定 4 档**：区间可配要引入配置表 + 区间重叠校验（坑 24 那类）+ 前端动态列，收益只有「某客户想看 180 天以上」。中小企业实际用法就是「一个月内 / 一到两月 / 两到三月 / 三个月以上」。真要更细，后面加一档 `90+` 拆成 `91-180 / 181+` 即可，不动表结构。

## 3 范围

### 做

1. **两个只读接口**：`GET /api/v1/reports/aging`（按往来单位汇总）+ `GET /api/v1/reports/aging/detail`（单个往来单位的未结清单据）。
2. **改造已有的经营分析页账龄 tab**（不新建页面）：应收/应付切换、截止日、账龄基准切换、关键字、金额下限、只看逾期、点行开明细抽屉。
3. **删掉 report 模块里那张错的账龄实现**（三处口径见 §1.1.1），只留一套。
4. **两列数据补全**（V58）：`fin_receivable.biz_date`、`fin_payable.biz_date`（业务单据日期，账龄分档的唯一依据）；`fin_settlement.reversed_date`（作废日期，时点重放要用）。
5. **历史回填**：`biz_date` 取 `created_time::date`（V58 之前的行只能这样近似），`reversed_date` 取 `updated_time::date`。
6. 单元/集成测试 + 浏览器回归 + 真机数据核对。

### 不做（明确）

- **分档区间可配置**（§2 已说明）。
- **按币种/汇率折算**：本项目单币种。
- **按合同/项目/业务员分组**：没有这些主数据，硬加等于引入新维度。
- **账龄坏账准备（计提比例 × 账龄段）**：这是 M39 之后的独立议题（`1231 坏账准备`），要动凭证，不在本次范围。
- **导出 Excel 带格式**：项目统一 CSV（`utils/csv.ts`）。
- **定时快照表**：所有数字现算，不落 `fin_aging_snapshot`。理由同 M29/M40：数据都在，快照只会带来「快照与实时不一致」的新问题。
- **追溯 `amount` 的历史变更**：见口径⑥。

## 4 数据模型

### 4.1 V58 迁移

```sql
-- 1. 应收：业务单据日期（账龄分档依据）
ALTER TABLE fin_receivable ADD COLUMN IF NOT EXISTS biz_date DATE;
UPDATE fin_receivable SET biz_date = created_time::date WHERE biz_date IS NULL;
CREATE INDEX IF NOT EXISTS idx_fin_receivable_biz_date ON fin_receivable (tenant_id, biz_date);

-- 2. 应付：同上
ALTER TABLE fin_payable ADD COLUMN IF NOT EXISTS biz_date DATE;
UPDATE fin_payable SET biz_date = created_time::date WHERE biz_date IS NULL;
CREATE INDEX IF NOT EXISTS idx_fin_payable_biz_date ON fin_payable (tenant_id, biz_date);

-- 3. 核销：作废日期（时点重放判断「当时是否已作废」）
ALTER TABLE fin_settlement ADD COLUMN IF NOT EXISTS reversed_date DATE;
UPDATE fin_settlement SET reversed_date = updated_time::date
 WHERE status = 'REVERSED' AND reversed_date IS NULL;
```

**不加 `NOT NULL`**：历史行允许为 NULL（理论上回填后就没有 NULL 了，但不设约束，避免 `ALTER` 在有大表时锁太久；查询侧一律 `COALESCE(biz_date, created_time::date)` 兜底，坑 40 的 `COALESCE(trans_time, created_time)` 同款）。

**不加新表、不加权限行**：账龄是财务报表，复用 `fin:report`（与科目余额表、资产负债表、利润表同一个权限码）。

### 4.2 写入侧三处

| 位置 | 改动 |
|---|---|
| `ArapService.ensureReceivable` / `ensurePayable` | 入参 `ArapCreateRequest` 增 `bizDate`；为空则 `LocalDate.now()`。**用业务单据日期，不用 `now()`** |
| `SalesDeliveryService.markApproved` | `arReq.setBizDate(delivery.getDeliveryDate())` |
| `PurchaseReceiveService.markApproved` | `apReq.setBizDate(receive.getReceiveDate())` |
| `ArapService.reverseSettlement` | `s.setReversedDate(LocalDate.now())`，与 `status=REVERSED` 同一次 update |

**为什么 `biz_date` 不复用 `created_time`**：`created_time` 是「审核时刻」，业务日期是「出库/入库那天」。月末最后一天出库、次月 1 号才审核，两者会差一个月，账龄会凭空少 30 天。这也是 SAP 要单独一个 `ZFBDT` 的原因。

## 5 接口契约

### 5.1 汇总 `GET /api/v1/reports/aging`

| 参数 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `type` | `RECEIVABLE` / `PAYABLE` | `RECEIVABLE` | 应收 / 应付 |
| `asOf` | `yyyy-MM-dd` | 今天 | 截止日；**不允许晚于今天**（10001） |
| `basis` | `BIZ_DATE` / `DUE_DATE` | `BIZ_DATE` | 账龄天数从哪天起算 |
| `partnerId` | Long | - | 只看某一家 |
| `keyword` | String | - | 匹配编码或名称（模糊） |
| `minOutstanding` | BigDecimal | - | 只回未结合计 ≥ 该值的行（催收常用「只看 1000 元以上」） |
| `onlyOverdue` | boolean | false | 只回逾期金额 > 0 的往来单位 |

响应：

```json
{
  "asOf": "2026-12-22",
  "basis": "BIZ_DATE",
  "type": "RECEIVABLE",
  "rows": [
    {
      "partnerId": "2128703412554960897",
      "partnerCode": "CUST-001",
      "partnerName": "华东贸易有限公司",
      "bucket0To30": 12000.0000,
      "bucket31To60": 0,
      "bucket61To90": 5000.0000,
      "bucketOver90": 8000.0000,
      "outstanding": 25000.0000,
      "overdueAmount": 13000.0000,
      "maxOverdueDays": 214,
      "openCount": 3
    }
  ],
  "total": {
    "bucket0To30": 12000.0000, "bucket31To60": 0,
    "bucket61To90": 5000.0000, "bucketOver90": 8000.0000,
    "outstanding": 25000.0000, "overdueAmount": 13000.0000,
    "openCount": 3, "partnerCount": 1
  }
}
```

排序：`outstanding` 降序 → `maxOverdueDays` 降序 → `partnerCode` 升序（稳定兜底，前端同值行不会乱跳）。

### 5.2 明细 `GET /api/v1/reports/aging/detail`

| 参数 | 必填 | 说明 |
|---|---|---|
| `type` | 是 | 同上 |
| `partnerId` | 是 | 往来单位 |
| `asOf` | 否 | 同上，默认今天 |
| `basis` | 否 | 同上，只影响 `ageDays` 的计算，不影响行集合 |

响应 `rows[]`：

```json
{
  "id": "2135...", "docNo": "YS20261222-004", "bizType": "SALES_DELIVERY",
  "bizNo": "SD20261222-001", "bizDate": "2026-05-20", "dueDate": "2026-06-19",
  "amount": 8000.0000, "settledAmount": 2000.0000, "outstanding": 6000.0000,
  "ageDays": 216, "overdueDays": 186
}
```

其中 `amount` 是**原始金额**、`settledAmount` 是**asOf 时点已核销**、`outstanding = amount − settledAmount`（asOf 口径）。按 `bizDate` 升序（最老的在前）。

**刻意不返回 `status`**：单据表里的 `status` 是「当前」状态（`SETTLED`/`PARTIAL`），历史时点查询下会出现「状态=已结清、未结=6000」的自相矛盾。要回答「结清与否」，看 `outstanding` 即可（asOf 时点等于 0 的行本来就不会出现）。

### 5.3 权限

两个接口都 `@PreAuthorize("hasAuthority('report:analysis')")`——**沿用这张报表原来所在的权限码**。

为什么不用 `fin:report`：账龄页一直挂在「经营分析」菜单下，换权限码要同时改路由、手写菜单、角色授权三处（坑 49），
而 `report:analysis` 是既有角色已经拿到的码。**一套口径、一个端点、一个页面**比"财务报表都归财务模块"的形式更重要。

## 6 口径（最容易被改坏的 8 条）

**① 账龄天数与逾期天数是两个数，别混**
- `ageDays = asOf − 基准日`（`basis=BIZ_DATE` 取 `biz_date`，`DUE_DATE` 取 `due_date`）——回答「这笔账挂了多久」
- `overdueDays = asOf − due_date`——回答「超过约定付款日几天」
- 分档用 `ageDays`，`overdueAmount` 与 `maxOverdueDays` 用 `overdueDays`。一个客户可以有「账龄 20 天但已逾期 5 天」（出库 20 天前、账期 15 天），这很正常，不是 bug。

**② 只统计未结清，余额是「asOf 时点」的而不是当前值**

`outstandingAt(asOf) = amount − settledAt(asOf)`；`outstandingAt <= 0` 的行**不进账龄表**（一分不欠的不该占一行）。

**③ `settledAt(asOf)` 靠核销流水重放，不能用 `fin_receivable.settled_amount`**

```sql
SELECT COALESCE(SUM(amount), 0)
  FROM fin_settlement
 WHERE settle_type = ? AND target_id = ?
   AND deleted = FALSE
   AND COALESCE(settle_date, created_time::date) <= :asOf
   AND (status <> 'REVERSED' OR COALESCE(reversed_date, updated_time::date) > :asOf)
```
第二行条件的意思是：**「当时还没被作废」的核销才算数**。一笔 6 月收的款、12 月才作废，问 9 月的账龄时必须算它已经收到了（作废发生在查询时点之后）。直接用 `status='NORMAL'` 会把历史时点算成「一直没收钱」。

**④ `asOf` 只约束「发生」与「核销」，不查恢复不了的金额变更**

时点 `asOf` 下，应收单集合 = `deleted = FALSE AND COALESCE(biz_date, created_time::date) <= asOf`；`amount` 取当前值。为什么：`amount` 会因退货冲减（`reduceReceivable`）或红字发票变小，但**没有金额变更历史表**，无法还原「当时是多少」。这是已知近似，页面「截止日」旁给一句提示文案。

**⑤ 基准日为空的兜底：`COALESCE(biz_date, created_time::date)`**

V58 之前的行只有 `created_time`；`due_date` 也可能为空（M12 时期的历史行，M38 之后才强制生成）。两处都 `COALESCE` 到 `biz_date` / `created_time`，**不允许出现「NULL 导致整行被分档 SQL 丢掉」**（坑 40 的同类沉默失败）。

**⑥ 分档边界是「含上界」**

`ageDays = 30` 落 `0-30`，`31` 落 `31-60`，`90` 落 `61-90`，`91` 落 `90+`。四档金额之和 **必须等于** `outstanding`（测试里锁死，否则用户会看到「分档加起来对不上合计」）。

**⑦ 不做 join，一律「单表取行 → 内存归集」**

租户拦截器给 join 里每张表都拼 `tenant_id` 会歧义（M29 踩过）。做法：
1. `fin_receivable`（或 `fin_payable`）按条件取行 → 内存 map（id → 单）
2. `fin_settlement` 按 `settle_type + settle_date <= asOf` 取全部相关行 → 按 `target_id` 聚合
3. 逐单算 `outstandingAt`，过滤掉 ≤ 0
4. 按 `partner_id` 聚合到行
5. 客户/供应商名 `selectBatchIds` 一次取（`IN` 按 500 分片）
6. 排序 + 汇总

**⑧ 汇总口径与展示过滤必须一致**

`minOutstanding` / `keyword` 过滤掉的行，**不进 `total`**。理由与坑 41 相反的那一半：账龄表的 `total` 语义是「当前筛选结果的合计」（用户拿来对数），不是「全账套合计」。这一点要在接口注释里写清，避免后人按 M40 的「汇总一律全量」改坏。

## 7 自审

### Q1 为什么不直接 `SELECT ... GROUP BY customer_id` 一条 SQL 出来？
三个原因：① `settledAt(asOf)` 需要核销流水聚合再做差，一条 SQL 要两层聚合 + 条件求和，可读性差；② 租户拦截器对 join 有歧义风险（口径⑦）；③ 未结行过滤必须在「差之后」，SQL 里要先算 `HAVING` 再与另一表对不上（坑 41）。内存归集在这个量级（真机应收 ~40 行、核销 ~30 行）零成本，且测试好写。

### Q2 为什么要加 `biz_date`，不能就用 `due_date − 账期` 反推？
不能。账期是**当前**主数据（客户 `credit_days` / 订单 `payment_days`），历史单据的账期可能已经改过；反推出的发生日会随主数据漂移，账龄表就成了「一改账期，历史账龄全变」。落 `biz_date` 是唯一稳的做法（SAP 的 `ZFBDT` 基日期同理）。

### Q3 加 `reversed_date` 是不是过度设计？用 `updated_time` 不行吗？
`updated_time` 只是「最后一次更新」，任何无关更新（改备注、改结算方式）都会刷新它，用它当「作废时间」是隐式约定。多一列 `DATE` 成本极低，换来的是「作废时点」这个业务事实可查询、可审计（`SELECT * FROM fin_settlement WHERE reversed_date IS NOT NULL` 就是作废清单）。

### Q4 为什么 `asOf` 不允许晚于今天？
未来时点的账龄没有意义（余额还没发生），而允许会带来「负账龄」这种没人能解释的显示。直接 `10001` 拒掉，文案「截止日不能晚于今天」。

### Q5 已全额核销的单还要不要留在明细里？
不留（口径②）。明细表是「还欠着的单」，看历史请把 `asOf` 调到核销之前。测试里锁「全额核销后该单从汇总与明细同时消失」。

### Q6 一个客户既有应收又有应付，会不会互相抵扣？
不会。应收应付两条独立链路，账龄表**分 tab、分别汇总**，不做净额。净额是「往来对账」的活（SAP 的 `FBL5N` 也分借贷方余额）。

### Q7 要不要显示「已开票金额」？
不做。账龄回答「欠多久」，开票状态是另一维度（发票页已有）。混进来会让列数爆掉（坑 59 的教训：先问能不能不加列）。

### Q8 `keyword` 匹配编码和名称，要不要走 `partnerId` 的 `IN` 预筛？
要。顺序是「先在客户/供应商表按 keyword 查出 id 集合 → 再筛单据」。如果反过来（先取单据再过滤名称），银行客户几百家时会把全量单据拉进内存。空集合直接返回空页。

### Q9 性能与索引
真机量级：应收 40 行、应付 30 行、核销 40 行，全量内存计算 < 5ms。索引只为将来：`(tenant_id, biz_date)` 支持「asOf 之前」扫描。**不加索引在 `customer_id` 上**——已有 `idx_fin_receivable_customer`。

### Q10 要不要新增权限码 `fin:aging`？
不加，复用 `fin:report`。理由：账龄与资产负债表/利润表同属「财务报表」，拆一个新码意味着要新插权限行（坑 48/56 的取号风险）+ 给所有现有角色补授权，收益为零。

### Q11 前端为什么用 tab 而不是「类型」下拉？
应收/应付是两张固定报表，用户习惯是「先看应收，再看应付」，tab 比下拉少一次交互、且能记住上次 tab。与 M40 存货成本页两个 tab 的做法一致。

### Q12 明细抽屉要不要显示核销记录？
不显示。核销明细在应收/应付页的「核销」入口已有（`GET /finance/settlements?targetId=`）。抽屉只回答「这张单什么时候发生、什么时候到期、现在还欠多少、逾期多久」。

### Q13 逾期天数怎么算「最长」？
`maxOverdueDays = max(overdueDays)`，只取 `overdueDays > 0` 的行；全未逾期时为 `0`（不是 `null`）。前端 `0` 显示 `—`，避免「0 天」误导成「刚好今天到期」。

### Q14 与资产负债表「应收账款」对得上吗？
**不完全对得上，这是设计如此**。资产负债表取 1122 科目余额（含未审核出库的应收？不含；含发票调整、红冲），账龄表取 `fin_receivable` 未结余额。差异来源：① 坏账/红包冲减凭证 ② 期初余额录过 1122 的账套 ③ M12 之前手工凭证。所以**账龄表不做「与总账对账」的功能**（M40 的成本台账做了，因为它有流水可回放；这里没有）。前端不放对账提示条，避免制造假问题。

### Q15 期初应收（M34 期初余额）会不会进账龄？
不会。`fin_receivable` 里没有期初余额行，期初只进总账（凭证）。所以「账龄合计 ≠ 1122 余额」在录过期初的账套里是必然的。要不要补？**不补**——期初余额没有单据日期、没有到期日，硬造一条「期初应收」行等于伪造单据。文档和页面都不提这件事，只在设计里留痕（本条）。

## 8 前端（改造，不新建页面）

**决策**：不新建 `/finance/aging` 页面，直接改造 `views/report/Analysis.vue` 的第一 tab「应收应付账龄」。

理由：这个 tab 已经存在、已经挂在菜单里、已经被角色授权。新建页面 = 再改路由 + 手写菜单 + 权限三处（坑 49），
并且会留下两个显示不同数字的账龄表。**同一件事只留一个入口。**

改动清单：

- `src/api/report.ts`：`AgingRow`/`AgingResponse` 换成 `AgingPartnerRow`/`AgingTotal`/`AgingSummary`/`AgingDetailRow` + `AgingType`/`AgingBasis`；
  `agingReport` 参数扩展（`type`/`asOf`/`basis`/`partnerId`/`keyword`/`minOutstanding`/`onlyOverdue`），新增 `agingDetailReport`。
- `views/report/Analysis.vue` 账龄 tab：
  - 工具条：应收/应付、截止日（禁选未来）、账龄基准（按业务日期 / 按到期日）、编码名称关键字、金额下限、「只看逾期」、查询
  - 四个指标卡：未结合计、其中逾期、未结单据（张/家）、数据口径（按业务日期 / 按到期日）
  - 表格 9 列：往来单位（编码 + 名称，`min-width 200`）、0-30、31-60、61-90、90 以上、**未结合计**、其中逾期、最长逾期、单据数、操作
  - 金额格 0 显示 `—`；逾期金额与 90+ 标红；`money()` 千分位
  - **四档合计条**：表格下方一条 `sum-bar`，把四档与未结合计并排放，让「四档之和 = 未结合计」肉眼可对
  - 点「明细」开 1000px 抽屉：单号、业务单号、业务日期、到期日、账龄、逾期、原始金额、已核销、未结（不显示状态，见 §5.2）
  - 底部 note 讲清「账龄 ≠ 逾期」「已核销按时点重放」「金额取当前口径」

列宽核算（坑 59）：200 + 118×3 + 122 + 118 + 96 + 80 + 80 = 1050，1560 视口减侧栏仍有余量。

**不做的**：CSV 导出（这条报表用户是「看结构 + 点明细追单」，不是拉去 Excel；真要导出，明细抽屉里另做更合适）、
快捷区间（本月/本季/本年）——截止日就一个日期，快捷区间收益低。

## 9 测试（`ArapAgingTest`，13 例）

全部跑真实 PostgreSQL 18（Testcontainers），数据用 `ensureReceivable`/`ensurePayable` + 直接插 `fin_settlement` 构造
（不走 `settle`，避免与凭证、会计期间耦合，才能精确控制 `settle_date` 与作废日期）。

| # | 用例 | 锁什么 |
|---|---|---|
| 1 | 单张未结落 0-30 档 | 未逾期时 `overdueAmount=0`、`maxOverdueDays=0` |
| 2 | 四档边界 30/31/60/61/90/91 | 边界含上界；**四档之和 = 未结合计** |
| 3 | 部分核销 | 未结 = 金额 − 已核销；仍占一行 |
| 4 | 全额核销 | 汇总与明细同时消失 |
| 5 | 核销日期晚于 asOf | 历史时点仍是全额未结 |
| 6 | 核销早于 asOf、作废晚于 asOf | **历史时点算已收到**（口径③的核心） |
| 7 | 作废早于 asOf | 历史时点算未收到 |
| 8 | `basis=DUE_DATE` | 同一单据从 90+ 换到 0-30；逾期天数不变 |
| 9 | 逾期列 | `overdueAmount` 只算过期部分、`maxOverdueDays` 取最大；明细按业务日期升序 |
| 10 | `asOf` 晚于今天 | 10001「截止日不能晚于今天」 |
| 11 | keyword / minOutstanding / onlyOverdue | 过滤后 `total` 同步缩小；keyword 命中不到时返回空表不报错 |
| 12 | 应付侧同构 | 90+ 与 0-30 各一行；应收侧查不到应付数据 |
| 13 | 已核销 > 金额（数据异常） | 未结为负时不进账龄表 |

外加 `PaymentTermTest` 的验收锚点改造：原来断言「逾期 45 天落 31-60 档」，现按新口径断言
「逾期待 45 天（不是 75）、账龄 105 天落 90+ 档」——账期传导依然被锁死，且比原来更准。

## 10 明确的风险与近似

1. **`amount` 无历史**（口径④）：退货冲减、红字发票之后，历史时点的「原始金额」显示为当前值。页面提示「金额为当前口径」。
2. **`biz_date` 回填是近似**（V58 之前的历史行用 `created_time`）。
3. **期初应收不在账龄表内**（Q15）。
4. **不做净额、不做坏账计提、不做区间可配**（§3）。

## 11 交付清单

**迁移**：`V58__ar_ap_aging.sql`（3 列 + 2 索引 + 历史回填）。

**common**：`spi/PartnerDirectory.java`、`spi/PartnerRef.java`（往来单位编码名称只读查询，finance 不依赖 base）。

**base**：`support/PartnerDirectoryImpl.java`（客户/供应商 load + keyword search）。

**finance**：`service/AgingService.java`（口径全部在这里）、`dto/AgingSummary|AgingPartnerRow|AgingTotal|AgingDetailRow.java`；
`entity/FinReceivable|FinPayable` 加 `bizDate`、`entity/FinSettlement` 加 `reversedDate`；
`dto/ArapCreateRequest` 加 `bizDate`；`ArapService` 写入 `bizDate` 与 `reversedDate`。

**sales / purchase**：`SalesDeliveryService` 传 `bizDate = deliveryDate`、`PurchaseReceiveService` 传 `bizDate = receiveDate`。

**report**：删除 `dto/AgingResponse|AgingRow` 与 `AnalysisService.aging` 旧实现；`AnalysisService.aging/agingDetail` 改为委托 `AgingService`；
`AnalysisController` 新增 `/aging`（扩展参数）与 `/aging/detail`，权限沿用 `report:analysis`。

**前端**：`api/report.ts` 新类型与 `agingDetailReport`；`views/report/Analysis.vue` 账龄 tab 重写（工具条/指标卡/9 列/四档合计条/明细抽屉）。

**顺带修掉的既有缺陷**：`SalesCreditService.assertAllowed` 对已归档客户直接抛「客户不存在」，
把 M38「客户查不到也要能补出库」的路径堵死（`PaymentTermTest.missingCustomerFallsBackToThirty` 挂了）。
改为客户查不到时跳过信用管控并记日志；预检 `check()` 仍要求客户存在。

**测试**：`ArapAgingTest` 13 例 + `PaymentTermTest` 9 例改造。

## 12 自审记录

### Q16 为什么删掉 report 的旧实现，而不是保留两套？
两套账龄表会给出不同数字（旧的按逾期分档、读当前已核销额；新的按账龄分档、按时点重放）。
用户看到两个页面两个数字，会先怀疑系统坏了。旧实现的三处口径都是错的，没有保留价值。

### Q17 为什么 `AgingService` 放 finance 而不是 report？
数据全在 finance（应收/应付/核销），口径也只服务这一张报表。放 report 会让 report 承载业务口径，
而 report 本该是"取数与展示"。现在 report 只做入口与权限，符合「reports 不反向定义业务口径」。

### Q18 `PartnerDirectory` 的 SPI 是不是过度设计？
不。finance 不依赖 base（模块间不互相依赖），而账龄表需要：① 按名称/编码关键字搜索（服务端过滤，不能只查前 200 家）
② 批量回填编码与名称。SPI 是项目已有的模式（`PurchaseOrderTrace`/`ProductionVoucherPort`/`ReturnAmountTrace`），
实现只有 base 一个，但代码按「多实现要遍历」写（坑 53），将来拆模块不会返工。

### Q19 明细为什么不返回 `status`？
单据表的 `status` 是"当前"状态。查历史时点会出现「状态=已结清、未结=6000」的自相矛盾。
结清与否看 `outstanding` 就够（asOf 时为 0 的行本来就不出现）。已在 §5.2 写明。

### Q20 四档合计条有必要吗？
有。用户对账龄表的第一反应是"加起来等于总数吗"。表格里 4 档 + 合计分散在 5 列，眼睛对不上；
单独一条把 5 个数并排，一眼可比。这是测试断言（四档和 = 未结）的界面投影。

## 13 与 SAP / 用友的差异（坦白）

| 能力 | SAP `S_ALR_87012178` | 用友账龄分析 | 本设计 |
|---|---|---|---|
| 时点重放 | 有（key date） | 有 | 有（核销流水重放） |
| 账龄基准可切 | 有 | 有 | 有（业务日期 / 到期日） |
| 金额历史 | 有（按凭证） | 有 | **无**（`amount` 无变更历史，见 §10） |
| 分档可配 | 有 | 有 | **固定 4 档** |
| 坏账准备 | 有 | 有 | **不做** |
| 按业务员/项目分组 | 有 | 有 | **不做**（无主数据） |

差的三项都是"要新建主数据或变更历史表"的，与"只对齐中小企业核心流程"的原则一致。

## 14 交付验收记录（2026-12-22）

**落地形态**：`AgingService`（finance）+ `PartnerDirectory`/`PartnerRef`（common.spi）+ `PartnerDirectoryImpl`（base）；`AnalysisService.aging/agingDetail` 薄委托，report 旧实现与 `AgingResponse`/`AgingRow` 已删；接口 `/api/v1/reports/aging`（7 参数）+ `/api/v1/reports/aging/detail`，权限 `report:analysis`；前端重写 `Analysis.vue` 账龄 tab（含 `sum-bar` 四档合计条与 1000px 明细抽屉）。

**迁移 V58**：`fin_receivable.biz_date`、`fin_payable.biz_date`、`fin_settlement.reversed_date` 三列 + 2 索引 + 历史按 `created_time::date` 回填。

**测试**：`ArapAgingTest` 13 例；`PaymentTermTest` 9 例改造后复跑；本次复跑的 4 类 39 例全绿。累计 55 类 / 490 例。

**真机**：
| 项 | 接口 | SQL 直查 |
|---|---|---|
| 应收未结 | 2610（4 家 / 17 张） | 2610.0000（17 行） |
| 应付未结 | 62115.3（4 家 / 21 张） | 62115.3000（21 行） |

- 四档之和 = 未结合计，两侧均成立；
- `basis=DUE_DATE`：应收分档 `1710 / 800 / 100 / 0`，四档和仍 2610（基准切换生效且不破坏守恒）；
- `asOf=2026-12-01` → 0 行；`asOf=2027-01-01` → `10001 截止日不能晚于今天`；
- 明细 `CUST-001` 三行，出现「账龄 1 天 / 逾期 52 天」这类组合，证明两个天数确实分开算。

**浏览器回归**：`yichen-drama/e2e/m50-check.mjs`，19 项全 OK，0 `pageerror`、0 接口 `code≠0`。两个脚本层面的坑：`el-radio-button` 要点 `__inner`（点 `input` 被 span 拦）；`Analysis.vue` 三个 tab 的表体都在 DOM（`v-show`），计数必须加 `:visible`（同坑 33 一族）。

**已知近似（已在 §10 声明，验收时不要当缺陷）**：历史行 `biz_date` 为回填值，真机旧单全部落 0-30 档；`amount` 无变更历史，历史时点显示当前金额。
