# 雪花 id 精度与类型一致性治理（M95）设计

> 目标：把「19 位雪花 id 在前端被当数字处理」这一类缺陷**修掉现存实例**，并加一道
> **构建期门禁**，让同类写法再也进不了主干。不是一次性把 552 处类型声明全改完（§8）。

## 0 结论

1. 后端**已经**做对：`JacksonConfig` 把 `Long` / `long` 全局配成 `ToStringSerializer`，所有 id 以字符串下发。
   风险全在前端——`api/*.ts` 里有 **552 处** `id?: number` / `id: number` 声明（运行时是 `string`，类型是谎话）。
2. 这类谎话已经造成 **3 起真实缺陷**（M94 批量变更已修，本轮发现 2 起未修）：
   - **成本重估单详情永远打不开**：`CostAdjust.vue` 用 `Number(row.id)` 拉详情，被 `catch` 静默吞掉，界面看着正常；
   - **内置超级管理员的「删除」按钮没被禁用**：`RoleList.vue` 写的是 `row.id === 1`，而后端下发的是 `"1"`，严格比较恒 `false`。
3. 本轮做三件事：**修这 2 处** + **加构建期门禁脚本**（扫 4 类模式，挂 `prebuild`，CI 自动执行）+ **e2e 双向锁死**（先跑红、修后跑绿）。
4. **不做**：552 处类型声明统一改 `string`（连带数百处赋值报错、回归面覆盖全前端），列入后续按模块分批（§8）。

## 1 现状核查（真机证据，非推测）

### 1.1 后端确实全局字符串化

`yichen-erp-framework/src/main/java/com/yichen/framework/config/JacksonConfig.java`：

```java
.serializerByType(Long.class, ToStringSerializer.instance)
.serializerByType(Long.TYPE, ToStringSerializer.instance);
```

真机 `GET /api/v1/system/roles?pageNum=1&pageSize=5` 首行：`{"id":"1","tenantId":"1", ...}`——**带引号**。

### 1.2 缺陷 A：成本重估单详情永远拉不到（静默）

`yichen-erp-ui/src/views/inventory/CostAdjust.vue:183`：

```ts
const data: any = await getCostAdjust(Number(row.id))
```

真机对照（同一张单）：

| 请求 | 结果 |
|---|---|
| `GET /api/v1/inventory/cost-adjusts/2136642581218516993` | `0 success` |
| `GET /api/v1/inventory/cost-adjusts/2136642581218517000` | `10004 成本调整单不存在` |

右列就是 `Number("2136642581218516993")` 的结果（double 只能保留 17 位有效数字，末尾被舍入）。
更麻烦的是 `openDetail` 的 `catch {}` 里写着「明细拉取失败时保留列表行数据，不阻塞查看」——
列表接口 `InvCostAdjustController.list` 返回的是**同一个实体全字段**，所以详情拉失败时抽屉里显示的是列表行，
字段一样、界面完全正常，**用户与开发者都看不出异常**，只有抓网络才看得到那条 10004。

### 1.3 缺陷 B：内置超级管理员的删除按钮没禁用

`yichen-erp-ui/src/views/system/RoleList.vue:23`：

```html
<el-button link type="danger" :disabled="row.id === 1" ...>删除</el-button>
```

后端下发 `"1"`（字符串），`row.id === 1` 恒 `false` → 按钮永远是亮的。
后端有守卫（真机 `DELETE /api/v1/system/roles/1` → `10001 内置超级管理员角色不允许删除`），所以**不会真删掉**，
但「界面允许点、点了报错」是明确的可用性缺陷，且掩盖了「这是内置角色」的设计意图。

### 1.4 已发生过的同类事故（M94）

`BaseList.submitBatch` 曾写 `map(r => Number(r.id))`，批量变更每次都报 `10004 客户不存在或已删除`；
真机 curl 手工拼精确 id 全过，只有浏览器点选才暴露（见 `AGENTS.md` 坑 188）。

### 1.5 全仓扫描结果（本轮实测）

- `src/**` 里 `Number(<...>.id)` / `parseInt(<...>id)` 的实例：**1 处**（缺陷 A，M94 那处已修）。
- `id` 与数字字面量严格比较（`.id === <数字>`）：**1 处**（缺陷 B）。其余 `===` 比较两侧都是同源字段（字符串对字符串），无风险。
- `api/*.ts` 里 `id` 声明为 `number`：**552 处**，分布 18 个文件（`finance.ts` 164、`inventory.ts` 63、`purchase.ts` 61、`sales.ts` 57、`report.ts` 30 等）。
- 其它 `Number(...)` 调用（`Number(row.quantity)`、`Number(price)`、`Number(data.total)`）都是金额/数量/计数，**与 id 无关，不动**。

## 2 方案取舍

| 方案 | 判断 |
|---|---|
| **A. 前端改成 `json-bigint` / 自定义 parse 保留精度** | 否决：后端已经下发字符串，问题不在解析层；引入第三方库只是给「类型谎话」续命 |
| **B. 后端把 id 改成数字下发** | 否决：19 位必然丢精度，这是 Java/JS 的硬事实 |
| **C. 552 处类型声明一次性改 `string`** | 本轮否决：机械替换后 `vue-tsc` 预计数百处赋值报错（`ref<number>`、`(id: number)` 参数、`el-select` 的 value 类型），一次改完回归面覆盖全前端，违反「一次一个组件」；且当前只有 2 个真实缺陷，收益/风险不匹配 |
| **D. 修现存 2 处 + 构建期门禁 + e2e 双向锁死**（本轮） | 采纳：直接消灭缺陷；门禁让新代码写不出同类模式；e2e 保证这两个页面长期不退化 |

## 3 决策

- **D1 门禁而不是规范**：只写进 `AGENTS.md` 靠人记不住（188 号坑已经写过一次，`CostAdjust.vue` 仍然是老写法——它是 M22-B 时写的，比坑更早）。必须有会失败的脚本。
- **D2 门禁挂 `prebuild`，不单独加 CI 步骤**：CI 前端 job 跑的是 `npm install && npm run build`，`prebuild` 会被 npm 自动前置执行，**零改 workflow**。
- **D3 只扫「确定是 id」的模式**，不做「所有 Number 都不许用」：`Number(row.quantity)` 合法且大量存在，误报会让门禁被绕过。
- **D4 注释行跳过**：`AGENTS.md` 与源码注释里会引用 `Number(row.id)` 作为反例（如 `api/base.ts` 的注释），扫到就跳过（行首 `//`、`*`、`/*`）。
- **D5 白名单为空，不留后门**：真有必须转换的场景，写法要改成 `String(x.id)` 或用 `BigInt`，不需要例外。
- **D6 不改后端**：后端已正确，本轮零迁移、零 Java 改动（除文档）。
- **D7 `getCostAdjust` 的参数类型放宽为 `string | number`**，与 `finance.ts` 里既有的 `updateReceivableSalesman(id: number | string, ...)` 保持一致口径；不强制全仓统一。
- **D8 缺陷 B 用 `String(row.id) === '1'` 而不是 `row.id === '1'`**：类型声明是 `number`（谎话），直接比 `'1'` 会被 TS 判为「不可能相等」；`String()` 包裹后既通过类型检查又语义正确，且不依赖「类型已经改对」。

## 4 门禁规则（`yichen-erp-ui/scripts/check-id-precision.mjs`）

扫 `src/**/*.{ts,vue}` 逐行匹配，命中即收集：

| 编号 | 正则（示意） | 拦的是什么 |
|---|---|---|
| R1 | `Number(\s*[\w.$]*\b(id\|Id)\s*)` / `Number(\s*[\w.$]*\.\w*Id\s*)` | 把 id 转数字（缺陷 A 的形态） |
| R2 | `parseInt(\s*[\w.$]*\b(id\|Id)\b` / `parseFloat(...)` | 同上，另一种写法 |
| R3 | `\.\w*[Ii]d\s*===\s*-?\d` / `-?\d\s*===\s*[\w.$]*\.\w*[Ii]d` | id 与数字字面量严格比较（缺陷 B 的形态） |
| R4 | `\+\s*[\w.$]*\.\w*[Ii]d\b`（一元加号，排除 `a + b.id`） | `+row.id` 隐式转数字 |

- 输出格式：`<相对路径>:<行号>: <命中规则> <代码片段>`，末尾汇总 `共 N 处`。
- 退出码：有命中 → `1`（`prebuild` 失败 → `npm run build` 失败 → CI 红）；无命中 → `0` 并打印 `雪花 id 精度检查通过（0 处）`。
- 跳过：行首（去空白后）为 `//`、`*`、`/*` 的行；`.md` 不扫。
- 规则集合刻意保守：宁可漏掉 `x['id']` 这种写法，也不要误报金额/数量导致门禁被业主绕过。

## 5 改动清单

| 文件 | 改动 |
|---|---|
| `yichen-erp-ui/scripts/check-id-precision.mjs` | **新建**：门禁脚本（§4） |
| `yichen-erp-ui/package.json` | 加 `"prebuild": "node scripts/check-id-precision.mjs"` |
| `yichen-erp-ui/src/views/inventory/CostAdjust.vue` | `Number(row.id)` → `row.id`（配合 D7 放宽类型） |
| `yichen-erp-ui/src/api/inventory.ts` | `getCostAdjust(id: number)` → `getCostAdjust(id: string \| number)` |
| `yichen-erp-ui/src/views/system/RoleList.vue` | `row.id === 1` → `String(row.id) === '1'`（D8） |
| `e2e/m95-id-precision.mjs` | **新建**：浏览器回归（§7） |
| `docs/snowflake-id-precision-design.md` | 本文档 |
| `docs/progress-log.md` / `AGENTS.md` | 进度段 + 坑 191（门禁 + 静默 catch 掩盖） |

零迁移、零后端改动。

## 6 测试与反向验证（已执行，下面全是实测）

前端无单测框架（`package.json` 只有 `build`），所以验收分三层：

1. **门禁修前基线**：脚本落地后立刻执行，**命中 2 处**，无任何误报（102 个文件）：
   ```
   src/views/inventory/CostAdjust.vue:183  [R1] Number(row.id)
   src/views/system/RoleList.vue:23  [R3] row.id === 1
   共 2 处。
   ```
   `Number(row.quantity)` / `Number(price)` / `Number(data.total)` 这些合法用法**没有被误报**，说明规则够窄。
2. **e2e 先跑红、修后跑绿**（记录的是一条真实缺陷状态，不是「改回去看它红」）：

   | 断言 | 修前 | 修后 |
   |---|---|---|
   | 内置角色删除按钮禁用 | **FAIL**（`disabled=false`） | OK（`disabled=true`） |
   | 详情接口 `code=0` | **FAIL**（`code=10004 成本调整单不存在`） | OK（`code=0 success`） |
   | 详情返回 `data.id` 与请求 id 一致 | **FAIL**（无 `data`） | OK（`2136642581218516993`） |
   | 非内置角色按钮可用 / 有数据行 / 抽屉单号一致 / 无异常 | OK | OK |

   合计：修前 **5 OK / 3 FAIL** → 修后 **8 OK / 0 FAIL**。
3. **门禁反向验证（已做）**：把 `CostAdjust.vue` 改回 `Number(row.id)` 后跑 `npm run build`，**`prebuild` 直接拦下、构建 `exit=1`**（tsc/vite 根本没启动）：
   ```
   雪花 id 精度检查失败：…
     src/views/inventory/CostAdjust.vue:184  [R1] Number(row.id)
   共 1 处。
   build-exit=1
   ```
   恢复后 0 处、`vue-tsc` 0 错误、`built in 9.95s`。

## 7 浏览器回归 `e2e/m95-id-precision.mjs`

沿用 M93/M94 的脚本范式（系统 Edge headless、`check(label, ok, detail)` 计数、`page.on('response')` 收集 `code!==0`）：

| # | 断言 | 实测 |
|---|---|---|
| 1 | 登录成功 | ✓ |
| 2 | `/system/roles` 首行「超级管理员」的删除按钮 `disabled` = true（**修前 FAIL**） | 修前 `false` → 修后 `true` |
| 3 | 同页其它角色的删除按钮可用——证明不是「全表禁用」蒙对 | ✓ |
| 4 | `/inventory/cost-adjusts` 打开第一行「详情」，`/cost-adjusts/{id}` 响应 `code=0`（**修前 FAIL**） | 修前 `10004` → 修后 `0` |
| 5 | 详情返回的 `data.id` 与请求 URL 里的 id 逐字一致 | `2136642581218516993` 一致 |
| 6 | 抽屉「调整单号」与列表该行一致（防修好后拉到**别的**单） | `CA20261226-256` 一致 |
| 7 | 全程无 `pageerror`、无其它 `code!==0` 响应 | ✓ |

真机前置：需要至少一条 `inv_cost_adjust`（真机已有 `CA20261226-256` 等）；**只读，不造数、不改数据**。截图 `e2e/m95-01-roles.png`、`e2e/m95-02-cost-adjust-detail.png`。

## 8 不做

1. **552 处 `id: number` 声明统一改 `string`**：连带数百处赋值/参数报错，按模块分批（建议顺序：`base` → `inventory` → `finance` → `purchase`/`sales` → 其余），每批一期。
2. **引入 `json-bigint` / 自定义 `transformResponse`**：后端已下发字符串（§2 A）。
3. **改后端 `Long` 序列化策略**：已正确。
4. **给 `request.ts` 加「响应里出现裸大整数就警告」的运行时守卫**：全局序列化已覆盖，真出现说明有接口绕过了 Jackson，属于后端问题，应由后端测试发现，不在前端加噪音。
5. **ESLint 规则**：项目没有 eslint 配置（M94 已确认），为一个规则引入整套 lint 不合算，用独立 Node 脚本。
6. **`x['id']`、解构 `const { id } = row` 后转数字**：正则难以精确覆盖，宁可漏（§4 末条）。

## 9 发布顺序

1. `scripts/check-id-precision.mjs` + `package.json` 的 `prebuild` → **先跑一次，确认命中 2 处**（修前基线）。
2. `e2e/m95-id-precision.mjs` → **跑一次，记录 2 条 FAIL 的截图/输出**（修前基线）。
3. 修 `CostAdjust.vue` + `inventory.ts` + `RoleList.vue`。
4. `node scripts/check-id-precision.mjs`、`npx vue-tsc --noEmit`、`npm run build` 三绿 → e2e 重跑全绿。
5. 真机浏览器手动点一遍两个页面（角色页删除按钮灰、成本重估详情有数据）。
6. 文档（progress-log、AGENTS 坑 191）→ 提交推送 → 查 CI（前端 job 会跑 `prebuild`，等于门禁进了 CI）。

### 9.1 实际执行记录

| 步骤 | 结果 |
|---|---|
| 1 门禁修前 | 命中 2 处（R1 `CostAdjust.vue:183`、R3 `RoleList.vue:23`），扫描 102 文件无误报 |
| 2 e2e 修前 | **5 OK / 3 FAIL**（删除按钮 `disabled=false`、详情 `10004`、无 `data.id`） |
| 3 修复 | 3 个文件 4 行改动 |
| 4 三绿 + e2e | 门禁 0 处、`vue-tsc` 0 错误、`built in 9.95s`、e2e **8 OK / 0 FAIL** |
| 5 浏览器 | 由 e2e 覆盖（真实 Edge headless 点两页，非接口直调） |
| 6 反向验证 | 改回 `Number(row.id)` → `npm run build` `exit=1` 被 `prebuild` 拦下（tsc/vite 未启动）；恢复后 0 处 |

## 10 两点范围决策（设计时提出、实施按此执行）

1. **本轮范围只修这 2 处 + 加门禁**，552 处类型声明留作后续分批——按此执行。
2. **缺陷 B 的写法**用 `String(row.id) === '1'`（D8，不动类型声明），而不是顺手把 `RoleList` 的 `Role.id` 改成 `string`（那会牵出该文件其它 `ref<number>` 连带改动）——按此执行。

## 11 分批清单（第 1 批已落地，见 §11.1）

按「一个模块一期」推进 `api/*.ts` 的 `id: number` → `string`，顺序与规模：

| 顺序 | 文件 | `id: number` 声明数 | 状态 | 备注 |
|---|---|---|---|---|
| 1 | `base.ts` | 2 | **M96 已做** | `BaseData.id` + `salesmanId` 联合类型；连带 7 个页面、5 个 api 文件 |
| 2 | `inventory.ts` | 63 | **M97 已做** | 30 块级 + 28 内联 `xxxId` + 11 处 `getXxx(id)`；连带 2 页（Opening / Stock） |
| 3 | `finance.ts` | 164 | **M98 已做** | 实际 97 块级 + 102 内联 + 53 处 `getXxx(id)`（共 252 处替换）；连带 8 页 |
| 4 | `purchase.ts` / `sales.ts` (+ `quotation.ts` / `purchaseQuotation.ts`) | 61 / 57 | **M99 已做** | 实际 152 处（purchase 60 + sales 56 + quotation 16 + purchaseQuotation 20）；连带 9 页 |
| 5 | 其余 11 个文件 | 约 135 | **M100 已做** | 实际 214 处（比估的多，`report.ts` 就 52 处）；连带 8 页；**至此 `src/api/*.ts` 里 id 的 `number` 声明归零** |

判定标准（每期统一）：`vue-tsc` 0 错误 + `npm run build` 过 + 该模块页面的 e2e 全绿 + 门禁仍 0 处。

**收口状态（M100 完成后）**：`grep -rcE "([A-Za-z]*[Ii]d)\??: number\b|\(id: number|Ids?\??: number" src/api/*.ts` **全部为 0**；`src/views` 里只剩一个 `months = ref<number>(6)`（真是数字，业务量而非 id）。五批合计改 **700+ 处**（第 1 批 1 声明 + 15 连带 → 第 5 批 214 处 + 30 连带），零后端改动、零迁移。

### 11.1 第 1 批实测：`base.ts` 的「2 处」实际是「1 个声明 + 15 处连带」

M96 执行时的事实，纠正了「最小切口」这个直觉：

- `BaseData.id?: number` → `string`，`vue-tsc` 立刻报 **8 处**，分布 7 个页面（盘点 / 处置 / 状态转移 / 调拨 / 采购入库 / 销售出库 / 经营分析），全是「把 `warehouses[0].id` 塞进 `warehouseId?: number` 的表单/明细草稿」。
- 顺着这 8 处往下修，又多出 **10 处**：这些页面的**入参签名**同样是 number——
  `listStocks(params.materialId/warehouseId)`、`createTransfer`、`createStockTransfer`、`listDisposalCandidates`、`createSerialDisposal` / `updateSerialDisposal`（含 `items[].serialId`）、`SerialDisposalCandidate`、`InvSerialDisposal.id`、`purchase.getOrder(id)`、`sales.getSalesOrder(id)`、`report.purchasePriceReport(materialId)`。
- 另外两处 `Record<number, …>` 用它当**索引键**（盘点页 `batchOptions`/`grouped`、出库页 `batchOptions`），必须一起改 `Record<string, …>`，否则 `tsc` 报 `index expression is not of type 'number'`。

**结论（后续每批都要按这个自检）**：一个模块的 id 收口从来不是「改声明」，是三层一起改：

1. **实体/主数据声明**（`interface X { id?: number }`）；
2. **表单草稿与 `ref<number>`**（`warehouseId?: number`、`editingId = ref<number | null>()`）——它们是从主数据下拉里接值的第一站，改不到这里就等于没改；
3. **API 入参签名 + 用它当键的 `Record`/`Map`**——`tsc` 不会替你想到「字符串当对象的键」，但运行时会多出一条 `undefined` 键。

改完的验证只有一条硬的：`vue-tsc` 归零。**能编译过就说明没有漏站**，因为每一站都是强类型传递的。空跑一次 e2e 冒烟（`e2e/m96-id-type-smoke.mjs`）是为了排除「类型对了但值没接上」，不是重复劳动。

### 11.2 第 2 批实测：`inventory.ts`（M97）

- 机械替换三类（块级 `xxxId?: number` 30 处、内联 `xxxId: number` 28 处、`getXxx(id: number)` 11 处 → `string` / `string | number`），`diff` 逐行复核**没有碰到 `quantity` / `price` / `realQty` / `safetyQty` 任何数值字段**。
- `vue-tsc` 只报 **2 个文件 10 处**（`Opening.vue` 的 `EditRow` + 批量加号草稿、`Stock.vue` 的 `safetyForm` / `adjustForm` / `txMaterialId`），修完归零——比第 1 批更顺，因为 `inventory.ts` 的消费者集中在库存模块，不像 `BaseData` 那样被 7 个模块共用。
- e2e `e2e/m97-inventory-id-types.mjs`：**19 OK / 0 FAIL / 0 SKIP**（台账 20 行、流水抽屉 50 行、安全库存与调整库存弹窗各 2 个下拉、仓库 4 行、盘点 9 / 调拨 4 / 状态转移 14 行、期初批量加号弹窗、四个「详情」抽屉全部按 id 拉到真数据）。
- **踩到一个纯 e2e 的假红**：抽屉点击后不等 `el-drawer` 入场动画就数可见元素，读到 `count=0` 报 FAIL；`goto` 后不等表格渲染就数行，读到 `0 行`。两者都是脚本问题，不是产品问题——修法是「先等元素可见 + 600ms 稳定等待」，已固化进脚本的 `gotoPage()`。**判据：同一断言单独跑绿、连跑红，先查等待，别改代码。**

### 11.3 第 3 批实测：`finance.ts`（M98）

- 规模比设计表里的「164」大：**97 个块级 id 字段 + 102 个内联 `xxxId` + 53 个 `getXxx(id: number)`**，实际改 328 行。设计表当初只数了块级声明。
- `vue-tsc` 报 **8 个文件 16 处**，全部是「页面里拿 id 当 number 用」：`ArapStatement`（`partnerId` ref）、`BankRecon`（`editingLineId` / `pickedLineId` 两个 `ref<number | null>`）、`BillPayable` / `BillReceivable`（`onSupplierChange(supplierId?: number)` 之类的回调参数）、`Expense`（`editingId`）、`Invoice`（`TargetOption.id`、`createForm.targetId`、红冲行 `originalItemId/materialId`）、`Opening`（`PartnerOption.id`、`ArapEditRow.partnerId`、`Map<number, PartnerOption>`、`Set<number>`）、`Receivable`（`CollectionLogRequest.receivableId` 初值 `0` → `''`）。
- **一处不能用 `as string` 糊**：期初往来的 `submitArap()` 用 `.filter(l => l.partnerId && l.amount > 0)` 之后 `partnerId` 仍推不出非空，改成类型守卫 `.filter((l): l is ArapEditRow & { partnerId: string; amount: number } => …)`，让「过滤即证明非空」这件事由类型系统担保。
- e2e `e2e/m98-finance-id-types.mjs`：**39 OK / 0 FAIL / 0 SKIP**，覆盖 21 个财务路由逐页可开、应收/应付收款付款弹窗、凭证/发票/报销/票据/对账列表、发票详情按 id 拉取、往来对账单按往来单位出账单、资产负债表 47 行 / 现金流量表 26 行带金额。
- **新踩一个 e2e 坑**：往来对账单的往来单位是 `el-select` 的 **remote 模式**，不输入关键字就**不会发搜索请求**，选项永远为空 → 第一版断言拿到 `SKIP`。修法是先 `fill('C')` 触发搜索再挑可见项（**这正是 `partnerId: string` 入参的验证点，SKIP 掉等于没测**）。

### 11.4 第 4 批实测：`purchase.ts` + `sales.ts`（M99）

- 设计表把 `purchase.ts` / `sales.ts` 列为 61 / 57，实测是 **purchase 60 + sales 56 = 116 处**，但**顺带被迫并入两个文件**：`quotation.ts`（16 处）与 `purchaseQuotation.ts`（20 处）。原因是销售报价页的 `form` 类型是 `SalesQuotation & { items }`（定义在 `quotation.ts`），销售订单页的 `form.salesmanId` 又依赖 `BaseData.salesmanId`——**不改这两个文件，`vue-tsc` 根本归不了零**。第 5 批剩余文件因此从 12 个降到 10 个。
- `vue-tsc` 报 **7 个文件 15 处**，全是「页面里拿 id 当 number 用」，且高度同构：
  - **`doAction(fn: (id: number) => …)` 这个手写签名在单据页重复出现 6 次**（采购订单 / 采购申请 / 采购报价 / 销售订单 / 销售报价 × doAction + doActionRaw）。本轮统一改成 `(id: string | number)`——它只是个把 `row.id` 转手丢掉的行为函数，不需要更窄的类型。
  - **`ref<number>()` 存下拉选择**：`convertSupplierId`、`autoConvertingId`（采购申请）、`supplierId`（采购退货筛选）、`customerId`（销售退货筛选）、`editForm.customerId`（信用改额度）、`compareMaterialId`（比价）。
  - **表单草稿里的来源单据 id**：`purchase/Return` 的 `form.supplierId`、`sales/Return` 的 `form.deliveryId`——第 3 层自检（表单草稿）再次命中。
- **`BaseData.salesmanId` 从 `number | string` 收成 `string`**：M96 当初留成联合类型（「历史数据两种都有」），本轮销售订单 `form.salesmanId = c.salesmanId` 直接报 `string | number` 不能赋给 `string | undefined`。留着联合类型等于把 `number` 这条岔路永久保留，收成 `string` 后全仓 0 错误，说明没有地方真需要 number。
- e2e `e2e/m99-purchase-sales-id-types.mjs`：**29 OK / 0 FAIL / 0 SKIP**，覆盖 12 个采购/销售路由逐页、采购订单与销售订单「详情」抽屉按 id 拉到**同一张单号**（这是 `getOrder(id)` 最直接的验证点）、采购/销售退货单新建弹窗能选来源并出可退行、采购报价比价抽屉选物料并查询无报错、信用「改额度」带出客户、采购申请「转采购订单」弹窗能开。
- **反向验证成立**：把 `getOrder(id)` 改回 `id = Number(id)`，e2e 立刻 `FAIL 采购订单详情抽屉按 id 拉到同一张单 → 抽屉未打开` + `api /v1/purchase/orders/2135986319891894300 code=10004 采购订单不存在`（27 OK / 2 FAIL）。恢复后 29 OK。
- **本轮踩到的三条 e2e 教训（都不是产品 bug）**：
  1. **`fill('a')` 只能对 remote 下拉做**。采购退货的供应商是本地 `filterable` + 中文名，输字母把选项全滤空 → 假红「无可见选项」。判据：`is-remote` 类 / `input[remote]` 才需要先输关键字。
  2. **`el-drawer` 和 `el-dialog` 要一起认**。「比价」是 drawer，第一版只数 `.el-dialog:visible` → 弹窗明明开了却报未打开。
  3. **回归脚本不能按 `/转单/` 模糊匹配按钮**。采购申请首行有两个含「转单」的按钮，前一个是「按默认供应商转单」——点下去是**直接建单的写操作**（还会弹 `MessageBox` 确认），第一版就是这样既误判「弹窗没开」又差点写入脏数据（查库确认未落单）。改成 `/^转采购订单$/` 精确匹配。**凡 e2e 点按钮，正则要精确到「只读入口」，绝不能模糊匹配到会写数据的按钮。**


### 11.5 第 5 批实测：其余 11 个文件（M100）——收口完成

- 设计表估「约 135」，实测 **214 处**（`report.ts` 52 / `purchaseSubcontract.ts` 33 / `serial.ts` 34 / `reportSubcontract.ts` 25 / `prepayment.ts` 18 / `batch.ts` 14 / `workflow.ts` 12 / `auth.ts` 8 / `role.ts` 8 / `openapi.ts` 5 / `org.ts` 5）。估少的根源同 §11.3：设计表只数「块级声明」，内联 `xxxId` 往往是它的两倍。
- `vue-tsc` 报 **8 个文件 30 处**，其中 13 处集中在 `purchase/Subcontract.vue`（`filters.supplierId`、`form.supplierId/warehouseId`、`opLines.keyId`、`refresh(id: number)` 五个声明，改完全部自愈）。其余是报表页的筛选 `ref`：`InventoryCost`（`valuationWarehouseId` / `ledgerMaterialId` / `ledgerWarehouseId`）、`SerialTrace`（`materialId` / `customerId`）、`StockAging`（`warehouseId`）、`SubcontractLedger`（`ledgerQuery.supplierId`）、`base/Serial`（`materialId` / `customerId`）、`finance/Prepayment`（`supplierId` / `applyForm.payableId` / `subcontracts[].id`）、`components/ApprovalTrace`（`bizId` 属性从 `number | string | null` 收成 `string | null`）。
- **批量正则的盲区（本轮补上）**：`xxxId: number` 能命中，但 **`xxxIds: number[]`（复数）打不到**——`applyLedgerReconcile(reconcileId, lineIds?: number[])`、`assignRolePermissions(id, permissionIds: number[])`、`LoginRequest.roleIds: number[]` 三处漏网，直到 `vue-tsc` 报 `RoleList.vue(178) number[] 不能赋给 string[]` 才暴露。**下一轮（或任何批量重命名）要把「复数 Ids + `Id[]`」写进正则。**
- 顺带清掉前几批留下的**退化联合类型**：`string | string`（`finance.ts` 5 处、`sales.ts`、`report.ts`、`batch.ts`、`workflow.ts`）与 `string | number | string`（`finance.ts` 3 处）。这是机械替换「把 `number` 换成 `string`」在原本 `string | number` 或 `string` 上重复施加的产物——`tsc` 不报错，但它把「本来已经对了」的声明又写丑了，且会误导后来人以为这里真的有两个类型。
- e2e `e2e/m100-rest-id-types.mjs`：**27 OK / 0 FAIL / 0 SKIP**，覆盖 13 个路由逐页、存货成本三个 tab（结存估值 41 / 成本明细账 41 / 台账核对 48）、委外台账按供应商筛出 7 行、库龄分析按仓库筛出 20 行、委外加工单详情按 id 拉到 `SC202612-008`、序列号档案按物料筛出 13 行、角色分配权限树 148 节点、用户编辑弹窗角色多选可选出「超级管理员」。
- **反向验证**：把 `getSubcontract(id)` 注入 `id = Number(id)` → `FAIL 委外加工单详情按 id 拉到同一张单` + `code=10004 委外加工单不存在`（25 OK / 2 FAIL）；还原后 27 OK。**注入缺陷时先写成语法正确的形式**——第一版把 `{` 塞到赋值行同一行导致整文件语法错、脚本挂成 24 OK/2 FAIL/1 SKIP，看起来像产品坏了。
- 全量回归：`m96` 14 OK / `m97` 19 OK / `m98` 39 OK / `m99` 29 OK / `m100` 27 OK，合计 **128 OK / 0 FAIL / 1 SKIP**（SKIP 是「库无草稿处置单」这条历史数据相关断言）。
- **收口判定**：`src/api/*.ts` 里 id 的 `number` 声明**归零**；`src/views` 只剩 `BankReconBoard.vue` 的 `months = ref<number>(6)`（业务量，不是 id）。五批合计 700+ 处，全程零后端、零迁移、零运行时语义改动——**这是纯类型治理，风险全在「漏站」和「批量正则误伤数值字段」两处**，前者靠 `vue-tsc` 归零兜住，后者靠每批 `diff` 人工过一遍 `quantity/price/amount` 兜住。
