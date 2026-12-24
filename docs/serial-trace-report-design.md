# 序列号全链追溯报表（M71）设计

> 目标：把序列号从「一件一件点进去看履历」升级为「**手里有单号 / 有物料 / 有客户，就能反查出涉及哪些件、现在什么状态**」。
> 对标：SAP `IQ03`（serial number 信息 + 物料凭证反查）、Odoo `Inventory → Reporting → Traceability`（从 lot/serial 出发列出全部 moves，并可按单据反查）、用友/金蝶「序列号收发明细表 / 追溯表」。
> 只覆盖中小离散制造的核心追溯需求：**质量追责与召回定界**，不做完整批次谱系（genealogy）与件级配比。

## 1. 现状核实

1. **正查已存在且口径完整**：`GET /api/v1/reports/serial/trace?serialNo=` → `SerialTraceView`（档案固有属性、时间线 `events`、当前在库 `onHand`、状态、首入时间、同工单用料 `workOrderComponents`）。实现 `report/service/SerialTraceService.trace()`，取数 `report/mapper/SerialTraceMapper.selectEvents()`。
2. **链路全部从 `inv_transaction` 派生，不建关系表**（M65 决策 D7）：序列号物料的 `inv_transaction.batch_no` **就是号本身**（一件一桶），`base_serial` 只存固有属性与状态标签。
3. **反查只有一个维度**：`GET /reports/serial/by-customer?customerId=&keyword=&limit=` → 「某客户买到过哪些号」，上限 500、不分页。**没有按单据反查、没有按物料/状态反查**——而现实里客服手里的线索通常是「出库单号」或「这个物料近期发了多少件」。
4. **状态派生只有一份实现**：`SerialTraceService.deriveStatus()` 私有方法（在库量 > 0 → 在库；否则按最后一条流水类型 → 已售 / 已投料 / 已报废（`SERIAL_SCRAP`）/ 已出库 / 未知）。批量反查若另写一套规则，同一件号会在两个出口显示不同状态（坑 58）——必须共用同一个函数。
5. **`base_serial.batch_no` 是死字段**：`SerialService` 全类没有任何 `setBatchNo`（`grep batchNo` 零命中），只有手工建档时前端可能带值；真机 `base_serial.batch_no` 绝大多数为 `null`。**「批次 → 号」在本系统没有数据基础**：没有 lot 主数据表，也没有 lot↔serial 关系；序列号物料的 `inv_transaction.batch_no` 反而不是批次而是号。这一条直接决定 D2（不做批次维度）。
6. **`inv_transaction` 缺报表要用的索引**：现有 `idx_inv_trans_biz(tenant_id, biz_id)`、`idx_inv_trans_material(tenant_id, material_id, created_time)`、`idx_inv_transaction_source_biz_no(source_biz_no)`。按 `biz_no` 与 `batch_no` 都没有索引，而 M65 的正查 `selectEvents` 就是按 `batch_no` 扫的（真机 317 行看不出问题，生产会线性扫）。
7. **报表组已有独立页面的先例**：`views/report/` 下 `Analysis.vue`（账龄/趋势）、`InventoryCost.vue`（估值 + 明细账 + 记账自检）、`WorkOrderCost.vue`、`SubcontractLedger.vue`，全部复用权限 `report:analysis`、在侧栏 `group: 'overview'`。新增页面照此办理即可，**零新权限码**（省掉改角色授权、省掉 `sys_permission` 迁移）。
8. **前端已有履历抽屉但内联在 `Serial.vue`**（模板约 60 行、脚本 `openTrace` 一段）：新页面要显示履历就得复制一份，正是坑 61 说的「同一件事两处各写一遍，各缺一半」。需抽成组件。
9. **`status` 码已有一处命名撞车**：M65 的派生状态里 `SCRAPPED` 表示「**已出库**」（盘亏/其他出库/退供应商），而 M70 的档案终态 `base_serial.status=SCRAPPED` 表示「**已报废**」。两个 `SCRAPPED` 语义不同、出现在同一批页面里（档案页 vs 追溯页），必须处理（D14）。
10. **真机可用的造数素材**：`SN2026-M68-NEW`（M70 报废，档案 `SCRAPPED`）、`SN-M67-P001`（M70 让步接收，`ACTIVE` + 检验 `FAILED`）、`SN2026-A003`（M69 销售出库，已售）、`SN-M67-P002`（`ACTIVE` + `NONE`）。M70 现场单据 `SD20261224-001/002`、凭证 `PZ20261224-106`、销售出库 `SD20261224-005` 都在。
11. **`inv_transaction` 有 `trans_time`（业务时间）与 `created_time`（落库时间）两列**：报表时间列一律用 `trans_time`（与 `TransTypeScope` / 明细账一致），不用 `created_time`。
12. **`inv_stock` 出库后保留 0 数量行**（M70 验收可见同名批次 `quantity=0`）：「在库」判定必须 `quantity > 0`，否则报废件也会显示「在库」。

## 2. 范围

**做**
- 一个页面「序列号追溯」（`/report/serial-trace`），三个查询维度：**按单据号**、**按物料/状态/检验结论**、**按客户**；任何一行都能展开该号的完整履历（复用正查接口）。
- 两个新只读接口：`by-doc`（单据 → 件清单，含**本单动作**与当前状态）、`search`（物料/关键字 → 件清单，分页 + 汇总）。
- 状态派生抽成单一函数，正查与反查共用。
- `V71` 补两条报表索引（`biz_no`、`batch_no`），顺带让 M65 正查走上索引。
- 前端把履历抽屉抽成 `components/SerialTraceDrawer.vue`，`Serial.vue` 改为引用（单一来源）。

**不做**
- **按批次反查**：无 lot 主数据、`base_serial.batch_no` 无业务写入（§1.5），做出来是一张恒空的表；要做得先建批次主数据与 lot↔serial 关系，属另一个里程碑。
- 召回单 / 批量冻结（追溯报表是只读诊断；批量冻结需要先有「批次冻结」这个动作语义）。
- 件级投入产出配比（哪几个原料号装进了哪台成品号）：需要 MES 报工级绑定，M65 已明确不做。
- 导出 Excel、图表、定时推送。
- MES 侧页面（MES 若要追溯走 ERP 开放接口，本里程碑不动 MES）。
- 修改任何业务单据或库存。

## 3. 决策

**D1 归 `report` 模块，纯只读，零新权限码。** 复用 `report:analysis`（§1.7）。前端只改路由 + 侧栏菜单两处（坑 49 提的三处里，`sys_permission` 不需新增）。**判据**：报表类能复用既有权限就不新开——新开就要改 `sys_permission`、改角色授权、改前端路由，三处漏一处就是 10003。

**D2 反查维度定三个：按单据号、按物料（+状态/检验结论）、按客户；「按批次」明确不做。** 理由见 §1.5。与其做一个恒空的批次维度让人误以为「数据没进来」，不如不做并在页面提示「批次维度需先建批次主数据」。

**D3 状态派生只留一份代码。** 新建 `report/support/SerialStatusDeriver`：
- Java 侧：`derive(BigDecimal onHandQty, String lastTransType)` → `SerialStatus{code, name}`，把 `SerialTraceService.deriveStatus()` 的方法体搬进来；`SerialTraceService` 改为调用。
- SQL 侧：`STATUS_CASE_SQL` 常量（一段 `CASE WHEN ... END`，与 Java 分支**按行对应**、并排写在同一个文件里），供 `search` 的状态筛选与 `summary` 计数使用。
- 两段规则永远在同一个文件里对照着改；例 14 用同一号交叉断言。

**D4 `by-doc` 不限单据类型，只按 `biz_no` 取流水。** 销售出库、销售退货、采购收货、采购退货、工单领料/完工（`MES_OUT`/`MES_IN`，`biz_no` = 工单号）、盘点、调拨、状态转移、处置单——它们的 `inv_transaction.biz_no` 都是单据号，**枚举单据类型只会漏**。过滤：`biz_no` 精确等值（trim）+ `batch_no` 非空 + 物料 `tracking='SERIAL'`。不做模糊匹配。查不到 → 空列表 + `total=0`（不报错：单据可能真的不含序列号件）。

**一条单据里同一号出现多条流水是正常的**：调拨单是「转出 + 转入」成对写入，同一个 `batch_no` 会有两行（`TRANSFER_OUT` / `TRANSFER_IN`），盘点单的差异行也可能同号多笔。因此 `by-doc` **每流水一行**，`total` 是流水行数而不是件数——这件货在调拨单里「出了一次、进了一次」，两行才说得清（例 19 锁死）。

**D5 两个接口返回同一个形状 `SerialSearchPage{rows,total,summary}`，都分页。** 一张出库单可能上千件（整机批量发运），不分页 + 静默截断会让用户以为「就这些」。`pageSize` 默认 20、上限 200，**越界一律 clamp 不报错**（报表页更好用），实际生效值回显在 `summary.pageSize`。

**D6 汇总计数跟着筛选走**（坑 64 的「页面内自证」一侧，**刻意与坑 41 的「汇总一律全量」相反**）。`summary = {total, inStock, sold, consumed, disposed, out, unknown, failed, pageSize}`：
- 六个状态计数**加上 `unknown`** 才与 `total` 对得上（§1.4 的派生规则有「未知」分支，漏了它用户会发现总数差几件）。
- `failed` 是「检验结论 = FAILED」的件数（与状态正交，不参与状态求和）。
- 在接口注释写明「此处刻意与坑 41 相反」，防止后人按估值表口径改坏。

**D7 前端履历抽屉抽成组件 `components/SerialTraceDrawer.vue`**（`props: serialNo`、`v-model:visible`），`Serial.vue` 的 `openTrace` 改为设置 `serialNo` 并打开组件；新页面每行「履历」也用它。**风险控制**：只搬模板与 `traceVisible/traceLoading/trace` 三个状态，`statusTagType` 等档案页自用工具留在原处；`m65-check.mjs` / `m66-check.mjs` 有追溯断言，回归时一起跑。

**D8 新页面 `views/report/SerialTrace.vue`，路由 `/report/serial-trace`，侧栏挂在「经营分析」组。** 三个 tab 各自查询、各自分页；metric 卡只在「按单据 / 按物料」tab 显示（「按客户」没有任何状态信息，显示一排 0 会误导，见 Q9）。

**D9 「检验结论」进反查表并可筛选。** M69/M70 之后最有价值的质量问题是「这个物料还有多少件检验不合格、仍挂在库里」。`search` 与 `by-doc` 都支持 `inspectionStatus` 筛选；无档案的件用 `COALESCE(inspection_status,'NONE')` 归一。

**D10 `V71` 只加两条部分索引，不动任何列。**
```sql
CREATE INDEX IF NOT EXISTS idx_inv_trans_biz_no ON inv_transaction (tenant_id, biz_no)
    WHERE deleted = FALSE AND biz_no IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_inv_trans_batch ON inv_transaction (tenant_id, batch_no)
    WHERE deleted = FALSE AND batch_no IS NOT NULL;
```
第二条同时服务 M65 正查（§1.6）。部分索引的谓词必须与应用查询一致（应用都带 `deleted = FALSE`）。不改表结构 → 不改任何实体，无回归面。

**D11 时间列一律 `trans_time`，排序按流水 `id` 倒序。** 「最近动作」= 该 (物料, 号) 下 `id` 最大的流水（`DISTINCT ON (material_id, batch_no) ... ORDER BY material_id, batch_no, id DESC`），与 M65「时间线按 id 升序」同一基准。

**D12 `search` 必须给 `materialId` 或 `keyword` 之一，两个都空报 `10001`。** 无物料的全表扫描在真机无害、在生产是事故。关键字同时匹配 `serial_no`、物料 `code`、物料 `name`（与 `by-customer` 既有口径一致）。

**D13 报废件也要能反查到，且状态与正查一致。** 报废件是召回/追责的核心对象：在处置单 `SD…` 的 `biz_no` 下能查到（本单动作 = `SERIAL_SCRAP`），在物料维度也在（按物料查的是「号清单」，不要求当前有库存）。

**D14 `SCRAPPED` 命名撞车：不改内部码，只在前端按维度区分文案。** 追溯派生码 `SCRAPPED`（已出库）保持不变——它已出现在 M65 正查响应与 M67 开放接口契约里，改名会破坏外部契约；筛选参数也接受 `SCRAPPED`。前端处理：追溯页的状态筛选下拉显示「**已出库（盘亏/其他出库/退供应商）**」，档案页的 `SCRAPPED` 仍显示「已报废」；两处不共用同一个中文表（`Serial.vue` 的档案状态表与追溯页的派生状态表分开，各自只服务自己那一列）。**判据**：同一个英文码在两张页面上语义不同时，中文文案必须各自写清限定语，不要为了「统一」把外部契约改掉。

**D15 `by-doc` 必须给出「本单动作」，`last*` 只表达全局现状。** 一张出库单 3 件、其中 1 件已经退货回来时：`last*` 会显示 `SALE_RET`（现状），而本单动作仍是 `SALE_OUT`。两者都要给：`docTransType/docTransTypeName/docQuantity/docDirection/docPartnerName`（本单）+ `lastTransType/lastTime/lastDocNo/lastWarehouse`（全局）。只给 `last*` 会让「这张单做了什么」看不见；只给本单动作则看不出「现在还在不在库」。

## 4. 数据与接口

### 4.1 取数（`SerialTraceMapper` 新增三条 `@Select("<script>")` 查询：两条分页 + 一条汇总）

写法沿用 `InventoryCostMapper` 的既有范式：**Java 常量片段 + `<script>` + `<if>`**，全程 `#{}` 参数化，**不出现 `${}`**（不给注入留口子）。XML 里 `>` / `<` 必须写成 `&gt;` / `&lt;`——常量拼接段最容易忘（`InventoryCostMapper` 的注释里已经踩过这个）。

**状态表达式（唯一来源，见 D3）**：`SerialStatusDeriver.STATUS_CASE_SQL` 是一段按行对应 Java 分支的常量：

```sql
CASE WHEN COALESCE(st.qty, 0) &gt; 0 THEN 'IN_STOCK'
     WHEN lt.serial_no IS NULL THEN 'UNKNOWN'
     WHEN lt.trans_type = 'SALE_OUT' THEN 'SOLD'
     WHEN lt.trans_type IN ('MES_OUT','PROD_ISSUE','SUBCON_OUT') THEN 'CONSUMED'
     WHEN lt.trans_type = 'SERIAL_SCRAP' THEN 'DISPOSED'
     WHEN lt.trans_type IN ('CHECK_OUT','OTHER_OUT','PUR_RET') THEN 'SCRAPPED'
     ELSE 'UNKNOWN' END
```

**实施中修掉的两处 SQL 缺陷**（真机 + 测试各抓到一处，代码里已带注释）：

1. **`by-doc` 的汇总必须 join 本单流水**：`selectStatusSummary` 原本只 `FROM hit h`，于是 `total` 是「号数」而 `rows` 是「流水行数」——调拨单成对两行时 `total=1`、`rows=2`（例 19 抓到 `expected: <2> but was: <1>`）。修法是汇总 SQL 也带 `<if test='docNo != null'> JOIN inv_transaction t ON … AND t.biz_no = #{docNo} </if>`。
2. **`by-customer` 的 `keyword` 必须写 `#{keyword,jdbcType=VARCHAR}`**：不写 jdbcType 时，`keyword` 为 `null` 的调用会被 PG 拒成 `could not determine data type of parameter $3`（真机 `10005`，SQL 日志里能看到 `$3` 无类型）。凡「可空字符串参数 + `ILIKE`」都要显式给 jdbcType。

**租户拦截器会连 CTE 名一起拼 `tenant_id`**（首轮 17/19 报 `column reference "tenant_id" is ambiguous`）：`hit` / `stock` / `last_tx` 这些 CTE 没有 `tenant_id` 列，拦截器却对每个表引用都追加条件。三条查询因此都在 Service 层用 `InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build())` 包住、`finally` 里 `clearIgnoreStrategy()`，`tenant_id` 由 SQL 自己写（与既有报表裸 SQL 同一做法）。

**公用 CTE**（两条查询共用，行源都是 `hit`）：

```sql
WITH hit AS (
    SELECT DISTINCT t.material_id, t.batch_no AS serial_no
    FROM inv_transaction t
    JOIN base_material m ON m.id = t.material_id
    WHERE t.tenant_id = #{tenantId} AND t.deleted = FALSE
      AND m.tracking = 'SERIAL'
      AND t.batch_no IS NOT NULL AND t.batch_no &lt;&gt; ''
      /* 维度条件：by-doc → t.biz_no = #{docNo}；
         search → materialId 等值 / keyword ILIKE 号·编码·名称 */
),
stock AS (   -- 按 (物料, 号) 两键聚合：schema 允许同号挂不同物料（uk 含 material_id）
    SELECT s.material_id, s.batch_no AS serial_no, SUM(s.quantity) AS qty,
           string_agg(DISTINCT w.name, '、') AS warehouse_name
    FROM inv_stock s LEFT JOIN base_warehouse w ON w.id = s.warehouse_id
    WHERE s.tenant_id = #{tenantId} AND s.deleted = FALSE AND s.quantity &gt; 0
      AND s.batch_no IN (SELECT serial_no FROM hit)
    GROUP BY s.material_id, s.batch_no
),
last_tx AS (
    SELECT DISTINCT ON (t.material_id, t.batch_no)
           t.material_id, t.batch_no AS serial_no, t.id, t.trans_type, t.trans_time,
           t.biz_no, w.name AS warehouse_name
    FROM inv_transaction t LEFT JOIN base_warehouse w ON w.id = t.warehouse_id
    WHERE t.tenant_id = #{tenantId} AND t.deleted = FALSE
      AND t.batch_no IN (SELECT serial_no FROM hit)
    ORDER BY t.material_id, t.batch_no, t.id DESC
)
```

**① `search`（按物料 / 关键字）**

```sql
SELECT h.serial_no, h.material_id, m.code AS material_code, m.name AS material_name,
       COALESCE(st.qty, 0) AS on_hand_qty, st.warehouse_name AS on_hand_warehouse,
       lt.trans_type AS last_trans_type, lt.trans_time AS last_time, lt.biz_no AS last_doc_no,
       lt.warehouse_name AS last_warehouse,
       COALESCE(b.inspection_status, 'NONE') AS inspection_status,
       (" + SerialStatusDeriver.STATUS_CASE_SQL + ") AS derived_status,
       COUNT(*) OVER() AS total_count
FROM hit h
JOIN base_material m ON m.id = h.material_id
LEFT JOIN stock st    ON st.material_id = h.material_id AND st.serial_no = h.serial_no
LEFT JOIN last_tx lt  ON lt.material_id = h.material_id AND lt.serial_no = h.serial_no
LEFT JOIN base_serial b ON b.tenant_id = #{tenantId} AND b.material_id = h.material_id
                       AND b.serial_no = h.serial_no AND b.deleted = FALSE
WHERE (#{inspectionStatus} IS NULL OR COALESCE(b.inspection_status, 'NONE') = #{inspectionStatus})
  <!-- 状态筛选：status != null 时 AND (STATUS_CASE_SQL) = #{status} -->
ORDER BY lt.id DESC NULLS LAST
OFFSET #{offset} LIMIT #{limit}
```

**② `by-doc`（按单据）**——行源仍是 `hit`，本单动作靠再 join 一次流水行拿到（D15）：

```sql
SELECT h.serial_no, h.material_id, m.code AS material_code, m.name AS material_name,
       t.trans_type AS doc_trans_type, t.quantity AS doc_quantity,
       COALESCE(sc.name, sp.name) AS doc_partner_name,
       COALESCE(st.qty, 0) AS on_hand_qty, st.warehouse_name AS on_hand_warehouse,
       lt.trans_type AS last_trans_type, lt.trans_time AS last_time, lt.biz_no AS last_doc_no,
       lt.warehouse_name AS last_warehouse,
       COALESCE(b.inspection_status, 'NONE') AS inspection_status,
       (" + SerialStatusDeriver.STATUS_CASE_SQL + ") AS derived_status,
       COUNT(*) OVER() AS total_count
FROM hit h
JOIN base_material m ON m.id = h.material_id
JOIN inv_transaction t ON t.tenant_id = #{tenantId} AND t.deleted = FALSE
                      AND t.material_id = h.material_id AND t.batch_no = h.serial_no
                      AND t.biz_no = #{docNo}
LEFT JOIN sales_delivery sd   ON t.biz_type = 'SALES_DELIVERY' AND sd.id = t.biz_id
LEFT JOIN base_customer sc    ON sc.id = sd.customer_id
LEFT JOIN purchase_receive pr ON t.biz_type = 'PURCHASE_RECEIVE' AND pr.id = t.biz_id
LEFT JOIN base_supplier sp    ON sp.id = pr.supplier_id
LEFT JOIN stock st    ON st.material_id = h.material_id AND st.serial_no = h.serial_no
LEFT JOIN last_tx lt  ON lt.material_id = h.material_id AND lt.serial_no = h.serial_no
LEFT JOIN base_serial b ON b.tenant_id = #{tenantId} AND b.material_id = h.material_id
                       AND b.serial_no = h.serial_no AND b.deleted = FALSE
WHERE (#{inspectionStatus} IS NULL OR COALESCE(b.inspection_status, 'NONE') = #{inspectionStatus})
  <!-- 状态筛选同上 -->
ORDER BY t.id DESC
OFFSET #{offset} LIMIT #{limit}
```

**③ `selectStatusSummary`（汇总计数，不受分页影响）**——`search` / `by-doc` 各一次，`hit` 与过滤条件与对应主查询完全一致，只把 `SELECT` 换成 6+1 个计数：

```sql
SELECT COUNT(*) AS total,
       SUM(CASE WHEN (STATUS_CASE_SQL) = 'IN_STOCK'  THEN 1 ELSE 0 END) AS in_stock,
       SUM(CASE WHEN (STATUS_CASE_SQL) = 'SOLD'      THEN 1 ELSE 0 END) AS sold,
       SUM(CASE WHEN (STATUS_CASE_SQL) = 'CONSUMED'  THEN 1 ELSE 0 END) AS consumed,
       SUM(CASE WHEN (STATUS_CASE_SQL) = 'DISPOSED'  THEN 1 ELSE 0 END) AS disposed,
       SUM(CASE WHEN (STATUS_CASE_SQL) = 'SCRAPPED'  THEN 1 ELSE 0 END) AS out_qty,
       SUM(CASE WHEN (STATUS_CASE_SQL) = 'UNKNOWN'   THEN 1 ELSE 0 END) AS unknown_cnt,
       SUM(CASE WHEN COALESCE(b.inspection_status,'NONE') = 'FAILED' THEN 1 ELSE 0 END) AS failed
FROM hit h JOIN base_material m ON m.id = h.material_id
LEFT JOIN stock st   ON st.material_id = h.material_id AND st.serial_no = h.serial_no
LEFT JOIN last_tx lt ON lt.material_id = h.material_id AND lt.serial_no = h.serial_no
LEFT JOIN base_serial b ON b.tenant_id = #{tenantId} AND b.material_id = h.material_id
                       AND b.serial_no = h.serial_no AND b.deleted = FALSE
WHERE <与主查询相同的 inspectionStatus / status 过滤>
```

`summary.total` 取这一条（而不是 `COUNT(*) OVER()`），两者在无并发写入的报表场景下必然相等；分页行的 `total_count` 只作兜底校验。SQL 别名用 `out_qty`（`out` 是 PL/pgSQL 的参数模式关键字，别名避开它），Java DTO 字段名仍是 `out`。

**本单方向（`docDirection`）按流水类型白名单判断，不看数量符号**：`PUR_IN / SALE_RET / CHECK_IN / OTHER_IN / TRANSFER_IN / MES_IN / PROD_RECEIPT / SUBCON_IN / OPENING_IN` → `IN`，其余 → `OUT`。原因：各写入方对 `quantity` 符号的约定并不齐（M41/M60 有过 ± 方向翻两次的坑，坑 44），符号只用于记账金额，不用于表达方向。

### 4.2 接口

| # | 方法 | 路径 | 入参 | 出参 |
|---|------|------|------|------|
| 1 | GET | `/api/v1/reports/serial/by-doc` | `docNo`（必填）、`status`、`inspectionStatus`、`pageNum`、`pageSize` | `SerialSearchPage` |
| 2 | GET | `/api/v1/reports/serial/search` | `materialId`/`keyword`（至少一个）、`status`、`inspectionStatus`、`pageNum`、`pageSize` | `SerialSearchPage` |
| 3 | GET | `/api/v1/reports/serial/trace` | `serialNo`（既有） | `SerialTraceView`（既有） |
| 4 | GET | `/api/v1/reports/serial/by-customer` | `customerId`、`keyword`、`limit`（既有） | `List<SerialSearchRow>`（既有，不分页） |

`SerialSearchPage`：`List<SerialRow> rows; long total; SerialSummary summary;`

`SerialRow`：`serialNo, materialId, materialCode, materialName, status, statusName, inspectionStatus, onHandQty, onHandWarehouse, lastTransType, lastTransTypeName, lastTime, lastDocNo, lastWarehouse, docTransType, docTransTypeName, docQuantity, docDirection, docPartnerName`
—— 后五个只有 `by-doc` 填（`search` 为 `null`）；`docDirection` **按流水类型白名单判断，不看数量符号**（见 §4.1 末段）；`docTransTypeName` 用既有的 `TransTypeScope.labelOf()`（与追溯时间线同一份中文名）。

`SerialSummary`：`total, inStock, sold, consumed, disposed, out, unknown, failed, pageSize`，满足 `inStock + sold + consumed + disposed + out + unknown == total`。SQL 别名 `out_qty` / `unknown_cnt` 在 DTO 上映射为 `out` / `unknown`（避开 `out` 这个 PL/pgSQL 关键字）。

错误码：`10001`（`by-doc` 无 `docNo`；`search` 两者皆空；**`status` / `inspectionStatus` 不在白名单**）；`10003` 由 `@PreAuthorize` 抛；其余同既有报表。`pageNum/pageSize` 非法 → clamp，不报错。

`status` 白名单就是 `SerialStatusDeriver` 的六个常量（`IN_STOCK/SOLD/CONSUMED/DISPOSED/SCRAPPED/UNKNOWN`），`inspectionStatus` 是 `NONE/PENDING/PASSED/FAILED`。白名单在 Service 层做（`normalize`），**不放 SQL**：非法值若直接进 SQL 会被当成「查不到」，用户看到空表会以为数据没了；抛 `10001` 并回显允许值，才能区分「没数据」和「参数错了」。

**既有 `by-customer` 补一道 `m.tracking = 'SERIAL'`**：它是 M65 就有的接口，SQL 只按 `SALE_OUT + customer` 过滤。M71 把它搬进「按客户」tab 后真机立刻看到 `batch_no=DEFAULT`（无批号流水）与 `M16C-PUR-001`（`MAT-001 标准纸箱`，`tracking=NONE`，批号恰好长得像序列号）混在「这个客户买过哪些序列号」里。这类报表口径错就**就地改对**（坑 62），不新开并存接口；改动前已 grep 确认只有 `SerialTraceController` + 两个测试类引用，无开放平台外部依赖。

## 5. 前端

| 面 | 内容 |
|----|------|
| 新页面 | `views/report/SerialTrace.vue`：三个 tab + metric 卡 + 表格 + 分页；行末「履历」按钮 |
| 按单据 tab | 单号输入（placeholder「出库 / 收货 / 退货 / 工单 / 盘点 / 调拨 / 处置单号」）+ 状态 + 检验结论 + 查询；列：号 / 物料 / **本单动作**（类型 + 数量 + 客户或供应商）/ 在库 / 当前状态 / 检验结论 / 最近动作 / 履历 |
| 按物料 tab | 物料选择（`materialApi.list`）+ 状态 + 检验结论 + 关键字 + 查询；列：号 / 物料 / 在库（仓 + 数量）/ 当前状态 / 检验结论 / 最近动作 / 最近单据 / 履历 |
| 按客户 tab | 客户选择（`customerApi`）+ 关键字 + 查询（走既有 `by-customer`，**不分页、不显示 metric 卡**）；列：号 / 物料 / 单据号 / 时间 / 数量 / 客户 |
| metric 卡 | 六张：总件数 / 在库 / 已售出 / 已报废 / 检验不合格 / 其他（已出库 + 未知，两个计数合并成一格） |
| 履历抽屉 | `components/SerialTraceDrawer.vue`（从 `Serial.vue` 抽取）：档案描述 + 时间线 + 在库 + 同工单用料 |
| 空态 | 「该单据没有涉及序列号件」/「没有匹配的序列号」；不使用 `el-empty` 的英文默认文案 |
| 列宽预算 | 视口 1560、侧栏 232 → 内容约 1300px。「按单据」八列：号 150 / 物料 180 / 本单动作 200 / 在库 150 / 状态 110 / 检验结论 100 / 最近动作 170 / 操作 70 = **1130px**，余量约 170px；**加列前先算总和**（坑 43/59 已反复踩——「检验结论」原本漏了这一列，回归脚本第一条断言就抓到） |
| 状态字典 | 追溯页自有 `TRACE_STATUS`（含 `SCRAPPED` → 「已出库（盘亏/其他出库/退供应商）」），不复用档案页的状态表（D14） |

## 6. 测试口径（`SerialTraceReportTest`，20 例）

| # | 用例 | 断言要点 |
|---|------|---------|
| 1 | `byDocSalesDelivery` | 出库单 → 件数与号正确、`docTransType=SALE_OUT`、`docDirection=OUT`、`docPartnerName=客户名`、`onHandQty=0`、状态 `SOLD` |
| 2 | `byDocPurchaseReceive` | 收货单 → `docTransType=PUR_IN`、`IN`、供应商名、状态 `IN_STOCK`、`onHandWarehouse` 有值 |
| 3 | `byDocWorkOrderIssue` | 工单领料（`MES_OUT`，`bizNo=工单号`）→ 号出现在该工单号下、状态 `CONSUMED`（服务层直接造数） |
| 4 | `byDocDisposal` | 处置单 `SD…` → 状态 `DISPOSED`、`docTransType=SERIAL_SCRAP`、`lastDocNo=处置单号` |
| 5 | `byDocUnknownDoc` | 不存在的单号 → `total=0`、`rows` 空、**不抛异常** |
| 6 | `byDocIgnoresLotMaterial` | 批次物料（`tracking=LOT`）的单据 → 空（不把批次号当序列号） |
| 7 | `searchByMaterialStatuses` | 同物料下 在库/已售/报废 各一件 → 三行状态各正确 |
| 8 | `searchStatusInStock` | `status=IN_STOCK` 只回在库件 |
| 9 | `searchStatusDisposed` | `status=DISPOSED` 只回报废件 |
| 10 | `searchByKeywordSerialNo` | 关键字命中号 |
| 11 | `searchByKeywordMaterialCode` | 关键字命中物料编码 |
| 12 | `searchPaging` | `total` 正确、第 2 页与第 1 页无重叠、`pageSize=500` 被 clamp 成 200（看 `summary.pageSize`） |
| 13 | `summaryFollowsFilter` | 加 `status=IN_STOCK` 后 `summary.inStock == total`、`summary.sold == 0`（坑 64 的另一侧） |
| 14 | `statusConsistentWithTrace` | 同一号：`search.status` 与 `trace.status` 完全相同（D3 护栏） |
| 15 | `inspectionFilter` | `inspectionStatus=FAILED` 只回检验不合格件，且 `onHandQty` 正确 |
| 16 | `summaryPartsAddUp` | 六个状态计数之和 == `total`（含 `unknown` 那一档） |
| 17 | `searchRequiresMaterialOrKeyword` | 两者皆空 → `10001` |
| 18 | `byDocRequiresDocNo` | 空 `docNo` → `10001` |
| 19 | `byDocTransferPairShowsTwoRows` | 一张调拨单（同号转出+转入）→ 2 行、`docDirection` 分别为 `OUT`/`IN`、`total=2`（D4 的成对口径） |
| 20 | `byCustomerWithoutKeyword` | `by-customer` 不传 `keyword` 正常返回 1 行（`keyword=null` 时 PG 曾推不出参数类型 → 500）；同一张出库单里再造一条批次物料流水 → 不出现在序列号清单里（`tracking='SERIAL'` 过滤） |

**必跑回归**：`SerialNumberTest`(20)、`SerialInspectionTest`(14)、`SerialDisposalTest`(17)、`PurchaseReturnTest`(16)、`InventoryCostLedgerTest`(14)——后两个虽与 `TransTypeScope` 无关，但改了 `SerialTraceService`（D3）后顺带跑成本很低。

## 7. 自审

- **Q1 为什么不做「按批次」？** 没有 lot 主数据；`base_serial.batch_no` 全系统无写入（§1.5）。做了只会得到一张恒空的表，用户会以为「数据没进来」。要做得先建批次主数据 + lot↔serial 关系 + 收货/生产写入批次，是独立里程碑。
- **Q2 为什么不复用 M67 的开放接口？** 开放接口是给 MES/外部系统用的（签名鉴权，只出 `trace` 与 `by-customer`），面向外部契约要稳定；本报表是内部控制台，需要分页、状态、检验筛选。两套入口各自演进，**不复用**（外部契约不因内部报表需求变形）。
- **Q3 `by-doc` 为什么不按单据类型校验存在性？** 校验要 join 十几张单据表，而「单据不存在」与「单据里没有序列号件」对用户是同一句话：「这张单没有序列号」。校验只会多一条错误路径。
- **Q4 一张出库单 1200 件会不会崩？** 分页 20/页（可切 50/100），`total` 与分项计数由单独的汇总查询给（不随分页变化）；上限 200 防「手工改 URL 传 5000」。
- **Q5 状态规则两处写（Java 分支 + SQL CASE）会不会漂？** 会，所以：① 同文件并排、注释交叉引用；② 例 14 交叉断言；③ 例 8/9 覆盖最易漂的两个分支。这是本设计唯一的妥协点——另一条路是「过滤全在 Java」但会失去 SQL 分页（`total` 与页内行数对不上），报表不能牺牲分页。
- **Q6 报废件在「按物料」里显示「不合格 + 已报废」会不会矛盾？** 不矛盾：M70 只接受检验 `FAILED` 的件报废，这正是它该有的样子。
- **Q7 为什么时间列用 `trans_time`？** 期初/补账的 `created_time` 是操作当天、`trans_time` 才是业务日（坑 77 已踩过：拿 `created_time` 回放会得到错的快照）。
- **Q8 抽 `SerialTraceDrawer` 会不会改坏 `Serial.vue`？** 只搬模板 + 三个状态；`m65-check.mjs` / `m66-check.mjs` 的追溯断言是护栏，M71 回归会重跑这两个脚本。
- **Q9 「按客户」tab 为什么不显示 metric 卡？** 客户维度返回的是 `SerialSearchRow`（只有「买到过」的单据行，没有派生状态）。显示一排 0 会被理解成「该客户没有不合格件」，这是**假结论**。宁可不显示（D8）。
- **Q10 同号不同物料（schema 允许 `uk(tenant_id, material_id, serial_no)`）怎么算？** `hit` 的主键是 `(material_id, serial_no)`，`total` 定义为「(物料, 号) 组合数」。业务上一件一桶号全局唯一，这条只是 schema 层面的兜底，不额外造用例。

## 8. 影响面

| 面 | 影响 |
|----|------|
| 迁移 | `V71__serial_trace_index.sql`：两条部分索引（D10），不改表结构、不改实体 |
| report 模块 | `SerialTraceController` +2 端点；`SerialTraceService` +2 方法、`deriveStatus` 改为调 `SerialStatusDeriver`（`isIssue`/`isProduction` 两个私有谓词一并搬入）；`SerialTraceMapper` +3 条 `@Select("<script>")` 查询（两条分页 + 一条汇总，复用同一套 `hit/stock/last_tx` 片段常量）；新 `SerialStatusDeriver`、`SerialRow`、`SerialSummary`、`SerialSearchPage` |
| 权限 | 无新增（复用 `report:analysis`） |
| 前端 | 新建 `views/report/SerialTrace.vue`、`components/SerialTraceDrawer.vue`；`api/serial.ts` +2 函数与类型；`router/index.ts` +1 路由；`layout/Index.vue` +1 菜单项；`base/Serial.vue` 改用抽屉组件 |
| MES / 开放平台 | 无改动 |
| 其它报表 | 无改动（`Analysis`/`InventoryCost`/`WorkOrderCost` 复用同一权限，互不影响） |

## 9. 交付记录

| 步 | 内容 | 证据 |
|----|------|------|
| 设计 | 本文（D1–D15、§4.1 三条 SQL、§6 20 例、§7 自审 Q1–Q10） | 提交 `657fae7` |
| 后端 | `V71__serial_trace_index.sql`（`idx_inv_trans_biz_no` / `idx_inv_trans_batch`）、`report/support/SerialStatusDeriver.java`、`SerialTraceMapper` 三条查询、`SerialTraceService.query/normalize/fillNames`、`SerialTraceController` +`/by-doc` +`/search`、三个 DTO | 提交 `ecbb736` |
| 测试 | `SerialTraceReportTest` 20 例全绿；必跑回归 `SerialNumberTest`(20)、`SerialInspectionTest`(14)、`SerialDisposalTest`(17)、`PurchaseReturnTest`(16)、`InventoryCostLedgerTest`(14) 全绿 | `mvn -o test -pl yichen-erp-admin -Dtest=…` |
| 前端 | `views/report/SerialTrace.vue`（三 tab + 六张卡 + 八列 + 分页）、`components/SerialTraceDrawer.vue`（从 `base/Serial.vue` 抽出）、`api/serial.ts` +3 类型 +2 函数、路由与手写侧栏菜单 | 提交 `9d6f251` |
| 真机 | 8 个场景（按单据 报废/出库、按物料 13 件与状态分布、状态筛选、检验筛选、空/非法参数、clamp）+ 按客户；真机数据：`SD20261224-001`→`SN2026-M68-NEW`(已报废)、`SD20261224-005`→`SN2026-A003`(已售)、`SN-TEST-01` 共 13 件（在库 7 / 已售 3 / 已投料 2 / 已报废 1 / 不合格 2） | curl 逐条核对，见各步日志 |
| 回归 | `e2e/m71-serial-trace.mjs`：**26 OK / 0 FAIL**，截图 `m71-01..04` | `node e2e/m71-serial-trace.mjs` |
| 真机修掉的问题 | ① 按客户 500（`keyword` 缺 `jdbcType`）② 按客户混入 `DEFAULT` / `MAT-001 标准纸箱`（补 `tracking='SERIAL'`）③ 按单据漏「检验结论」列（回归抓到）④ 汇总 `total` 与 `rows` 不一致（例 19 抓到） | — |
