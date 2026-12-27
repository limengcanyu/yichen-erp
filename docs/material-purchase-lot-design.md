# M114 物料采购批量参数（最小起订量 + 整箱倍数）

> 目标：把「这货 500 起订、按 100 的倍数下」从**采购员的脑子**变成**主数据**。
> 一期只做 ERP 侧（字段 + 校验 + 页面 + 导入 + 开放接口带出），MES 的 MRP 取整消费放到 M115（§6）。

## 0. 结论

`base_material` 已经有安全库存（V37）、采购提前期（V24）、默认供应商（V23）、保质期（V32）、追踪方式（V67），**唯独没有采购批量约束**：最小起订量（MOQ）与整箱/整托倍数（rounding value）。

后果是链路断在最后一公里：MES 的需求计划算出「净需求 37 个」（`MrpLine.netQty`），推到 ERP 变成请购单 37 个，采购员手工改成 100 才能下单——改多少靠经验，系统里也没有任何地方记「这家供应商 500 起订、按 100 的倍数」。MES 的差距登记早已点名这条：*「批量取整 / 最小起订量 / 安全库存：`md_material` 没有这些字段，要做得先在 ERP 主数据加字段再同步」*（`yichen-mes/docs/requirement-plan-design.md` §9）。安全库存那半已由 M24-D 补完，**批量这半还是空的**。

本期补上这两个字段并让开放接口自然带出，MES 侧就能在下一期直接消费，不需要再改 ERP。

## 1. 证据（真机 + 代码，2026-12-27）

### 1.1 两仓物料表的真实形状

| 表 | 列 | 有批量参数吗 |
|---|---|---|
| `base_material`（ERP，权威） | `V3` 基线 13 列 + `default_supplier_id`(V23) / `lead_time_days`(V24) / `shelf_life_days`(V32) / `safety_stock`(V37) / `tracking`(V67) | **否** |
| `md_material`（MES，ERP 的只读缓存） | `V13` 13 列 + `safety_stock`(V38) / `lead_time_days`(V39) / `tracking`(后续) | **否** |

> 顺带核实了两条容易误判的「已完成」：MES 的安全库存镜像与时间围栏**都已落地**（`V38__mrp_safety_stock_fence.sql`，M24-D：`md_material.safety_stock` + `mrp_release.fence_days`），所以差距登记里「批量取整 / 最小起订量」是**唯一还没动的部分**，不能照抄 §9 的整条去理解成三件都没做。

两次扩展都遵循同一个模式：**ERP 先加列 → 开放接口带出 → MES 缓存加列 + 同步**。本期只做第一步，但字段名一次定死，避免 M115 再改。

### 1.2 消费方现在长什么样

MES `MrpLine` 的关键字段：`demandQty` / `supplyQty` / `netQty` / `safetyStockQty` / `leadTimeDays` / `suggestedOrderDate` / `orderDateState`。**净需求直接就是建议量**，中间没有取整这一步——这正是要补的位置（M115）。

ERP 侧没有任何「补货建议 / 采购建议」入口（采购请购单是纯手工或由 MES 推送），所以本期不涉及 ERP 内部计算口径的变化。

### 1.3 开放接口的形状决定了改动面

`GET /api/v1/open/v1/base/materials` 返回的是 `OpenPage<BaseMaterial>`——**直接序列化实体**，没有中间 DTO。所以实体加两列 = 接口自动多两个字段，MES 侧 `ErpMaterialDto` 加两个字段即可，ERP 侧零额外改动。这也意味着字段命名要与 MES 现有风格一致（camelCase：`minOrderQty` / `orderMultiple`）。

### 1.4 迁移号

`db/migration` 现有最大是 `V95`（M113 的存量订正）。本期用 **`V96`**。

## 2. 方案取舍

| 方案 | 做法 | 取舍 |
|---|---|---|
| **A（选）** | 字段落在 `base_material`，物料级一套默认批量 | 中小离散制造一个物料通常只有一个主要来源；一列到底、零新表、开放接口自动带出、MES 同步只加两列 |
| B | 供应商-物料信息记录（SAP info record / 货源清单） | 更准（同物料不同供应商可以不同 MOQ），但要新表 + 一物料多供应商矩阵 + 采购单按供应商取参数，本期体量与收益不匹配 → §6 |
| C | 不建字段，采购单手工改 | 现状，等于把规则留在人脑里，跨仓也传不过去 |

**取整公式必须定死顺序**，否则两个实现会给出两个数：

```
建议量 = max(min_order_qty, ceil(净需求 / order_multiple) × order_multiple)
order_multiple = 0 → 不取整（只受 MOQ 约束）
min_order_qty  = 0 → 不设下限（只受倍数约束）
两者都为 0        → 建议量 = 净需求（等价于今天的行为）
```

先取整、再抬到 MOQ。**顺序会真的分叉**：`MOQ=500、倍数=300、净需求=37`，先取整得 `ceil(37/300)×300 = 300` → 抬到 500 → **500**；先抬 MOQ 得 `max(37,500) = 500` → 再取整到 300 的倍数 → **600**。所以「先取整后抬 MOQ」不是风格选择，而是唯一能保证「结果同时满足两个约束、且不虚增」的顺序：抬到 MOQ 之后再取整会越过 MOQ 一个步长。

## 3. 决策

- **D1** 两个字段：`min_order_qty DECIMAL(18,4) NOT NULL DEFAULT 0`、`order_multiple DECIMAL(18,4) NOT NULL DEFAULT 0`。金额型精度统一 4 位（与 `safety_stock` 一致）。
- **D2** 校验只在「负数」这一条上拒绝（`10001 最小起订量不能为负` / `整箱倍数不能为负`）。**不拦** `order_multiple < min_order_qty`（MOQ 小于一整箱是常见合法配置：500 起订、按 100 的倍数）。**不拦** `order_multiple = 0 && min_order_qty > 0`（只设下限）。
- **D3** 页面把两项放在既有「计划参数」区，紧挨安全库存与采购提前期——它们同属 MRP 入参，分开放会让用户找不到。
- **D4** Excel 导入加两列（13 → **15 列**），列名与页面表头同词（坑 178）：`最小起订量`、`整箱倍数`。
- **D5** 不新增端点、不改开放接口 DTO（实体直出）。**不新建独立主数据页**——两个字段单独开页面，用户维护物料时要跑两个地方。
- **D6** 本期**不加采购单硬校验**：请购/采购单可以填小于 MOQ 的数量（紧急小批量、样品单是真实场景）。字段是「默认值 + 建议依据」，不是「采购下限」。要不要拦放到 M115 之后按使用反馈定。

## 4. 改动清单

### 4.1 迁移 V96

```sql
ALTER TABLE base_material ADD COLUMN IF NOT EXISTS min_order_qty DECIMAL(18,4) NOT NULL DEFAULT 0;
ALTER TABLE base_material ADD COLUMN IF NOT EXISTS order_multiple DECIMAL(18,4) NOT NULL DEFAULT 0;
COMMENT ON COLUMN base_material.min_order_qty IS '最小起订量（MOQ）：建议采购量不得低于此值；0 = 不设下限';
COMMENT ON COLUMN base_material.order_multiple IS '整箱/整托倍数：建议采购量向上取整到该倍数；0 = 不取整';
```

存量行取 0（= 今天的行为），**不需要回填**：`NOT NULL DEFAULT 0` 会让既有行立刻满足约束，语义上「未维护 = 不约束」也与现状一致。

### 4.2 后端

| 文件 | 改动 |
|---|---|
| `yichen-erp-base/.../entity/BaseMaterial.java` | 加 `minOrderQty`、`orderMultiple`（`BigDecimal`），注释写明「0 = 不约束」与取整顺序 |
| `yichen-erp-base/.../service/MaterialService.java` | `checkFields` 加两条非负校验（与 `code`/`name` 一样收进「收集全部问题」的列表，导入侧能一次报全） |
| `yichen-erp-base/.../imports/MaterialImportSpec.java` | 加两列 `ImportColumn.money("最小起订量", "≥0，最多 4 位小数；空 = 不设下限", "500")`、`ImportColumn.money("整箱倍数", "≥0，最多 4 位小数；空 = 不取整", "100")`；`toEntity` 里 set 这两个字段 |
| 开放接口 | **零改动**（实体直出） |

`update` 路径要留意坑 61 家族：`updateById` 跳过 null，前端把 500 清成 0 时传的是 `0`（不是 null），能正常写；但若前端传 `undefined`（字段被删掉）会保留旧值。页面 `emptyForm` 必须显式给 `minOrderQty: 0, orderMultiple: 0`。

### 4.3 前端

| 文件 | 改动 |
|---|---|
| `yichen-erp-ui/src/views/base/Material.vue` | `columns` 加两列（`minOrderQty` 105px / `orderMultiple` 105px，0 显示 `—`）；`formFields` 加两项（`type: 'number', precision: 4`，placeholder 写清公式）；`emptyForm` 加两个 0 |

**列宽要先算总和**（坑 43/59）：现有 10 列定宽合计约 1,150px，加两列 210px 到约 1,360px，容器在 1440 宽屏仍放得下；若被挤，先收 `spec`/`name` 的 `minWidth`，不要删列。

### 4.4 文档

`docs/progress-log.md` 记录；`AGENTS.md` 视实施情况加坑（取整顺序、导入列数联动）。

## 5. 测试用例表（`MaterialPurchaseLotTest`，新建，11 例）

| 编号 | 场景 | 期望 |
|---|---|---|
| T1 | 新建物料不传这两项 | 落库均为 0，读回 0（不是 null） |
| T2 | `minOrderQty = -1` | `10001`，消息含「最小起订量」 |
| T3 | `orderMultiple = -0.5` | `10001`，消息含「整箱倍数」 |
| T4 | 正常值（500 / 100）创建后读回 | 两值一致；分页列表也带出 |
| T4b | `倍数(100) < MOQ(500)` | **不报错**（这是合法配置：500 起订、按 100 的倍数） |
| T5 | 导入 15 列（含两列） | 解析正确落库 |
| T6 | 导入时「整箱倍数」填负数 | 行错误定位到该行该列；**整份拒绝**（导入内核 M93 D7：一行错就一行都不写），好行也不落库 |
| T7 | 开放接口 `base/materials` | 返回体含 `minOrderQty` / `orderMultiple`（MES 同步可见） |
| T8 | 更新时只传 `code`/`name`（模拟老前端、不带新字段） | 两个批量字段**保持原值**不被清空（`updateById` 跳 null，坑 61 家族；这是老前端兼容的锁） |
| T9 | 显式传 `minOrderQty = 0` 更新 | 变成 0（`0` 不是 `null`，能写进去；与 T8 成对，锁住「跳过 null ≠ 跳过 0」） |
| T10 | 更新时传负数 | 同样 `10001`（更新路径不能绕过校验，且异常后原值不变） |

反向验证（各只红目标用例）：

| 验证 | 改动 | 期望 |
|---|---|---|
| A | 迁移去掉 `DEFAULT 0`、字段允许 NULL | T1 红（读回 null） |
| B | `checkFields` 去掉两条非负校验 | T2 / T3 红 |
| C | 导入 spec 漏掉 `orderMultiple` 的 set | T5 红 |
| D | 更新改成 `update(entity, wrapper)` 全字段覆盖 | T8 红（老前端一提交就把 500 清成 null/0） |

## 6. 不做

- **供应商-物料级批量参数**（SAP info record / 货源清单）：同物料多供应商各自不同 MOQ。要做需要新表 + 采购单按供应商取参数，本期只做物料级默认。
- **采购单位换算**：采购单位（箱）↔ 库存单位（个）的换算率。现在是同一单位，倍数只是数量步长。
- **多层取整**（整包 → 整箱 → 整托）：只做单层 `order_multiple`。
- **阶梯 MOQ / 阶梯价**：数量区间对应不同 MOQ。
- **MES 侧取整消费**：`MrpLine.suggestQty` 的取整、页面「取整前/后」展示、推送请购单时带取整量——全部放 **M115**，本期只保证字段能同步过去。
- **采购单硬校验**（下单量 < MOQ 就拒）：见 D6。

## 7. 已知局限

1. 一个物料只有一套批量参数，多供应商时必然有一家不准——这是 A 方案已知代价，靠 M115 之后的使用反馈决定要不要上 info record。
2. 字段是「建议依据」，采购单可以无视它填任意数量；系统不会提示「低于最小起订量」。
3. 开放接口直出实体，字段名就是列名的 camelCase；MES 侧必须按 `minOrderQty` / `orderMultiple` 解析，不能按 `min_order_qty`。
4. 存量 63 个物料（真机 tenant 1）全部是 0，等于「不约束」；本期不做批量预置，靠用户按需维护（预置等于替用户编造供应商规则）。

## 8. 验收要点

1. `mvn test` 跑 `MaterialPurchaseLotTest`（11 例）+ 回归 `MasterDataImportTest`（导入列数从 13 变 15 会连带改列数断言）、`MaterialSafetyStockTest`（同表扩展）、`OperLogTest`（有调开放接口 `base/materials`）。
2. 真机：迁移执行后 `base_material` 两个新列存在且存量行全 0；`SELECT count(*) FILTER (WHERE min_order_qty <> 0 OR order_multiple <> 0)` 为 0。
3. 真机：页面新建一个物料填 500 / 100，列表与表单都能读回；改成 0 能存下去。
4. 真机：导入一个 15 列的 Excel，两列被正确落库；把倍数填负数时该行报错、**整份拒绝**（`ImportKernel` 一行错一行都不写，M93 D7 → 本例 `created=0 failed=1`）。
5. 真机：`GET /api/v1/open/v1/base/materials?pageNum=1&pageSize=5` 返回体含两个新字段（签名调用，见坑 19）。
6. 浏览器回归 `e2e/m114-material-lot.mjs`：菜单可达、两列可见、新建/编辑弹窗两项存在、填负数前端放行由后端 10001 拦（前端不重复校验）。

## 9. 发布顺序

1. 迁移 V96（加列，不写数据）。
2. 后端实体 + 校验 + 导入 spec。
3. 前端页面两列 + 表单两项。
4. 测试 11 例 + 反向验证 A–D。
5. 真机验收（§8 的 2~5）+ 浏览器回归。
6. 文档同步 → 提交推送 → 查 CI。

MES 侧无改动，按「ERP 先发、MES 下一期」的顺序发布不产生跨仓不一致（MES 现在读不到这两个字段，行为不变）。

## 10. 真机实测与验收

### 10.1 迁移与库结构（2026-12-27）

后端重启后 `DbMigrate` 打出 `Migrating schema "public" to version "96 - material purchase lot"` / `Successfully applied 1 migration ... now at version v96`。`information_schema.columns` 核对：

| column_name | data_type | is_nullable | column_default |
|---|---|---|---|
| min_order_qty | numeric | NO | 0 |
| order_multiple | numeric | NO | 0 |

存量行两列全 0（加列即默认值，无需订正脚本）。

### 10.2 接口实测（真机 18080，admin）

1. `POST /api/v1/base/materials`（`minOrderQty=500, orderMultiple=300`）→ `code=0`，回体 `moq=500 mult=300`。
2. `PUT /api/v1/base/materials/{id}` 只传 `{"name":"…-改名"}` → `code=0`，再查列表 `moq=500.0 mult=300.0`：**部分更新不清空新字段**（坑 16 的反面）。
3. `POST` 传 `minOrderQty=-1` → `code=10001 最小起订量不能为负`。
4. 15 列 Excel 导入（下载模板 → 填一行 MOQ 500 / 倍数 100 → `POST /import`）→ `created=1 failed=0 errors=[]`，列表回读 `moq=500.0 mult=100.0`。

开放接口 `GET /api/v1/open/v1/base/materials` 未做真机签名调用：`sys_open_app.app_secret_cipher` 是密文，命令行拿不到明文密钥（只有创建应用那一次返回明文）。字段曝露由 `MaterialPurchaseLotTest#t7OpenApiExposes` 覆盖，实体直出无中间 DTO，加字段即随 `OpenPage<BaseMaterial>` 返回。

### 10.3 前端改动与浏览器回归

物料页把两列合成一列「采购批量」：两列各 110px 会把「追踪方式」挤出可视区（坑 43/59），而 MOQ 与整箱倍数本就是一对参数（SAP MARC-MINBM / MARC-BSTRF 相邻），合成后总宽 1,599px、`追踪方式` 右边界 1,585 < 表格右边 1,731，仍在可视区。

`e2e/m114-material-lot.mjs`：**16 OK / 0 FAIL**（0 pageerror、0 console.error、0 个 `code≠0`）：

| 断言 | 结果 |
|---|---|
| 表头有「采购批量」、不再单列两列 | OK |
| 「追踪方式」仍在表格可视区（右 1,585 ≤ 1,731） | OK |
| 新建弹窗含「最小起订量」「整箱倍数」两项 | OK |
| 列表显示「起订 500 / 整箱 300」 | OK |
| 编辑回填 500.0000 / 300.0000 | OK |
| 改倍数 300→120 后显示「起订 500 / 整箱 120」 | OK |
| 接口挑出的两条都为 0 的物料（SN-TEST-01）该列显示 `—` | OK |

截图：`e2e/m114-01-create.png`、`m114-02-list.png`、`m114-03-edit.png`、`m114-04-dash.png`。

### 10.4 反向验证（4 条，均实红）

| 注入 | 期望红 | 实测 |
|---|---|---|
| A 迁移去掉 `NOT NULL DEFAULT 0` | T1 | 红：「最小起订量不能是 null：0 = 不设下限」 |
| B 注释 `checkLotParams` 两个 if | T2/T3 | 各红 |
| C 删 `map` 的 `setOrderMultiple` | T5 | 红：`MaterialPurchaseLotTest.java:142` 断言「整箱倍数=100」失败（落库为 0） |
| D `update` 改全字段覆盖（显式 set 含 null） | T8 | 红：`null value in column "min_order_qty" violates not-null constraint` |

> 坑（本轮新增）：读 surefire XML 判断反向验证结果时，**failure 的断言行号必须与当前源文件对得上**。C 轮第一次看到 `failed=1` 就以为是校验报错，实际是**读到了上一轮的旧报告**（行号 142 ≠ 当时文件 138），`failed` 那 1 是旧数据；新报告里红的是「倍数落库 0」这条取值断言。

