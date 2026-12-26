# M94 客户档案批量变更（归属业务员 / 账期 / 信用额度 / 超额动作 / 逾期阈值）

> 状态：设计待确认
> 关联：`docs/credit-limit-design.md`（M47）、`docs/arap-salesman-aging-design.md`（M84）、`docs/master-data-import-design.md`（M93）、`AGENTS.md` 坑 37 / 48 / 56 / 65

## 0 结论

给客户档案加「选中多行 → 批量改一个字段」的能力，对标 SAP 的 MASS/MM17、金蝶的批量修改、用友的批量变更，但**只做中小企业真正会用的那 5 个字段**：

| 字段 | 为什么值得批量改 |
|---|---|
| 归属业务员 `salesmanId` | 业务员离职/调岗，客户要整批转交（最高频） |
| 账期 `creditDays` | 账期政策调整（如全体客户从 30 天改 45 天） |
| 信用额度 `creditLimit` | 年度额度统一重设 |
| 超额动作 `creditCheck` | 风控口径切换（先全面改成「仅提醒」观察一段，再改回「拒绝」） |
| 逾期阻断阈值 `creditOverdueDays` | 同上，风控松紧整体调整 |

一次请求**只改一个字段**，全成或全败，值没变的行不写库。不做：Excel 驱动的批量更新、多字段一次性提交、物料/供应商批量变更、客户停用。

## 1 现状核查（都已核到代码/真机，不是推测）

### 1.1 客户已有两条写路径，但都是单条

- `PUT /api/v1/base/customers/{id}`：整对象更新（`CustomerService.update`），`code` 被强制置 null 不可改，校验账期 + 业务员。
- `PUT /api/v1/base/customers/{id}/credit`：只改「额度 / 超额动作 / 逾期阈值」三列（M47），走 `LambdaUpdateWrapper` 显式 set 并**手动补 `updatedTime`**（坑 37）。

N 个客户改业务员，现在只能 N 次打开弹窗。

### 1.2 客户 `status` 在销售侧**没有任何校验**（实测 grep）

`grep 'ENABLED' yichen-erp-sales` 命中的全是**仓库**状态（`SalesDeliveryService:142`、`SalesReturnService:219`、`PurchaseReceiveService:141`、`PurchaseReturnService:209`），客户状态一处都没有。也就是说客户停用只是一个标记，停用后照样能下单、能出库、能生成应收。

**结论：M94 不做「批量停用客户」。** 做了会给用户「这客户不能下单了」的错觉，是语义陷阱。真正的「客户禁用」要同时改销售下单校验与应收生成，是另一个里程碑。

### 1.3 审计字段：`updateFill` 只填 `updatedTime`，全库 `updated_by` 一直是 null

`MybatisPlusConfig.metaObjectHandler().updateFill` 只有 `strictInsertFill(metaObject, "updatedTime", ...)`。所以：

- 批量更新必须**显式 set `updated_time`**（`update(entity, wrapper)` 不触发填充，坑 37）；
- `updated_by` 不填，与全库现状一致，本里程碑不改这个口径（改了等于给所有表补一套「当前登录人」的注入，超出范围）。

### 1.4 权限：客户五个端点里只有一个真的受控，而它引用的权限码**在库里不存在**

`BaseCustomerController` 实测注解情况：

| 端点 | 注解 |
|---|---|
| `GET /`、`POST /`、`PUT /{id}`、`DELETE /{id}` | **无** `@PreAuthorize`（登录即可） |
| `PUT /{id}/credit` | `hasAnyAuthority('base:customer','sales:credit:edit')` |
| `GET /import-template`、`POST /import` | `hasAuthority('base:customer:import')` |

真机 `sys_permission` 里 `base:%` 只有：`base:batch`、`base:batch:delete`、`base:batch:edit`、`base:customer:import`、`base:material:import`、`base:serial`、`base:serial:delete`、`base:serial:edit`、`base:supplier:import`。**没有 `base:customer`** —— 所以 credit 端点实际只靠 `sales:credit:edit` 放行。

而且 ADMIN **没有通配**：`SysPermissionServiceImpl.getUserPermissionCodes` 严格按 `sys_role_permission` 取码返回，`JwtAuthenticationFilter` 原样塞进 `GrantedAuthority`。所以权限码必须显式授权给 ADMIN。

两个结论：

1. **批量变更必须单独加权限码**（一次改 200 条与改 1 条风险不是一个量级），并且**必须授 ADMIN**，否则连管理员都用不了。
2. **新踩坑**：`hasAnyAuthority` 里写一个库里不存在的权限码会静默降级为「只剩另一条有效」，看着像注解没生效——将来排查「为什么这个端点对某些角色不设防」先查 code 是否真的存在。单条 create/update/delete 缺权限码是既有缺口，不在本里程碑修。

### 1.5 前端 `BaseList.vue` 没有多选

表格是 `el-table :data` + 按 `props.columns` 渲染列，**没有 `type="selection"` 列、也没有 `row-key`**。工具栏顺序：搜索框、搜索、导出 CSV、Excel 导入、新建。

三张主数据共用这个组件，所以多选能力必须**按 props 开启**（与 M93 的 `importPerm` 同一个套路），不能无条件加——物料/供应商页多出一列勾选框是没有意义的。

### 1.6 真机数据量

`base_customer` 未删 4 条，其中 1 条有 `salesman_id`。验收要先造数据（正好用 M93 的客户导入造 10 条，一举两得）。

## 2 方案取舍

### A 交互形态

| 方案 | 结论 |
|---|---|
| 选中行 → 弹窗选字段 + 填值 → 提交 | **采用**。与 SAP MASS 的「选对象→选字段→给值」一致，用户零学习成本 |
| 先选字段再筛客户 | 否。筛选条件组合爆炸，且用户通常已经在列表里筛好了 |
| Excel 导出→改→导入（upsert） | 否。M93 已明确否决 upsert，部分成功与审计都很难讲清 |
| 每行一个小编辑框（行内编辑） | 否。N 行 N 次提交，且与现有弹窗式编辑风格冲突 |

### B 一次改几个字段

| 方案 | 结论 |
|---|---|
| 单字段（`field` + `value`） | **采用**。UI 一步、审计一行、校验路径唯一 |
| 多字段（每个字段带「是否修改」开关） | 否 v1。组合校验与前端状态复杂度陡增；实际批量维护 90% 是「这批客户都转给张三」这种单字段操作 |
| 全字段覆盖（用一份模板覆盖选中行） | 否。等于「批量删了重建」，会清掉没填的字段 |

### C 服务端怎么落库

| 方案 | 结论 |
|---|---|
| 逐条 `selectById` + `updateById` | 否。200 条 = 400 次往返；且 `updateById` 遇到乐观锁版本变化会静默 0 行 |
| 一条 `UPDATE ... WHERE id IN (...)` | **采用**。先查一次现有值算 `unchanged`，再一条 update 写真正需要改的行 |
| 走事件/异步 | 否。200 行就是一条同步 SQL，异步只会让「改成功了没」变模糊 |

### D 「值没变」的行要不要写

**不写。** 这是本设计最容易被忽略、但影响最大的决策：

- 写下去会刷新 `updated_time` → 开放平台增量同步（`OpenApiQueryService` 按 `updated_time` 拉）会把 200 条全部重拉一遍，MES 白做一轮同步；
- 用户看到「已更新 200 个」，实际只有 3 个真变了，后面查变更时间会被误导。

所以返回值必须是三段：`requested`（选中数）/ `updated`（真改数）/ `unchanged`（值本来就一样）。全部 unchanged 时**一条 SQL 都不执行**。

## 3 决策

| # | 决策 | 理由 |
|---|---|---|
| D1 | 只做客户，不做物料/供应商 | 业务员/额度/账期是客户独有诉求；物料批量改分类、供应商批量改账期都没有真实高频场景，避免「为了对称而对称」 |
| D2 | 一次只改一个字段 | 见 §2B |
| D3 | 白名单 5 字段：`salesmanId` / `creditDays` / `creditLimit` / `creditCheck` / `creditOverdueDays` | 见 §0 表 |
| D4 | **不做 `status`** | 见 §1.2：客户状态下游不校验，批量停用会误导 |
| D5 | 不可批量改 `code` / `name` / `contact` / `phone` / `email` / `address` | 这些是逐条不同的数据，设成同一个值是误操作；真要改只能一条条改（或将来做字段映射导入） |
| D6 | `salesmanId` **不允许清空** | 与 `CustomerService.validateSalesman` 现有语义一致（`null` = 不改）；清空会出现「客户无归属、账还挂在人头上」（M84 §11 偏差） |
| D7 | `value` 一律用**字符串**传，服务端按 `field` 解析 | 雪花 id 19 位超 JS 安全整数（M84 教训），前端按 number 传会变成 ...300 指向不存在的用户 |
| D8 | 全成或全败（失败时一行都不改） | 与 M93 导入同一语义；部分成功会让「到底改了哪些」说不清。**实现上是「先全量校验、再过一条 SQL 写」，不靠 `@Transactional`**——整个写库动作只有一条 `UPDATE`，PG 单语句本身原子 |
| D9 | 选中 id 里有不存在/已删的客户 → 整单失败 10004，并点名是哪些 | 静默跳过会让用户以为改成功了。检查在写库之前，所以天然不会写一半 |
| D10 | 值已等于目标的行不写 | 见 §2D。比较口径见 §4.2（`BigDecimal` 用 `compareTo`，否则 `1000.0000` 与 `1000` 永远算「变了」） |
| D11 | 一次上限 200 行 | 200 条单 SQL 更新在毫秒级；再多请分页选，或把「全体客户」这种需求做成规则（将来） |
| D12 | `version` 不递增 | 走 `LambdaUpdateWrapper` 不做乐观锁，与 M47 的 `updateCredit` 一致；主数据并发冲突概率极低，且 `version` 只被 `updateById` 检查 |
| D13 | 权限码 `base:customer:batch-update` | 见 §1.4 |
| D14 | 审计靠现有 `OperLogAspect` 自动落 `sys_oper_log` | 切面拦 POST，params 里有 `ids` + `field` + `value`，已经足够回答「谁在什么时候把这批客户改成了什么」。不建变更明细表（成本高、与 oper-log 设计「不做 before/after diff」一致） |
| D15 | 前端能力按 props 开启（`batchFields`） | 三页共用 `BaseList.vue`，见 §1.5 |
| D16 | 复用 `CustomerService` 的既有校验，抽 `applyField` | 不能为批量另写一套规则，否则单条改不了的值批量能改（M93 的教训：校验必须一处） |

## 4 服务 API

新增 `CustomerBatchUpdateService`（`com.yichen.base.service`）：

```java
/** 批量变更请求（field 白名单见 CustomerBatchField） */
public record BatchUpdateCommand(List<Long> ids, String field, String value) {}

/** 结果：三段计数 + 一次都没有执行 SQL 时为 allNoop */
public record BatchUpdateResult(int requested, int updated, int unchanged) {}
```

核心流程 `execute(BatchUpdateCommand)`：

1. `ids` 去重、去 null；空 → `10001 请先选择客户`；`size > 200` → `10001 一次最多变更 200 个客户`。
2. `field` 不在白名单 → `10001 不支持批量修改「xxx」`。
3. 按 `field` 解析并校验 `value`（§5）；解析失败直接抛，不查库。
4. `selectList(lambdaQuery().in(BaseCustomer::getId, ids))` —— **查全字段实体**，不写动态列名：`select("id", column)` 那种字符串列写法在 MP 3.5.5 上要绕 `QueryWrapper` 无泛型重载（坑 182），而 200 行实体开销可以忽略，还能直接用 getter 比较现值。
5. 查到的行数 < 请求行数 → `10004`，消息里列出最多 5 个缺失 id（逻辑删除过滤由 `@TableLogic` 负责，已删的 id 也算缺失）。
6. 逐行用 §4.2 的口径比较现值与目标值：相同 → `unchanged++`；不同 → 收进待改 id 列表。
7. 待改列表为空 → 直接返回 `(requested, 0, unchanged)`，**不执行 update**。
8. 一条 update：`LambdaUpdateWrapper.in(id 待改).set(<按 field 写死的 5 个 case 之一>, value).set(BaseCustomer::getUpdatedTime, now())`。**不做反射列名**——5 个 case 各写一行，编译期就能发现列写错。
9. 返回 `(requested, updated, unchanged)`。

### 4.2 比较口径（决定 `unchanged` 会不会误判）

| 字段 | 比较方式 | 不这么写会怎样 |
|---|---|---|
| `salesmanId` / `creditDays` / `creditOverdueDays` | `Objects.equals` | — |
| `creditLimit` | `BigDecimal.compareTo(...) == 0` | 库里 `1000.0000`、传 `"1000"` → `equals` 为 false，每次都算「变了」，D10 形同虚设 |
| `creditCheck` | 先 `toUpperCase()` 再 `equals` | 传 `warn` 与库里 `WARN` 不等，会多写一次 |

目标值在解析阶段就归一化成库里存的形态（`creditLimit` 一律 `setScale(4)`，`creditCheck` 一律大写），比较与写入用同一个对象。

`CustomerService` 需要加一个 `applyField(BaseCustomer probe, String field, Object value)`？不必——校验逻辑直接放 `CustomerBatchUpdateService.parse` 里复用 `CustomerService` 的 `validateSalesman` / `validateCreditDays` 等 public 方法即可，**不给 `CustomerService` 加批量专用的方法**（坑：一个 Service 同时管单条与批量，读起来会乱）。

## 5 字段白名单与校验

| field | 目标列 | 类型 | 校验 | 生效范围（必须写进 UI 提示） |
|---|---|---|---|---|
| `salesmanId` | `salesman_id` | Long（字符串解析） | 用户必须存在（`validateSalesman`）；`null`/空串 → 拒绝（D6） | 只是新单的默认带出值，不动任何已生成的应收 |
| `creditDays` | `credit_days` | Integer | 0~365（`validateCreditDays`） | 新生成的应收 `due_date` 按新账期算，已有应收不变 |
| `creditLimit` | `credit_limit` | BigDecimal | ≥ 0，最多 4 位小数 | 立即影响下单/出库的额度校验（`SalesCreditService`） |
| `creditCheck` | `credit_check` | String | `WARN` / `BLOCK` | 立即影响额度用超时的动作 |
| `creditOverdueDays` | `credit_overdue_days` | Integer | 0~365 | 立即影响逾期阻断 |

`creditLimit` 的 4 位小数：直接 `new BigDecimal(value)`，`setScale(4, RoundingMode.UNNECESSARY)` 抛 `ArithmeticException` → 转 `10001 信用额度最多 4 位小数`；通过后**就用这个 setScale(4) 的对象去比较和写入**（§4.2）。

`creditCheck` 统一 `toUpperCase()` 后校验与写入；不接受的取值报 `10001 超额动作只能是 WARN 或 BLOCK`。

**`value` 为空一律拒绝（5 个字段全部），在解析阶段抛 `10001 请填新的「xxx」`。** 这一条必须写在解析层：`validateCreditDays(null)` 与 `validateSalesman(null)` 在单条更新语义里是合法的「不改」，放到批量场景会静默通过并写库成「什么都没变」，用户只看到 `updated=0`，说不清是取值问题还是校验问题。

## 6 端点与权限

```
POST /api/v1/base/customers/batch-update     base:customer:batch-update
body: {"ids":[1,2,3],"field":"salesmanId","value":"2128696275250446337"}
resp: {"requested":3,"updated":2,"unchanged":1}
```

- 用 POST 而不是 PATCH：ERP 全局只有 GET/POST/PUT/DELETE 四种，且 `OperLogAspect` 记录的写操作集合就是这四个。
- 不用 `PUT /batch`：`PUT` 在语义上是「整对象替换」，容易让人以为要传完整对象。

## 7 前端

`BaseList.vue` 增 props：

```ts
/** 批量变更支持的字段；不传则没有多选列与「批量变更」按钮（M94） */
batchFields?: BatchField[]
/** 批量变更的权限码 */
batchPerm?: string

interface BatchField {
  value: string           // salesmanId / creditDays / ...
  label: string           // 归属业务员 / 账期(天) / ...
  type: 'select' | 'number' | 'money' | 'enum'
  options?: { value: string; label: string }[]   // select/enum 用
  hint?: string           // 生效范围提示
}
```

行为：

1. `batchFields` 存在且有权限 → 表格首列 `type="selection"` + `row-key="id"` + 工具栏「批量变更（已选 N）」按钮（未选时 `disabled`）。按钮插在 `margin-left: auto` 的「导出 CSV」**之前**，右侧仍是「导出 CSV / Excel 导入 / 新建」，不要插到 auto 之后把导出挤到中间。
2. 弹窗：字段下拉（来自 `batchFields`）→ 按 `type` 渲染控件 → 「生效范围」灰字提示 → 底部「取消 / 确定变更」。
3. 提交结果：`ElMessage.success('已更新 2 个，1 个值未变')`。**选中 ≥ 20 行时先弹一次 `ElMessageBox.confirm`**（防手滑）；< 20 行不弹——改的是主数据属性、随时可改回，且「已选 N」本身已经是显式约束。
4. 成功后清空选中并 `load()` 刷新。
5. `Customer.vue` 传 `batchFields`（5 项）+ `batchPerm="base:customer:batch-update"`，业务员选项复用页面已有的 `salesmanOptions`（雪花 id 走字符串，见 D7）。

`api/base.ts` 的 `makeApi` 加 `batchUpdate`（只有客户页用，但放在工厂里与其它方法同构），或单独导出 `customerBatchUpdate`。**选后者**：批量变更只有客户有，放工厂里会让物料/供应商也带一个永远用不到的方法。

## 8 测试

`CustomerBatchUpdateTest`（`@SpringBootTest` + Testcontainers，真库）：

| # | 用例 | 断言 |
|---|---|---|
| T1 | 3 个客户批量改业务员 | `updated=3`，查库 `salesman_id` 全等于目标值 |
| T2 | 批量改账期 0 / 365 | 都成功；`366` → `10001` |
| T3 | 批量改额度 | 正常值成功；`-1` → `10001`；`1.23456` → `10001`（>4 位小数） |
| T4 | `creditCheck` 传 `ALLOW` | `10001` |
| T5 | 逾期阈值 `366` | `10001` |
| T6 | ids 里混一个不存在的 id | `10004`，且**其余行一个字都没改**（`updated_time` 不变） |
| T7 | 全部行的值已等于目标 | `updated=0`、`unchanged=N`、`updated_time` **不变**（核心用例） |
| T8 | 部分相等 | `updated` 只算真改的；`updated_time` 只有被改的行变化 |
| T8b | 库值 `1000.0000` vs 目标 `1000` | 视为同值 → `updated=0`、`unchanged=1`、`updated_time` 不变 |
| T9 | 201 个 id | `10001` |
| T10 | 空 ids / 空 field / 未知 field | `10001` |
| T11 | 业务员不存在 | `10001 指定的业务员不存在` |
| T12 | 他租户的客户 id 混入 | 视为不存在 → `10004`（租户拦截器） |
| T13 | `sys_oper_log` | 落 1 条，`module=base`（`moduleOf` 取 URI 第二段），params 含 `field` 与 `value` |
| T14 | 只给无关权限（不给 `base:customer:batch-update`） | `10003`（手工塞 `SecurityContextHolder` 认证，不依赖 MockMvc） |

**实际落地 15 例**（上表 13 条 + T8b + T14），首轮 2 红且两条都是测试自身写错：① `creditOverdueDaysValidation` 起始造数与目标同为 0，被 `unchanged` 吞掉，改为起始 7；② `operLogRecorded` 用 `customerMapper.selectById` 断言，MockMvc 走完 Filter 链后测试线程 `TenantContext` 被改写，改走 `jdbc.queryForObject`。修后 15/15 全绿（43s）。

**反向验证（已实测，下表是跑出来的结果而不是设计意图）**：

| 反向改动 | 实测结果 | 结论 |
|---|---|---|
| 去掉「值相同跳过」（`if (false && sameValue(...))`） | T7 红（expected 0 but was 3）、T8 红（expected 1 but was 2） | ✓ 有效 |
| 缺失 id 改为静默过滤（`if (false && ...)`） | T6 + T12 双 error（期望抛异常没抛） | ✓ 有效 |
| `MAX_ROWS` 200 → 2000 | T9 红（expected 10001 but was 10004） | ✓ 有效 |
| `creditLimit` 改 `Objects.equals` | **T8b 仍绿** | ✗ **不成立** |

第 4 条不成立的原因：`parse()` 已把额度 `setScale(4, UNNECESSARY)` 归一化，库里 `DECIMAL(18,4)` 读出来 scale 也是 4，两者 `equals` 与 `compareTo` 在当前实现下等价。**保留 `compareTo` 是语义正确 + 防御性（不依赖上游归一化恰好是 4 位），不是本版必需**——T8b 的 `@DisplayName` 已按此改写，避免后人误以为它守着一个会红的边界。

回归：`MasterDataImportTest`（客户导入，14 例）+ `CreditLimitTest`（M47，15 例）+ `SalesmanAgingTest`（M84，18 例）+ `PaymentTermTest`（9 例）。**这里踩到一个 M93 遗留缺陷**：`MasterDataImportTest` 与 `CustomerBatchUpdateTest` 同跑时 M93 有 1 failure + 5 error，根因全是 `null value in column "tenant_id"`——M93 测试类从不设 `TenantContext`，单独跑靠同 JVM 别的类残留的 ThreadLocal 工作。已给 `MasterDataImportTest` 补 `@BeforeEach/@AfterEach` 设置与清理租户，修后两类同跑 29 例全绿。

**浏览器回归 `e2e/m94-customer-batch-update.mjs`（22 项断言，实测 22 OK / 0 FAIL）**：

- 客户页有「批量变更」按钮 + 表头多选列；未选中时按钮禁用；勾 2 行后文案变「批量变更（已选 2）」；
- 勾 2 行改账期 45 → 提示「已更新 2 个，0 个值未变」，列表该列变 45；
- 同值再提交 → 「已更新 0 个，2 个值未变」；
- 账期 366 → `10001 账期天数必须在 0~365 之间`，弹窗不关，列表仍 45；
- 物料页**没有**「批量变更」按钮，也**没有**多选列；
- 收尾清理 3 条验收客户，按前缀复查为 0。

**这个脚本抓到了两个真实前端缺陷（后端都是对的）**：

1. `api/base.ts` 的 `customerApi = makeApi(...)` **没有挂 `batchUpdate`**，而 `BaseList` 的 `canBatch` 要求 `!!props.api.batchUpdate` → 客户页根本不渲染多选列与按钮，页面看上去「功能没做」。修法：`customerApi` 改为 `{ ...makeApi('customers','客户'), batchUpdate: customerBatchUpdate }`。
2. `BaseList.submitBatch` 写的是 `map(r => Number(r.id))` → 雪花 19 位超 JS 安全整数，`Number("2136702203731202017")` = `2136702203731202000`，后端报 `10004 客户不存在或已删除`。**后端把 Long 序列化成字符串下发正是为了防这个，前端又用 `Number()` 把精度丢回去了**。修法：`map(r => String(r.id))`，`batchUpdate` 与 `customerBatchUpdate` 的 `ids` 类型都改成 `string[]`。

第 2 条正是「浏览器回归不可省」的证据：真机 curl 手工拼精确 id 全过，只有真实浏览器点选才暴露。

## 9 不做

1. **批量停用/启用客户**（D4，下游不校验会误导）。
2. 多字段一次性提交（D2）。
3. 物料/供应商批量变更（D1）。
4. 批量删除客户（删除已有单条入口，且客户被单据引用时删了会留脏数据）。
5. 变更前后值快照表（D14；`sys_oper_log` 只记请求参数）。
6. Excel 驱动的批量更新 / upsert（M93 已否决）。
7. 「全体客户」条件批量（按筛选条件而不是选中 id 批量改）——风险太高，误操作影响面不可控。
8. 按比例调整额度（如「全体 +10%」）——需要定义四舍五入与下限，v1 只做绝对值。
9. 给 `updated_by` 补当前登录人（§1.3，全库口径问题，另开）。
10. 给单条 create/update/delete 补权限码（§1.4，既有缺口，另开）。

## 10 局限

1. **不进 `sys_oper_log` 的明细**：能看到「谁提交了 ids+field+value」，但看不到「每个客户改之前是什么」。要追单个客户的历史，只能靠 `updated_time` + 业务单据反推。
2. **`version` 不变**：并发下两个管理员同时批量改同一批客户，后提交的会覆盖先提交的（无冲突检测）。影响面是主数据属性，可接受；真要防，得引入「读到的 version 集合」比对。
3. **200 行上限是硬编码**，不配置化（中小企业没有「一次改 500 个客户」的正当场景，多了就是选错了）。
4. **DTO 没有字段级错误位置**：一次只有一个字段，报错天然只有一条，不需要 `field` 回显。
5. **不在批量里做侧效应**：改账期不会重算已有应收的 `due_date`（那属于「应收重排」，风险高且用户没要求）。

## 11 发布顺序

1. `V87__customer_batch_update.sql`：`base:customer:batch-update` 权限（动态取号 + 一行一条 `INSERT` + `NOT EXISTS` 授 ADMIN，坑 48/56）。
2. `base` 模块：`CustomerBatchField`（白名单与解析）+ `CustomerBatchUpdateService` + controller 一个端点。
3. 测试 `CustomerBatchUpdateTest` 15 例 + 三处有效反向验证（第 4 处实测不成立，见 §8）。
4. 前端：`api/base.ts` 加 `customerBatchUpdate`、`BaseList.vue` 加多选与弹窗、`Customer.vue` 传 `batchFields`/`batchPerm`。
5. `mvn install -pl yichen-erp-base` → `clean package -pl yichen-erp-admin`（坑 176）→ 重启 18080。
6. 真机验收（用 M93 的客户导入造 10 条 → 批量改 → 逐列核对 → 清理）。
7. `e2e/m94-customer-batch-update.mjs` 浏览器回归 + 截图。
8. 文档（progress-log、AGENTS 新坑）→ 提交推送 → 查 CI。

## 12 真机验收（已执行，逐条实测）

验收版本：`mvn -o -q -DskipTests clean package -pl yichen-erp-admin`（86M jar）→ 重启 18080，`Started YichenErpApplication in 17.776 seconds`。

| 验收项 | 实测结果 |
|---|---|
| V87 落库 | `Migrating schema "public" to version "87 - customer batch update"`；`sys_permission` 新增 `id=205 / code=base:customer:batch-update / name=客户批量变更`，已授 `role_id=1` |
| M93 导入造数（顺带回归 M93） | `total 10 / created 10`（`E2E-M94-01..10`） |
| 批量改业务员（admin id `2128696174616510466`） | `requested 10 / updated 10 / unchanged 0`；库里 `salesman_id` 10 条全同 |
| 同值再提交 | `requested 10 / updated 0 / unchanged 10`；10 条 `updated_time` 全是 `2026-12-26 13:51:12.873817`（同一时刻 = 第二次确实没写库） |
| 批量改账期 45 | `updated 10` |
| 账期 366 | `10001 账期天数必须在 0~365 之间`，库里仍 45 |
| 额度 -1 | `10001 信用额度不能为负数` |
| `field=status` | `10001 不支持批量修改「status」` |
| 混入不存在 id | `10004 客户不存在或已删除：999999999999`，库里其余行仍 45 |
| 摘权限后调用 | `10003 无权限访问`：只删 admin 的 `sys_role_permission`（`role_id=1, permission_id=205`）这一条 + 重新登录换 token |
| 插回权限后复验 | `updated 1`（`COALESCE(MAX(id),0)+1` 取号插入，`sys_role_permission.id` 非空） |
| `sys_oper_log` | 三条留痕：`base\|CREATE\|admin\|t\|0\|{"ids":[...],"field":"creditOverdueDays","value":"15"}`，两条失败（10004 / 10001）也在 |
| 验收数据清理 | `UPDATE base_customer SET deleted=true WHERE code LIKE 'E2E-M94-%'` → 10 行；复核 `deleted=false` 为 0 |
