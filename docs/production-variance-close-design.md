# M87 生产成本差异期末结转（5002 → 存货 / 销售成本）

> 所属里程碑：M87（ERP）
> 上游：M59-A/B（分项落库 + 制造费用归集分配）、M86（完工凭证按材料/工费拆行 + 5001 口径订正）、M76（生产成本月结报表）、M21-C-1（成本重估的已实现差额进 6401）、M33（期末结转损益）、M58（关账前检查清单）
> 对标：SAP CO「差异结算（variance settlement，差异按库存/销售比例分摊）」、用友 U8「成本差异结转」、金蝶 K/3「生产成本差异分配」、Oracle Cost Management「cost adjustment / variance distribution」；Odoo 无此动作（其成本实时按实际发生额计价，不产生差异科目）。

## 1. 问题

M86 之后，完工入库凭证已经拆成「借 1405 / 贷 5001 材料 / 贷 5002 工费」，5001 不再机制性挂贷方余额。代价是 **5002 变成新的残额容器**：

| 真机（2026-12-26，`fin_voucher_line` 按 biz_type 汇总 5002） | 借 | 贷 | 净额 |
|---|---|---|---|
| `OVERHEAD_ALLOC` 制造费用分配（借 5002 / 贷 5101） | 8,000.0000 | 0 | +8,000.0000 |
| `COST_ADJUST` 成本重估（借 1405/6401 / 贷 5002） | 0 | 7,999.9929 | −7,999.9929 |
| `PROD_SPLIT_FIX` M86 口径订正（借 5001 / 贷 5002） | 0 | 1,081.5604 | −1,081.5604 |
| **合计** | | | **−1,081.5533** |

三项各有明确来源：分配把费用从 5101 搬进 5002（借方），重估把费用搬进存货（贷方），两者基本对冲（差 0.0071 是 58 批分摊的尾差）；**M86 订正把历史完工遗留的工费残额 1,081.5604 从 5001 搬到了 5002**。M86 §1.3 当时就把话说死了：「只要 `5001 + 5002 + 5101` 的合计由流水决定，把工费在三个科目之间怎么摆都改不了存货合计」，并把「M87 期末差异分摊」列为后续路线——本文就是那条路线。

问题在于：**5 开头科目不参与期末结转损益**（M51 定的判据是「编码 6 开头才是损益」，见 `BalanceSheetService.isProfitAndLoss`），5001/5002/5101 的余额被资负表算进「存货」（`BalanceSheetService` 第 69 行）。所以 5002 的 −1,081.5533 会**永久挂在存货行里**：

- 期末不收口，下期继续叠（新完工又贷 5002）；
- 财务在资负表上看到「存货」里混着一笔说不清的成本差异，既不能解释也不能动；
- M76 的生产成本月结报表已经有两条异常项在报这件事：`WIP_NEGATIVE`（WARN，「期末在制为负 −1,081.5533」，判据是 5001+5002+5101 合计为负）和 `VARIANCE_UNSETTLED`（INFO，文案原话「目前没有期末分摊机制，这笔差异会一直挂在资产端存货里」）—— **报表把问题报得很准，但系统没有解法**，`VARIANCE_UNSETTLED` 的文案本身就是一句自认。

## 2. 现状核实（动手前先确认，避免重复造）

| 已有能力 | 位置 | 结论 |
|---|---|---|
| 按入库流水粒度重估、已出库部分差额自动进 6401 | `InvCostAdjustService.adjustByInbound` / `adjustFullyRealized` | **可直接复用**：差异分摊落到批次后，「在库部分改 1405、已销部分进 6401」是它本来就干的事 |
| 重估凭证正负双向出分录（差额 > 0 借 1405/6401 贷 5002，< 0 反向） | `CostAdjustVoucherPoster.addDiffLine` | **零改动**：差异为负（5002 贷方余额）时自动反向 |
| 「逐条重估 + 批次留痕 + 反做 = 设回原目标」的完整形态 | `OverheadService.apply` / `reverseAllocation`（M59-B） | **照抄结构**：本组件是同构的第二次应用 |
| 每批已生效的重估差额（key = 入库流水 id） | `OverheadService.effectiveAdjustments`（走 `COST_ADJ` 流水的 `biz_id`） | 复用同一口径（不能读 `inv_cost_adjust.trans_id`，那是调整流水自己的 id，M59-A §10.1 偏差 2） |
| 关账检查 SPI + 5101 检查项范式 | `PeriodCloseCheck` / `OverheadUnallocatedCheck` | 照抄一个 5002 检查项，零新菜单 |
| 期间余额取数 | `FinVoucherMapper.selectPeriodDebitBalance` | 它是**本期发生额**（`to_char(voucher_date,'YYYY-MM')=period`），本组件要「截至期末累计」，需新增一个方法 |
| PERIOD_CLOSING 结转损益 | `ProfitTransferService` | 5 开头不在结转范围（判据 6 开头），所以它**不会**替我们结平 5002 |
| 月结报表的差异异常项 | `ProductionCostSummaryService.buildAnomalies` | `VARIANCE_UNSETTLED`（INFO）已在报「没有期末分摊机制」，M87 落地后**这条文案必须改**（D17），否则它就成了假话 |

## 3. 方案取舍

| 方案 | 结论 |
|---|---|
| 不处理，让 5002 长期挂账 | ❌ 存货里混着说不清的数；M76 报 WARN 却无解法，等于把问题永久化 |
| **一张凭证：借/贷 5002，对冲 6401（最初设想的形态）** | ❌ **会算出「资产和权益同时凭空增加」**，见 §3.1，已自我推翻 |
| 一张凭证：借 5002 / 贷 1405（冲减存货） | ❌ 1405 必须与流水恒等（坑 40/75 的对账恒等式），手工调金额会让 `bookedVariance` 变差，且指数不清「减了哪一批」 |
| 结转到 5001（搬回去） | ❌ M86 刚搬出来，方向相反；且 5001 是在制，差异不是在制 |
| 改资负表口径：5002 从「存货」移到「本年利润」 | ❌ 5001/5002/5101 同属成本类，单独把 5002 挪走会让「存货 = 在制 + 费用池」的口径分裂；M51-B 已把三者一起定死在存货行 |
| **按完工入库成本比例把 5002 余额分摊回入库流水，逐条走 `adjustByInbound`** | ✅ 采用。在库批次改 1405（存货回到真实成本、流水恒等），已销批次自动进 6401（M21-C-1 现成能力），5002 自然归零 |
| 按「数量」或「工费分项」比例分摊 | ❌ 工费分项真机 69 笔完工里 65 笔为空（`RECEIPT_UNSPLIT`），按它摊会把差异全压到 4 笔上；数量与金额无关。**用「当前成本金额」比例**，等价于「按存销金额比例」 |
| 分摊对象只取本期完工入库 | ❌ 5002 余额是**累计**的（含 M86 搬来的历史残额），只摊本期批次会让本期批次承担历史差异 |
| 一期多次累加结转 | ❌ 与 M59-B D18 同因（多次累加后说不清「哪次摊的」），且余额口径会与批次成本互相追逐 |

### 3.1 为什么不能「一张凭证借 5002 / 贷 6401」（必须写清，避免后人照抄）

设 5002 余额 B = −1,081.5533（贷方），直接「借 5002 1,081.5533 / 贷 6401 1,081.5533」：

- 资产端：5002 是「存货」行的**减项**，把它抹平 → 存货 **+1,081.5533**；
- 权益端：6401 贷方 → 成本减少 → 利润 **+1,081.5533**。

报表仍然平衡，但**资产与利润同时凭空长出来 1,081.5533**。经济含义上这只在「差异对应的产品全部已售出」时成立；真机 5002 的余额里大部分对应的是**仍在库**的完工批次（历史完工入库尚未销售），把它们的成本差异退给利润，等于「把存货成本虚增、利润虚增」一起做出来。

正确做法必须按批次区分在库 / 已销，这正是 `adjustByInbound` 内部 `adjustFullyRealized` 在算的东西。**这是一个「用已有链路的正确语义」而不是「新写一套分摊公式」的选择。**

### 3.2 与 M59 不做清单第 7 条的关系

M59 §8 第 7 条写的是「差异按存销比例自动结转——已出库部分由 M21-C-1 的 realizedDiff 直接处理，不再造第二套」。本组件**不造第二套**：它就是把差异喂给同一条重估链路，让 M21-C-1 去分在库/已销。区别只是「差异的来源」从「重估目标金额」变成「5002 的残额」。

## 4. 口径（D1–D18）

| 编号 | 决策 | 理由 |
|---|---|---|
| D1 | 动作 = `POST /finance/production/variance-close {period}`：把 5002 **截至期末**的余额一次分摊完；`/rollback` 反做。权限沿用 `fin:period:closing` | 与 M86 订正同一个权限（同一个「期末收口」语境），零新权限码（坑 49） |
| D2 | 余额 B = `Σ(5002 借 − 贷)`，`voucher_date <= 期末`，`v.status='POSTED' AND deleted=FALSE`，**不按 biz_type 过滤** | 结转自身也走 `COST_ADJ`，无法用 biz_type 排除；靠「结完余额必为 0、再结必须先反做」保证不重复 |
| D3 | 分摊对象 = 截至期末的全部完工入库流水（`trans_type='MES_IN'`、`biz_type='MES_WORK_ORDER'`、`source_biz_no IS NULL`、`quantity > 0`、`COALESCE(trans_time, created_time) < 期末+1 天`），**不限于本期** | 余额是累计的，批次也必须累计（§3 取舍） |
| D4 | 分摊基数 = 该批**当前成本** = `cost_amount + 该批已生效 COST_ADJ 差额累计`；按基数占比分摊，**最后一条取剩余吸收尾差**，断言 `Σ分摊 = B` | 与 M59-B D14/D17 同款：起点必须是当前成本，否则把已有重估抹掉；尾差不掉 1 分（坑 36） |
| D5 | 方向：B > 0（借方余额，实际费用大于估入）→ 每批目标 `+share`（费用补进存货/成本）；B < 0（贷方余额，估入大于实际）→ 目标 `−|share|`（冲减存货/成本） | 由 `CostAdjustVoucherPoster` 自动出反向分录，poster 零改动 |
| D6 | 单批下调上限：目标金额必须 `> 0`（`adjustByInbound` 的硬校验）。可摊上限 = `当前成本 − 0.0001`。分摊用**水位法**：一轮按基数比例分，触顶批次固定下来、剩余额度在其他批次间按比例再分，重复到摊完；若全部批次都触顶仍有剩余（`|B| > Σ当前成本`），**拒绝** `30002` 并给出可分摊上限 | 差额为负（冲减）且某批成本很小时会撞「目标金额必须 > 0」；水位法保证「按比例」与「不写负成本」同时成立。余额绝对值大于全部批次成本只可能出现在历史记账错乱场景，硬拒比把批次成本写成 0 更能暴露问题 |
| D7 | 已全部出库的批次：由 `adjustByInbound` 内部转 `adjustFullyRealized`，差额全额进 6401、并把 `COST_ADJ` 流水（数量 0、金额 = 差额）写回，供 `effectiveAdjustments` 认账 | 复用，不重写；不写回调整流水会让重复结转叠账（坑 90 同源） |
| D8 | 幂等：新表 `inv_cost_variance_close` 的 `uk(tenant_id, period) WHERE deleted = FALSE` 保证一期一张；`APPLIED` 状态下再结 → `30002`「本期已结转（CGxxxx），请先反做」 | 与 M59-B D18、M86 订正一致 |
| D9 | 反做 = 逐条 `adjustByInbound(oldTargetAmount)`（重估可逆，**设回**而不是减差额）+ 状态 `REVERSED`；**不冲销历史 COST_ADJ 凭证** | 反向重估会生成反向凭证，5002 自动复原；历史凭证记录的是「当时真发生过的动作」，冲销反而丢证据（M59-B D9 同款） |
| D10 | 关账：只拦「已关账」（`periodClosed` → `30004`「期间 X 已关账，不能结转生产成本差异」）；**不要求期间已结束**；凭证日期 = `min(期末, 今天)` | M86 坑 159 的正面应用：12 月未结束也要能跑；期末日是未来时凭证落未来会让「截至今天」的资负表看不见 |
| D11 | `|B| < 0.01` → `30002`「5002 本期无余额可结转」，不落空凭证、不落表 | 坑 45：0 金额不要塞给下游 |
| D12 | 关账检查新增 `PROD_VARIANCE_UNCLOSED`（WARN，order 86，finance 实现）：截至期末 5002 **累计**余额 ≠ 0 时报「生产成本差异未结转」。与 M76 月结报表里既有的 `VARIANCE_UNSETTLED`（INFO）是**两个层级**：报表是「事后看见」，关账清单是「事前拦一下」，与 5101 的 `OVERHEAD_UNALLOCATED` 同范式 | 照抄 `OverheadUnallocatedCheck`；必须用累计口径而不是 `selectPeriodDebitBalance`（本期发生额），否则「本期没新业务、残额还在」查不出来 |
| D13 | 零新权限码、零新菜单、零新路由 | 接口挂 `ProductionCostController`（M86 已建），前端挂 `/report/production-cost`（M76 已建） |
| D14 | 表 `inv_cost_variance_close`（期间批次）+ `inv_cost_variance_close_line`（批次明细），字段照 `inv_overhead_allocation*` 形态，**多两个分段金额** `stock_amount / realized_amount`（本次分摊到在库 / 已销的部分），供页面解释 | 不复用 `inv_overhead_allocation`：它的 `collect_id NOT NULL` + `base_type` 语义是「制造费用分配」，硬塞会让两种动作共表、页面互相干扰（坑 62 的教训是「同一口径不要两张表」，这里是**两种动作**） |
| D15 | 试算接口返回：`balance`（B）、`candidateCount`、`candidateCost`（Σ当前成本）、`stockShare / realizedShare`（按各批在手比例预估）、`maxClosable`（可摊上限）、`alreadyClosed`（已结转批次号/金额）、`voucherDate` | 前端在按钮前要能解释「会发生什么」，尤其是余额为负（冲减）时 |
| D16 | 两道校验：① **分摊额必须等于凭证实际净额**（`Σshare` 对 `Σadjust.diff + Σadjust.realizedDiff`，容差 0.05）——不等说明有批次的库存单价已触底、diff 被收敛，抛 `10005` 并要求先重建库存成本；② **分摊后 5002 必须接近 0**（`CLOSE_TOLERANCE = 0.05`，64 批各 4 位舍一次会留 0.0029~0.0106 的尾差，0.01 的旧阈值会让摊平过的期间永远结不过去）。任一不满足整单事务回滚 | 与 M86 订正的「重算后校验」同款；尾差若超出 0.05 说明批次集合取错了（例如某批被排除），必须暴露 |
| D17 | **M76 月结报表同步（含既有异常项文案改写）**：`ProductionCostAccountView` 加 `closedAmount`（只 5002 有值），`diff = actual − should − adjustAmount − closedAmount`；页面三科目表加「已结转」列；**既有异常项 `VARIANCE_UNSETTLED` 的文案必须改**——现在写的是「目前没有期末分摊机制，这笔差异会一直挂在资产端存货里」，M87 之后这句话变成假话，改为「可点下方『② 差异结转』把差异摊回在库批次（进存货）与已销批次（进销售成本）」。**符号定义**：`closedAmount = −balance_amount`（即「结转使该科目净额变化了多少」，带符号；真机 B=−1,081.5533 → `closedAmount = +1,081.5533`）。校验：结转后 `actual=0`，`diff = 0 − 878.1471 − (−1,081.5604) − 1,081.5533 = −878.14`，与结转前**一字不差**（只差 0.0071 的尾差） | 结转后 5002 实记变 0，报表若不认结转额，会立刻报「应记 878 / 实记 0 / 差 −878」，用户刚结完就冒出新的红字差异。与 M86 加 `adjustAmount` 同因（坑 54：同一科目的「履行口径」与「结账口径」要分开算） |
| D18 | 页面与文档文案**不允许写「不改存货合计」**（M86 订正的文案可以，M87 不行） | 结转的真实效果是：在库部分回填/冲减 1405，已销部分进 6401，**存货合计变化 = ±已销部分**（方向依余额符号，见 §3.1 的推导）。抄 M86 的文案会让财务以为存货一分不动 |

## 5. 数据模型（V82）

```sql
CREATE TABLE inv_cost_variance_close (
    id             BIGINT PRIMARY KEY,
    tenant_id      BIGINT NOT NULL,
    doc_no         VARCHAR(32) NOT NULL,            -- CG{yyyyMM}-{seq}
    period         VARCHAR(7)  NOT NULL,            -- yyyy-MM
    balance_amount DECIMAL(18,4) NOT NULL,          -- 结转前 5002 余额（借正贷负）
    total_amount   DECIMAL(18,4) NOT NULL,          -- 分摊总额 = |balance_amount|
    stock_amount   DECIMAL(18,4) NOT NULL DEFAULT 0, -- 落在在库批次的部分
    realized_amount DECIMAL(18,4) NOT NULL DEFAULT 0,-- 落在已销批次的部分
    candidate_count INT NOT NULL DEFAULT 0,
    candidate_cost  DECIMAL(18,4) NOT NULL DEFAULT 0,
    status         VARCHAR(16) NOT NULL DEFAULT 'APPLIED',  -- APPLIED / REVERSED
    voucher_date   DATE,
    remark         VARCHAR(500),
    version        INTEGER DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted        BOOLEAN DEFAULT FALSE
);
CREATE UNIQUE INDEX uk_inv_cost_variance_close ON inv_cost_variance_close (tenant_id, period) WHERE deleted = FALSE;
CREATE UNIQUE INDEX uk_inv_cost_variance_close_doc ON inv_cost_variance_close (doc_no);

CREATE TABLE inv_cost_variance_close_line (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT NOT NULL,
    close_id          BIGINT NOT NULL,
    line_no           INT NOT NULL,
    trans_id          BIGINT NOT NULL,              -- inv_transaction.id（完工入库流水）
    work_order_no     VARCHAR(64) NOT NULL,
    material_id       BIGINT NOT NULL,
    material_name     VARCHAR(100),
    quantity          DECIMAL(18,4) NOT NULL,
    base_value        DECIMAL(18,4) NOT NULL DEFAULT 0,  -- 该批当前成本（分摊基数）
    share_amount      DECIMAL(18,4) NOT NULL DEFAULT 0,  -- 本次分摊额（借正贷负，与余额同向）
    old_target_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    new_target_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    realized_qty      DECIMAL(18,4) NOT NULL DEFAULT 0,  -- 该批已出库数量（分摊时点在手之外的部分）
    stock_amount      DECIMAL(18,4) NOT NULL DEFAULT 0,  -- 本行落在在库的部分
    realized_amount   DECIMAL(18,4) NOT NULL DEFAULT 0,  -- 本行进 6401 的部分
    adjust_doc_no     VARCHAR(32),                       -- 重估单号
    status            VARCHAR(16) NOT NULL DEFAULT 'APPLIED',
    remark            VARCHAR(500),
    version           INTEGER DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN DEFAULT FALSE
);
CREATE INDEX idx_inv_cost_variance_close_line ON inv_cost_variance_close_line (close_id);
CREATE INDEX idx_inv_cost_variance_close_trans ON inv_cost_variance_close_line (trans_id);
```

`stock_amount / realized_amount` 是「解释字段」：它们由分摊时的在手比例算出，供页面拆成「进了存货多少 / 进了销售成本多少」；实际金额与分录由 `adjustByInbound` 落账（`inv_cost_adjust.realized_diff_amount` 才是权威值；两者不一致时以调整单为准，`line.remark` 记录偏差 —— 见 §9 Q6）。

## 6. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/finance/production/variance-close/preview?period=` | `fin:period:closing` | 试算（不落库） |
| POST | `/api/v1/finance/production/variance-close` | `fin:period:closing` | 结转；body `{period}` |
| POST | `/api/v1/finance/production/variance-close/rollback` | `fin:period:closing` | 反做；body `{period}` |
| GET | `/api/v1/finance/production/variance-close?period=` | `fin:period:closing` | 查该期结转批次（含明细，页面刷新用） |

响应（`CostVarianceCloseView`）：`period / balance / totalAmount / stockAmount / realizedAmount / candidateCount / candidateCost / status / docNo / voucherDate / adjustDocNos[] / lines[] / alreadyClosed`。

`adjustDocNos[]` 是逐批生成的重估单号（`CA…`）：每批重估各出一张 `COST_ADJ` 凭证（M59-B 同形态），页面展示「N 张重估单」并可跳成本重估页看对应凭证。**不额外加「按重估单查凭证号」的 SPI**——那只是为了在页面上多显示一串号，收益不抵复杂度（要改 port、改 poster、改前端）。

## 7. 前端

`yichen-erp-ui/src/views/report/ProductionCost.vue`，在 M86「口径订正」区**下方**新增「差异结转」区（两块按「先订正 5001、再结转 5002」的顺序上下排布，标题带序号）：

- 展示：5002 实际余额（正 = 借方超支 / 负 = 贷方节约）、预计分摊（在库 ¥x / 已销 ¥y）、参与批次数与基数合计、凭证日期；
- 按钮：`结转差异`（余额为 0 时禁用并提示「无余额可结转」）、`撤销结转`（已结转时出现）；
- 确认框：给出「本次将冲减/补记 N 个完工批次的成本，其中在库 ¥x 进存货、已销 ¥y 进销售成本；5001 不动、5101 不动、对方科目 5002 结平为 0」，并要求勾选确认（与 M86 订正同形态）；
- 已结转时显示「已结转 CG202612-001 · 2 张重估单 · 在库 812.34 / 已销 269.22」+ 撤销按钮；
- `api/finance.ts` 新增 `productionVariancePreview / closeProductionVariance / rollbackProductionVariance` 三个方法 + `CostVarianceCloseView` 接口。

配色只用语义令牌（tokens/theme），不写死色值。

## 8. 测试计划（`ProductionVarianceCloseTest`，18 例——真机验收后补了「部分出库批次可精确反做」）

1. 借方余额 100：单批在库 1,000 成本 → 分摊 100、`adjustByInbound` 目标 1,100、凭证「借 1405 100 / 贷 5002 100」、5002 归零
2. 贷方余额 −100（造一张平衡凭证「借 5001 100 / 贷 5002 100」）：单批在库 → 目标 900、凭证「借 5002 100 / 贷 1405 100」
3. 两批按当前成本比例分摊：1,000 / 3,000、余额 400 → 100 / 300；尾差由最后一条吸收（断言 Σ = 400）
4. 已全部出库批次：差额全额进 6401（断言 `realized_diff_amount` 与凭证 6401 行），台账金额不变
5. 部分已出库批次：在库部分改 1405、已销部分进 6401（断言两个金额，`line.stock_amount/realized_amount` 与调整单一致）
6. 批次已有 `COST_ADJ`：分摊起点是当前成本，不抹掉旧重估（D4）
7. 余额为 0 → `30002`「5002 本期无余额可结转」，且不落表
8. 重复结转 → `30002` 带 docNo；反做后再结转 → 成功且金额按新余额
9. 已关账期间 → `30004`；**未结束的当期（12 月 25 日结 12 月）可以结转**（D10，坑 159 反向用例）
10. 凭证日期 = `min(期末, 今天)`：给 11 月补结 → 11-30；结 12 月（今天 12-25）→ 12-25
11. 反做：5002 余额复原、各批目标回原值、状态 `REVERSED`、`inv_cost_adjust` 保留反向单
12. 反做后再结：金额与批次数一致（不叠账）
13. `|B| > Σ当前成本` → `30002` 并给出可摊上限（D6）
14. 单批下调触及 0：目标金额被压到 ≤ 0 时顺延到下一条，不抛「目标金额必须大于 0」（D6）
15. 结转后 5002 恒为 0（`|余额| < 0.01`），且资负表存货合计的变化 **= −sign(B) × realized_amount**（B 为结转前余额；贷方余额时存货增加「已销部分」、借方余额时存货减少「已销部分」，§3.1 的会计恒等式锁死）
16. 关账检查 `PROD_VARIANCE_UNCLOSED`：结转前 WARN、结转后 PASS；跨期残额（本期无业务、余额仍在）也能报出来（D12 累计口径）
17. 月结报表认结转额：结转后 5002 行 `actual=0 / closedAmount=B / diff` 与结转前一致（D17）

回归必跑：`ReceiptCostSplitTest`(19)、`OverheadAllocationTest`(18)、`CostAdjustTest`(15)、`ProductionCostSummaryTest`、`WorkOrderCostTest`(9)、`BalanceSheetTest`、`ProfitStatementTest`、`PeriodCloseChecklistTest`(15) —— 本组件改了 5002 的余额，凡是断言「5002 = 0」或「存货合计」的用例都要复核。

## 9. 自审

**Q1 为什么不用「一张凭证 + 6401」的简单做法？**
§3.1 已算过：5002 是存货减项，抹平它会让存货与利润同时虚增；真机余额对应的批次大多还在库。简单做法只在「差异全部对应已销产品」时正确，而系统无法在凭证层面知道这一点 —— 只有批次成本（`adjustByInbound` 的 `realizedQty`）知道。

**Q2 为什么按「当前成本」而非「工费分项」分摊？**
5002 语义上是工费差异，按工费分项摊最贴切，但真机 69 笔完工里 65 笔工费分项为空（MES 未推 `laborCostAmount/overheadCostAmount`）。按工费摊会让 65 笔分摊 0、剩下 4 笔承担全部差异，那 4 笔单价会被扭曲到荒谬。按「当前成本」分摊是中性近似，且在库/已销的区分仍由 `adjustByInbound` 保真。

**Q3 会不会制造「第二套差异口径」？**
不会。差异的**金额**只来自 5002 的账面余额（唯一事实源），分摊的**方式**只有一条 `adjustByInbound`（M59-B 已在用）。本组件不新增任何「差异计算公式」。

**Q4 结转完 5002 = 0，下期又产生怎么办？**
下期新完工贷 5002、新分配借 5002，期末再跑一次（新期间一张 CG 单）。这就是「月末例行动作」，与制造费用分配同节奏。若同一期间漏了什么业务，反做后重结即可（D8/D9）。

**Q5 反做为什么用「设回原目标」而不是「生成红字分摊」？**
重估是「设成目标值」而非「加差额」（M59-B Q5），所以设回原值能精确回到结转前；红字分摊需要再算一遍比例，任何尾差都会残留（坑 36）。历史 `COST_ADJ` 凭证不冲销，因为它们是真实发生过的动作记录。

**Q6 为什么 line 上要存 `stock_amount / realized_amount`，同时又说以调整单为准？**
页面需要「在库/已销各多少」才能解释，但**权威值**是 `inv_cost_adjust.realized_diff_amount`（由实际在手数量算出）。两者在「分摊后立刻有出入库」的极端场景可能差一点（分摊时的在手快照 vs 重估执行时的在手）。若不一致，`line.remark` 记偏差，页面以调整单汇总为准。这是「解释字段 vs 权威字段」的分工，不引入第二套账（坑 54 的反面：同一个数字不要两种算法，这里只做展示）。

**Q7 为什么要改关账检查（D12）？**
M58 的检查项就是「章节间衔接」的抓手（M59-B D12 同理）。5002 残额不结，资负表存货里永远有一笔说不清的成本差异，而财务在关账前看不到它。加一个 WARN 成本极低（一个类），收益是「关账前必被看见」。

**Q8 这个组件会不会让 M86 的订正失去意义？**
不会。M86 订正解决「5001 贷方余额（在制为负）」——那是资负表存货行里最刺眼的负数；M87 解决「5002 残额」——它是差异科目，本就该在期末处理。两者的顺序是固定的：**先订正 5001（把历史残留归位到 5002），再结转 5002（把差异摊到存货/成本）**。页面上用「① 口径订正 / ② 差异结转」编号把这个顺序写死。

**Q9 为什么不做「差异按存销比例自动计算」的独立公式？**
因为 `adjustByInbound` 已经在做这件事（`adjustOne` 里按 `realizedQty / quantity` 拆两段）。再写一遍就是第二套（坑 62）。

**Q10 一期一张表够吗？跨期累计余额怎么解释？**
够。CG 单记录的是「本次结转的余额 B（截至期末累计）」，不是「本期发生额」，页面写明「余额为截至 {期末} 的累计数」。多期各一张，逻辑与 PERIOD_CLOSING 一致。

## 10. 这次不做

1. **差异按标准成本法计算**（价格差异 / 用量差异 / 效率差异拆分）—— 本项目不是标准成本法，SAP 的差异分解不在范围内。
2. **成本中心 / 作业类型维度的差异归属** —— 无成本中心主数据（M59 §8 第 1、2 条）。
3. **在制品约当产量**、完工百分比。
4. **「差异 → 1405 但不动流水」的记账方式** —— 破坏对账恒等式。
5. **自动在关账时触发结转** —— 结转是财务确认动作，不自动跑（与 PERIOD_CLOSING 同）。
6. **结转的定时任务 / 批量多期结转**。
7. **改 MES 侧推工费分项** —— 那是 MES 侧的事（`RECEIPT_UNSPLIT` 已单列），本组件不依赖它。
8. **修 894.74 账实差 / 902.14 重估差** —— M76 已定「只报不改」，M87 不碰。

## 11. 已知局限（必须在真机验收时量出来，不能只说「应该没问题」）

1. **批次归属按当前库存记录判**：`adjustByInbound` 用 `inv_stock(material, warehouse, batch)` 判在手数量。调拨过、批次合并过、或换了仓库的批次，会算出「在手 0」→ 差异全额进 6401（当成已销）。这让「在库 / 已销」的划分在**发生过调拨的物料**上偏保守（多进成本、少留存货）。
2. **按「当前成本」比例分摊是近似**：5002 的余额是累计的、且混着 M86 搬来的历史残额，它没有「属于哪一批」的真实信息。按成本比例摊是中性选择，不是精确归属。差异金额本身（`B`）精确，只是分配比例是近似。
3. **`stock_amount / realized_amount` 是分摊时的快照**：与 `inv_cost_adjust.realized_diff_amount`（执行时按实时在手算）可能有厘级差；页面以调整单为准（§9 Q6）。
4. **不解决存货是否真实高估**：结转只让 5002 归零、把差异按批次归位。如果 MES 附加费本身估得过多，存货真实价值仍然偏低/偏高，那属于 M73 存货跌价准备（1471）的职责边界。
5. **结转要求「各批台账单价与流水累计一致」**：这是分摊能精确落地的隐含前提。台账单价被历史重估反复调整、又遇到「库存单价已触底（0/极小）」的批次时，`InventoryService.adjustCost` 会把 `diff` 收敛成「吃掉剩余库存金额」，凭证净额于是不再等于本次该摊的金额。D16 的前置守卫会拦住它并要求先重建库存成本——**不硬结**。

### 11.1 真机实测（2026-12-26，yichen_erp 库）

**首轮结转（有效，`CG202612-001`）**：结转前 1405 = 74,096.5667、5002 = −1,081.5533、6401 = 2,183.5792，资负表存货 73,052.5134、`diff = 0`。结转结果：库存侧 −848.8693、已销侧 −232.6840（合计 = 余额，对得上），64 个完工批次、64 张 `CA20261226-001..064` 重估单，耗时 4.3 秒。结转后 1405 = 73,247.7054、**5002 = −0.0080**（逐批 4 位舍入的尾差）、6401 = 1,950.8952（**减少** 232.68，即冲减销售成本，方向正确）、存货 73,285.1974。

> 设计原稿写「存货增加约 367」（= 848.87 − 232.68 − 249 的估算），实际是 **存货 +232.684、销售成本 −232.684**：库存侧那 848.87 是把 5002 的贷方余额从存货里搬走（存货减少），已销侧那 232.68 是销售成本被高估后回冲（存货相对增加），两者净额才是资负表看到的 +232.68。以实测为准。

**真机暴露并已修的三件事**：

1. **`effectiveAdjustments` 少算「已出库部分」**：`adjustFullyRealized`（整批已发完）把净额写进流水 `cost_amount` 但**不回写 `trans_id``；`adjustOne`（还有在手）走 `InventoryService.adjustCost`，流水只写在手部分、已销部分只进凭证但**会回写 `trans_id`**。于是「当前生效金额」漏掉已销那截，反做只反在库部分——首轮反做实测只回 967.39，缺口 114.16（正好是部分出库批次的 realized 部分）。现按 `trans_id` 是否为空区分两条写路径，在流水 `cost_amount` 之外补 `realized_diff_amount`。
2. **残额容差 0.01 太紧**：64 批各 4 位舍一次会留厘级尾差（实测 0.0029 / 0.0106），「已经摊平的期间」永远结不过去。已改 `CLOSE_TOLERANCE = 0.05`，报错文案同步写成「应接近 0，容差 0.05」。
3. **分摊额与凭证净额必须相等**：新增前置守卫（D16 第一道）。真机第三轮就是被它拦住的——`分摊额 −866.4684` 对 `凭证实际净额 −1821.5976`，差 −955.1292。

**真机残留（未清，属于账务痕迹不是代码缺陷）**：首轮反做是用**旧版代码**跑的（只反了在库那截），此后两轮 close/rollback 都在脏基础上叠算，现在 5002 停在 **−866.4684**，与原始基线 −1,081.5533 差 215.08；26 个在手工批次里有 **5 个 `cost_price` 已被压到 0**。这种状态再点结转会被 D16 前置守卫拦住并给出「先按估值重建库存成本」的指引。**正确性由 `ProductionVarianceCloseTest` 18 例（干净真实库）承担**，真机这台库要在「库存成本重建」之后才能回到零偏差。

## 12. 改动清单（预告，实施时以实际为准）

| 层 | 文件 | 说明 |
|---|---|---|
| 迁移 | `V82__production_variance_close.sql` | 两张表 + 2 个唯一索引 + 2 个普通索引（**不写死权限 id**，本组件不新增权限码） |
| common | `spi/CostAdjustVoucherPort.java` | 加 `BigDecimal debitBalanceUntil(String subjectCode, LocalDate toDate)`（5002 的借方 − 贷方累计余额）+ `boolean periodClosed(String period)`（**结转不因期间已关账而阻断**：关账后仍要能补做，权限由接口守卫）；`varianceBalance` 是 `debitBalanceUntil("5002", toDate)` 的便捷写法 |
| common | `spi/PeriodCloseCheck.java` | 加常量 `PROD_VARIANCE_UNCLOSED` 并登记进 `ALL_CODES` |
| inventory | `entity/InvCostVarianceClose.java`、`entity/InvCostVarianceCloseLine.java` | 新实体 |
| inventory | `mapper/InvCostVarianceCloseMapper.java`、`mapper/InvCostVarianceCloseLineMapper.java` | 新 mapper（含余额不在此查，走 SPI） |
| inventory | `service/CostVarianceCloseService.java` | 新服务：`preview` / `close` / `rollback` / `view`；分摊用 D4 比例 + D6 水位法；逐条 `adjustByInbound` |
| inventory | `controller/CostVarianceCloseController.java` | 三个接口，`@RequestMapping("/api/v1/finance/production/variance-close")`——与 M59-B 的 `OverheadController` 同范式：服务归 inventory（要调 `InvCostAdjustService`），路径按「财务动作」挂在 `/finance` 下 |
| finance | `service/CostAdjustVoucherPoster.java` | 实现 `debitBalanceUntil`（`FinVoucherMapper.selectDebitBalanceUntil`，`voucher_date <= toDate`）与 `periodClosed` |
| finance | `mapper/FinVoucherMapper.java` | 加 `selectDebitBalanceUntil(code, toDate)` |
| finance | `service/check/ProductionVarianceUnclosedCheck.java` | 新检查项（WARN、order 86、累计口径） |
| report | `dto/ProductionCostAccountView.java`、`service/ProductionCostSummaryService.java`、`mapper/ProductionCostSummaryMapper.java` | 加 `closedAmount`（读 `inv_cost_variance_close`），`diff` 减掉它（D17） |
| ui | `views/report/ProductionCost.vue` | 「② 差异结转」区 + 「已结转」列 + 列宽重算（坑 59） |
| ui | `api/finance.ts` | 三个方法 + `CostVarianceCloseView` |
| 测试 | `ProductionVarianceCloseTest`（18 例）+ 8 类回归 | §8 |
| 回归 | `e2e/m87-variance-close.mjs` | 试算 → 结转 → 撤销 → 重结，四态截图 |
| 文档 | 本文、`progress-log.md`、`AGENTS.md`、`e2e/README.md` | |

## 13. 交付验收要点（实测结论，2026-12-26）

- **真机（首轮 `CG202612-001`，已达成）**：5002 从 −1,081.5533 结转到 **−0.0080**（逐批舍入尾差，容差 0.05 内）；64 批、库存侧 −848.8693 + 已销侧 −232.6840 = 余额；资负表 `diff = 0`、存货 73,285.1974（**+232.684**，不是 0、也不是全额）；6401 由 2,183.5792 降到 1,950.8952（冲减销售成本，方向正确）。
- **测试库（干净真实库，必须全绿）**：`ProductionVarianceCloseTest` **18 例**，含「部分出库批次反做精确复原」（`rollbackRestoresPartiallyShippedBatch`）与「已摊平期间重结幂等」。
- **浏览器**：`/report/production-cost` 的「5002 差异结转」区走了一遍（预演 64 批 9 列 → 确认框 → 守卫报错 → 页面保持原状），`e2e/m87-variance-close.mjs` **29 项全过、0 控制台错误**，4 张截图。
- **未达成（真机账务痕迹）**：真机 5002 现停在 −866.4684（首轮旧版反做污染），需「库存成本重建」后再结；该项已列为后续待办，不在本组件内。
- **回归**：`CostAdjustTest` 15 / `ReceiptCostSplitTest` 19 / `OverheadAllocationTest` 18 / `ProductionVarianceCloseTest` 18 / `WorkOrderCostTest` 9 / `BalanceSheetTest` 8 / `ProfitStatementTest` 13 / `PeriodCloseChecklistTest` 15 全绿。
