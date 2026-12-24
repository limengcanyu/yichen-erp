# M69 检验结论判定联动冻结（序列号件级）

> 里程碑：M69　范围：`yichen-erp`（base）　对标：SAP QM 使用决定（Usage Decision）后的「质检库存/冻结库存」，Oracle QA 的「Reject → Quarantine」，用友/金蝶的「检验不合格不得出库」
> 依赖：M65（序列号档案）、M68（冻结生效 + 30006 + 原因留痕）

## 1. 现状核实（不是推测，逐条给了代码位置）

| # | 事实 | 位置 |
|---|------|------|
| 1 | `base_serial.inspection_status VARCHAR(16) DEFAULT 'NONE'`，注释写着 `NONE / PENDING / PASSED / FAILED` | `V67__serial_number.sql:20` |
| 2 | **这个字段从来没有被任何业务写入过**——建档只写 `NONE`，之后没有任何入口能改它 | `SerialService.ensure:95`（`serial.setInspectionStatus("NONE")`）、`SerialService:112`（`create` 允许外部传） |
| 3 | 唯一能改它的路是通用更新：`PUT /base/serials/{id}` **没有**清 `inspectionStatus`，所以理论上能改，但**改完什么也不会发生** | `SerialService.update:122-134`（只清了 `materialId/serialNo/status/sourceType/sourceDocNo/docNo`）；实现是 `updateById`，只写非 null 列 |
| 4 | 出库守卫只看 `status`，不看 `inspection_status` | `SerialService.assertReleasable`（M68） |
| 5 | `SerialAvailableView` 已经带 `inspectionStatus` 字段并在 SQL 里查出，只是前端没用它 | `BaseSerialMapper.selectAvailableForIssue`、`SerialAvailableView:28` |
| 6 | 批次档案 `base_batch` 也有一模一样的 `inspection_status`（V31），`Batch.vue` 的表单能直接改，同样没有副作用；`base_batch.status` 存在但**没有任何守卫消费它** | `V31__batch_master.sql:17/23`、`views/base/Batch.vue:123` |
| 7 | M88/M68 已就位的能力：`SERIAL_FROZEN(30006)`、`status_reason`/`status_changed_at`、解冻必走 `changeStatus`、出库/盘亏双守卫 | M68 交付 |

**结论**：这不是「接一条已有流程」，而是**从一个从未通电的字段上建立判定入口**；同时必须先堵住「通用 PUT 能改结论」这个口子，否则等于留了一个「改个字段就当检验通过」的后门。

## 2. 设计决策

### D1 判定结论只有四种，语义按「谁能出库」定义

| 结论 | 落库 `inspection_status` | 对 `status` 的影响 | 能否出库 |
|------|--------------------------|--------------------|----------|
| `NONE` | NONE | 不变 | 沿用冻结判定（结论不参与拦截） |
| `PENDING` 待检 | PENDING | **不变** | **能**（见 D3） |
| `PASSED` 合格 | PASSED | **不变**（不自动解冻，见 D2） | 沿用冻结判定（结论不参与拦截） |
| `FAILED` 不合格 | FAILED | **自动置 FROZEN** | 不能（30006） |

### D2 判定合格**不**自动解冻

理由：解冻是「谁批准这批不合格品放行」的责任动作，SAP 里叫使用决定，Odoo 里叫 quarantine 释放，都需要人。若 `PASSED` 能顺手解冻，那么「判不合格 → 被发现 → 改判合格」就成了一条无人留痕的绕过路径，M68 的 30006 守卫直接被架空。

因此：`PASSED` 只写结论；该件若仍冻结，页面提示「结论已改为合格，但该件仍处于冻结，如需放行请另行解冻」。解冻后 `inspection_status` 保持 `FAILED`（结论是历史事实，不因放行而改）。

### D3 `PENDING` 不拦出库

对标系统里「质检库存」是一个**独立库存类别**（SAP 的 `Q` 库存、非限制库存之外的 block），出库时按库存类别拒。本项目没有库存类别这层抽象，只有档案 `status` 两态。若把 `PENDING` 也翻成 `FROZEN`：

- 采购入库默认就该是「待检」，等于**一入库整仓不能出**，运营摩擦极大；
- 且「待检」与「已判定不合格」共用一个冻结原因，出库报错文案没法区分，业务员会以为货被判了不合格。

所以 `PENDING` 只做展示提示（`SerialAvailableView.inspectionStatus` 已经带着，前端在选号与档案页标出来），不参与拦截、不改选号排序。**要拦的时候，人做判定（FAILED）就拦住了**——这一步正是本里程碑建立的能力。

### D4 批次级联动**不做**

`base_batch.inspection_status` 与件级同名字段，但 `base_batch.status` **没有任何消费方**（无守卫、无报表按它过滤）。若 M69 顺手让「批次判不合格 → 批次 status=FROZEN」，那又是一个标签，与 M68 之前件级冻结的处境一模一样；要做就得同时给批次冻结建出库守卫、给批次与件级做级联，那是独立的里程碑（批次落在哪个仓、含哪些件、级联到件还是整体拦截，都是新问题）。

本里程碑只在文档和页面上说明「批次检验状态目前仅供登记」，不改变它的行为。

### D5 判定走专用接口，通用更新不再接受结论

新增 `POST /api/v1/base/serials/{id}/inspection` body `{status, note}`；同时在 `SerialService.update` 里把 `inspectionStatus` 清成 null（与既有「不许顺手改 status」同一规矩），并把 `create` 也改成**忽略**外部传入的结论、一律 `NONE`。

这样全库只有一条路能写结论 → 也就只有一条路会触发自动冻结，不会出现「某个表单顺手改了字段、冻结没发生」。

实现细节（别写反）：`update` 走的是 `updateById(form)`，**MyBatis-Plus 会跳过 null 列**（坑 16/61），所以「把 `inspectionStatus` 置 null」不是「写 null」，而是「不写这一列」——正好达到「改不动」的效果。不要改成 `LambdaUpdateWrapper.set(..., null)`，那会真的把结论抹成 null，反而制造一条隐性清空路径。

### D6 `FAILED` 必须写说明，说明进冻结原因

`note` 在 `FAILED` 时必填（空白 10001），上限 200 字（与 `status_reason` 同长）。冻结原因拼成：

```
检验不合格：<note>
```

`note` 里让业务员写清来源，例如「来料检验 IQC-20261224-003 外观划伤，整批退回」。出库被拒时这句话会原样出现在报错里（M68 的 30006 模板），仓库不需要再去翻检验记录。

**允许改判**（`PASSED → FAILED`、`FAILED → PASSED`、任何 → `NONE`），不设流转限制：现实里「先判合格、抽检又发现同批量问题」很常见，卡死流转只会逼人删档重建。改判的护栏是：往 `FAILED` 走必须写说明；从 `FAILED` 走出去**不会**自动解冻（D2）。

### D7 已有冻结原因不被覆盖

若该件此前已被人工冻结（`status_reason` 已是人工原因），此时判 `FAILED`：`inspection_status` 与 `inspection_note/at` 照常写，但**不覆盖 `status_reason`**、也**不动 `status_changed_at`**（状态没变化，改时间会让「冻了多久」失真）——人工冻结原因往往写着「客户投诉待判定」这类正在处理的信息，被「检验不合格」盖掉就断了线索。页面两处都能看到（状态列 tooltip 是冻结原因，检验列 tooltip 是检验说明）。

### D8 判定不合格后，解冻原因变必填

M68 里解冻原因选填。M69 补一条：该件 `inspection_status=FAILED` 时，解冻 `reason` **必填**（10001）。**只在「当前 FROZEN → 要转 ACTIVE」时校验**：对本来就是 ACTIVE 的件调一次 `changeStatus(ACTIVE)` 不该因为这个条件被拦（那是无意义的重复操作，不是放行动作）。理由：放行一件被判不合格的货，是全链路里风险最高的一个动作，必须留下「谁、凭什么」——这也是坑 114 的正向用法：新守卫只对自己新增的那个条件（结论=FAILED）加严，其余情形行为不变。

### D9 冻结机制完全复用 M68，不新增错误码

`FAILED` 造成的冻结就是普通冻结：`status=FROZEN` + `status_reason` + `status_changed_at`，出库照旧报 `30006`。不新增「检验冻结」独立状态、不新增错误码。**一条冻结只有一种实现**——M68 的双守卫、选号口过滤、MES 侧报错全部自动生效，无需任何一处跟着改。

### D10 不做（明确排除）

1. 检验单/检验项目/抽样方案（完整 QM 模块）——独立里程碑，先有「结论」，再有「过程」
2. 检验结论的审批流（判不合格也要审批）
3. 批次级判定与件级级联（D4）
4. `PENDING` 拦截出库（D3）
5. 不合格品的自动退货/自动让步接收（让步接收=判 PASSED 后人工解冻 + 原因，已能表达）
6. 检验结论变更历史表（`inspection_note/at` 只留最近一次，历史靠冻结/解冻的 `status_changed_at` 与日志）
7. 与其他系统的检验结果对接（开放平台暂不开放判定接口）

### D11 判定不校验「在不在库」

判定是**档案属性**，与这件货当前在哪无关：已售出的件也可能因为客户投诉被判不合格（下次退回入库时正好带着冻结状态，不会误发给别人）；已报废的件判不合格只是补一条结论。因此判定接口不查 `inv_stock`、不要求有在库量。

代价：可以给一个「从没入过库」的号判结论。这没有实际危害（该号出库本来就会被 30001 拦），也不值得为它加一道会挡住真实场景的前置校验。

### D12 并发口径：判定与冻结在同一条 UPDATE 里，靠显式 set 而不是读改写

判 `FAILED` 时，「写检验三列」与「置 FROZEN + 原因」必须在**一次** `LambdaUpdateWrapper` 里完成，不能先 `getById` 再 `updateById` 分两次写：分两次会让出库线程在中间读到「结论已 FAILED、状态还 ACTIVE」的窗口。用显式 `.set(...)`（解冻场景要写 null，坑 16/61），并检查返回行数（0 行说明被别人删了，报 10004，坑 52）。

## 3. 表结构与迁移（ERP V69）

```sql
ALTER TABLE base_serial ADD COLUMN IF NOT EXISTS inspection_note VARCHAR(200);
ALTER TABLE base_serial ADD COLUMN IF NOT EXISTS inspection_at TIMESTAMP;

COMMENT ON COLUMN base_serial.inspection_note IS '检验结论说明（FAILED 时必填，会拼进冻结原因）';
COMMENT ON COLUMN base_serial.inspection_at IS '检验结论最后判定时间';
```

不加索引：判定是单件操作，且 `inspection_status` 只在档案页筛选用，量级与 `base_serial` 一致（一件一行）。

## 4. 接口契约

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/v1/base/serials/{id}/inspection` | body `{status, note}`；`status ∈ NONE/PENDING/PASSED/FAILED`；`FAILED` 时 `note` 必填；权限 `base:serial:edit` |
| GET | `/api/v1/base/serials` | 返回体新增 `inspectionNote` / `inspectionAt`（实体字段自动透出） |
| PUT | `/api/v1/base/serials/{id}` | **不再接受 `inspectionStatus`**（静默忽略，不报错，避免老前端报错） |
| POST | `/api/v1/base/serials` | 同上，建档一律 `NONE` |
| POST | `/api/v1/base/serials/{id}/status` | 解冻时若结论为 `FAILED`，`reason` 必填（新增 10001 分支） |

错误码：全部复用 `10001`（结论非法、`FAILED` 缺说明、`FAILED` 件解冻缺原因），`id` 不存在由 `getById` 抛 `10004`。**不新增业务码**。

返回：`inspection` 接口返回更新后的 `BaseSerial`（与 `changeStatus` 一致），前端直接刷新一行。

## 5. 测试（`SerialInspectionTest`，14 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | 判 FAILED（带说明） | `inspection_status=FAILED`、`inspection_note/at` 落库、`status=FROZEN`、`status_reason` 形如「检验不合格：…」 |
| 2 | 判 FAILED 不写说明 | 10001；结论与状态都不变（不能半判） |
| 3 | 判非法结论（如 `OK`） | 10001 |
| 4 | 判 FAILED 后出库 | 30006，消息里含「检验不合格」与说明原文；库存与流水未变 |
| 5 | 判 PASSED 不改状态 | 原本 ACTIVE 仍 ACTIVE；原本 FROZEN **仍 FROZEN**（不自动解冻） |
| 6 | 判 PENDING 不拦出库 | 出库成功，库存归零；`inspection_status=PENDING` |
| 7 | 通用 PUT 改结论无效 | 传 `inspectionStatus=PASSED` 后库里仍 `FAILED`（D5 的口子已堵） |
| 8 | 手工建档带结论被忽略 | `create` 传 `inspectionStatus=FAILED` → 库中为 `NONE`、未冻结 |
| 9 | FAILED 件解冻不填原因 | 10001；仍 FROZEN |
| 10 | FAILED 件解冻填原因 | 成功，`status=ACTIVE`，`inspection_status` 仍 `FAILED`（结论是历史事实） |
| 11 | 人工冻结后再判 FAILED | `status_reason` 保持人工原因（D7），`inspection_note` 有值 |
| 12 | 判 NONE 撤销结论 | `inspection_status=NONE`；若先前 FAILED 冻结已人工解冻，撤销后仍 ACTIVE（不反向操作） |
| 13 | 已售出的件判 FAILED | 允许判定并冻结（D11：判定是档案属性，不看库存位置）；下次入库回来自带冻结 |
| 14 | 改判 PASSED → FAILED | 允许；`inspection_status` 变 FAILED、`inspection_note` 覆盖为新说明、`status` 变 FROZEN |

必跑既有回归（M68 的守卫不能被这次改动碰坏）：
`SerialFreezeTest`（14）、`SerialNumberTest`（20）、`OpenApiSerialQueryTest`（4）、`OpenApiSerialInboundTest`（3）、`ZeroPriceDeliveryTest`（2）、`PurchaseReturnTest`（16）。

## 6. 自审（Q1–Q8）

- **Q1 为什么 `PASSED` 不自动解冻？** D2：解冻是责任动作，自动放行会让「改判」成为绕过 30006 的路径。
- **Q2 为什么 `PENDING` 不拦？** D3：没有质检库存类别，拦了等于「入库即待检 → 全仓停摆」，且与「不合格」共用报错文案会误导。
- **Q3 那 `PENDING` 建立了有什么用？** 它让「待检」这件事第一次有地方记（此前字段永远是 NONE），选号口已经能把它带出去；后续做检验单时，判定链路直接复用。
- **Q4 `update` 静默忽略结论而不是报错，会不会让人以为改成功了？** 会有一点，但前端编辑表单里本来就没有「检验结论」这一项（只有生产日期/保修/备注），人在页面上没有入口可点；报错反而会让老客户端（若有）整体保存失败。文档与页面文案双向说清「结论走登记」。
- **Q5 已有 M68 用例会不会被 D8 打破？** 不会：`SerialFreezeTest` 例 3/14 解冻的件 `inspection_status=NONE`，不触发新门槛；回归里会跑一遍确认。
- **Q6 判定不合格的件还能退货吗？** 能。销售退货是**入库**（放行侧），采购退货是**出库**（会被 30006 拦）——后者正是想要的：不合格品要么走退货单（需要先解冻，留下放行原因），要么等后续里程碑做「不合格品专用出库」。当前语义不美化，文档写清。
- **Q7 为什么不把「检验结论」也做成冻结原因的一个枚举（`reason_code`）？** 现在 `status_reason` 是自由文本 + 前缀约定，够用；加枚举要动 M68 的契约与前端渲染，收益是「能按来源统计冻结」，但这个统计眼下没人用。等真要做「冻结原因分析」再补。
- **Q8 万一判 FAILED 时正有人在出库这件怎么办？** 与 M68 一致：冻结写的是档案行，出库读的是同一行，靠先后顺序生效；并发窗口内的那一笔出库可能成功——这是本系统一贯的乐观口径（档案与库存不同表，没有跨表锁）。要彻底挡需要把判定与出库放进同一事务，代价与收益不匹配，明确不做。

## 7. 影响面

| 面 | 影响 |
|----|------|
| M68 冻结 | 复用，不改守卫逻辑；仅解冻多一个「FAILED 需填原因」分支 |
| 前端 | `Serial.vue` 加「检验结论」列（tag + tooltip 显示说明与判定时间）+ 登记弹窗；`serial.ts` 加 `judgeInspection`。**操作列已 230px 装 4 个按钮，再加「判定」必然挤出可视区**（坑 43/59）：把「删除」收进「更多」下拉，或操作列加宽到 280px 并同步核对表格总宽 |
| MES | 无改动：判定后的冻结走既有 `30006`，MES 领料/选号自动受保护 |
| 开放平台 | 无改动（判定接口不对外开放，D10-7） |
| 批次 | 无改动（D4） |

## 8. 交付记录

**交付结论（2026-12-24）**：M69 全链交付。`SerialInspectionTest` 14 例一次全绿；含既有 6 类回归 **73 例全绿**；真机 9 场景 + 浏览器回归 **20 OK / 0 FAIL**。

| 面 | 交付物 |
|----|--------|
| 迁移 | `V69__serial_inspection.sql`：`base_serial` 加 `inspection_note VARCHAR(200)`、`inspection_at TIMESTAMP`，并重写 `inspection_status` 注释（写明 FAILED 自动冻结） |
| 后端 | `BaseSerial`（+2 字段）、`SerialService`（`INSPECTION_*` 常量、`REASON_INSPECTION_FAILED`、`judgeInspection`、`create` 一律 NONE、`update` 封堵结论三列、`changeStatus` 解冻门槛）、`BaseSerialController`（`POST /{id}/inspection`） |
| 测试 | `SerialInspectionTest` 14 例（`id` 段 882xxx） |
| 前端 | `serial.ts`（`judgeInspection` + 两个新字段）、`Serial.vue`（「检验结论」列 + tooltip、判定弹窗、不合格件解冻改 prompt） |
| 回归 | `e2e/m69-serial-inspection.mjs` + 4 张截图 |

**实测偏离（3 处，均已落地）**

1. **列宽不是按 §7 的两个选项做的**：最终把「生产日期」+「保修到期」合并成一列「生产 / 保修」（`min-width 168`，`2026-01-01 / 2027-01-01`），操作列 230 → 280px。原因是坑 59 的判据——这两列本来就回答同一件事（这件什么时候造的、保到什么时候），合并比「把删除塞进更多」对用户更自然，也不必让人多点一次才找得到删除。
2. **判 `NONE` 只清 `inspection_note`，`inspection_at` 仍写当前时间**：`inspection_at` 表达「最近一次判定动作发生在什么时候」，撤销本身也是一次判定动作；前端对 `NONE` 不渲染 tooltip，所以界面上不会出现「未检 + 判定日期」的错位。若将来做「按判定时间统计」，NONE 行会带时间戳，需在报表侧按 `inspection_status <> 'NONE'` 过滤。
3. **冻结拦截发生在出库单「审核」而不是「创建」**：`POST /sales/deliveries` 只落草稿不校验序列号，`approve` 才走 `assertSerialOutbound` 报 30006（与 M68 同一位置）。验收脚本必须按「建单 → 审核」两步走，只建单看不到拦截。

**真机 9 场景（`SN2026-A001/A002/A003`，yichen_erp 真库）**

| # | 场景 | 结果 |
|---|------|------|
| 1 | 判 FAILED 不写说明 | `10001 判定不合格必须写清原因（会作为冻结原因带给出库报错）` |
| 2 | 判 FAILED 带说明 | `code=0`；`inspection_status=FAILED`、`inspection_note`/`inspection_at` 落库、`status=FROZEN`、`status_reason=检验不合格：IQC-20261224-003 外观划伤，整批退回` |
| 3 | 该件建销售出库单（草稿） | 建单成功、`inv_transaction` 无新增（草稿不动库存） |
| 4 | 审核该出库单 | `30006 序列号 SN2026-A003 已冻结（原因：检验不合格：…，冻结于 2026-12-24），不能出库`；单据仍 DRAFT、流水 0 条 |
| 5 | 解冻不填原因 | `10001 序列号 SN2026-A003 的检验结论是不合格，放行必须填写原因（谁批准、凭什么）` |
| 6 | 解冻填原因 | `code=0`，`status=ACTIVE` 且 `inspection_status` 仍 `FAILED` |
| 7 | 再次审核同一出库单 | 成功，`SD20261224-005` → APPROVED（证明门槛只拦「未放行的不合格件」） |
| 8 | 人工冻结后判 PASSED | `status` 仍 `FROZEN`、`status_reason` 保持人工原因（D2/D7） |
| 9 | 通用 `PUT` 传 `inspectionStatus=FAILED` | 返回 `code=0` 但库里仍 `NONE`、未冻结（D5 口子已堵）；判 `NONE` 后 `inspection_note` 清空 |

**浏览器回归（`node e2e/m69-serial-inspection.mjs`，20 OK / 0 FAIL）**：表头多「检验结论」且「生产/保修」已合并；判定弹窗标题带序列号；选「不合格」出现红色「会自动冻结」告警条；不写原因点确定被拦且弹窗不关；写原因后 toast「已判不合格，该件已冻结」、行内结论变红、档案状态自动变「冻结」；悬浮 tag 看到说明与判定日期（`判定于 2026-12-24`）；解冻弹窗标题「解冻确认（不合格件）」带输入框、空原因被 `.el-message-box__errormsg` 拦成「放行不合格品必须填写原因」；填原因后回「可用」且结论仍「不合格」。

**现场还原**：A001/A002/A003 验收后全部恢复 `status=ACTIVE`、`inspection_status=NONE`、`status_reason` 清空；真库多出一张已审核的销售订单 `SO20261224-003` 与出库单 `SD20261224-005`（业务痕迹，按惯例保留）。
