# M93 主数据 Excel 导入（统一导入内核 + 物料 / 客户 / 供应商）

> 状态：设计待确认
> 关联：[`report-export-design.md`](report-export-design.md)（M92 导出内核，本设计的模板下载直接复用它）
> 首个迁移版本：`V86`

## 0 结论

补上「导出 → 模板 → 导入」的另一半：一份**导入内核**（读文件 → 表头匹配 → 逐行校验 → 一次事务写入 → 错误清单），三份**主数据 spec**（物料 / 客户 / 供应商）。

四条定调：

1. **不引新依赖**。读 xlsx 用 M92 已引入的 POI，不上 fastexcel-reader（实测数据见 §1.5）。
2. **一次事务，全成功或全失败**，不做部分成功。错一行的结果是「一行都没进」，不是「进了 4999 行」。
3. **校验只有一份**。把三个 controller 里的私有校验方法下沉到 Service，导入与手工新建调同一段代码——不允许导入侧另写一套「稍微宽松一点」的规则。
4. **免费送 dryRun**。校验本来就发生在写库之前，加个 `dryRun=true` 只是「不写」这一步，前端可以「先校验再导入」。

范围：物料、客户、供应商三张主数据。单据导入、导入历史表、字段映射配置一律不做（§9）。

## 1 现状核查

### 1.1 三张主数据的校验现在住在 controller 的私有方法里

| 类 | 校验方法 | 规则 |
|---|---|---|
| `BaseMaterialController` | `validate` | 编码非空、名称非空、`code` 在租户内不重复（`selectCount`） |
| `BaseCustomerController` | `validate` / `validateCreditDays` / `validateSalesman` | 编码、名称非空；账期 0~365；业务员必须是存在的用户（`UserDisplayPort.load`） |
| `BaseSupplierController` | `validate` / `validateCreditDays` | 编码、名称非空；账期 0~365 |

`yichen-erp-base` **没有** `MaterialService` / `CustomerService` / `SupplierService`，controller 直接注入 mapper。导入要复用校验，第一步必须是下沉（D1）。

另外 `BaseCustomerController.updateCredit` 走的是 `@PreAuthorize("hasAnyAuthority('base:customer', 'sales:credit:edit')")`——这是全仓仅有的三张主数据权限注解，其余 CRUD 三个 controller **没有任何 `@PreAuthorize`**（§1.4）。

### 1.2 唯一索引是 `(tenant_id, code) WHERE deleted = FALSE`

`V3__base_data.sql` 三张表各一条部分唯一索引。含义：

- 同租户内 `code` 唯一；**逻辑删除的行不占号**——删掉 `MAT-001` 之后可以重新导入 `MAT-001`。
- 所以「编码是否已存在」必须用默认查询（`deleted = FALSE`）判，与手工新建一致。
- 并发兜底仍靠索引：两个人同时导同一个编码，后提交的会撞 `DuplicateKeyException`——这一层由事务回滚 + 全局异常兜住，不在导入里做「先查后插」的乐观假设（坑 52）。

### 1.3 仓库里没有任何上传端点

`grep -rln MultipartFile` 只命中 `OperLogAspect`，而它第 187 行已经显式跳过 `MultipartFile` 参数（不序列化进操作日志），导入新增端点不会把二进制刷进 `sys_oper_log`。

`application.yml` 里**没有** `spring.servlet.multipart` 配置，即 Spring Boot 默认 `max-file-size=1MB` / `max-request-size=10MB`。导入模板 5000 行约 240KB，1MB 够用，但仍要显式写清（D6），避免将来有人放宽行数上限时踩默认值。

### 1.4 权限缺口

`sys_permission` 里 `base:` 开头只有批次与序列号（`base:batch` / `base:batch:edit` / `base:batch:delete` / `base:serial` / …），**`base:material` / `base:customer` / `base:supplier` 三个码都不存在**。导入是「一次写几千行」的动作，必须有独立权限码，不能沿用「没配注解就是谁都能调」的现状（D14）。

### 1.5 读库实测：POI 读 5000 行够不够

`/tmp/ReadBench.java`（SXSSF 造 5000 行 × 12 列 → `XSSFWorkbook` 全量读 + 按表头名装 Map，`-Xmx512m`；脚本里顺手用了 `DataFormatter`，<b>它只测读库开销，不是选定的取数方式</b>——取数方式见 §1.5.1）：

```
生成 5000 行耗时 2478 ms，文件 239.2 KB
POI 全量读：5001 行 / 60012 单元格，耗时 1189 ms
堆增：读前 43.0 MB → 读后 125.0 MB（含保留 5001 行 Map）
```

结论：**5000 行上限下 POI 完全够**（1.2 秒、堆增量 80MB 里大半是结果集本身）。这是「不引 fastexcel-reader」的直接依据，也是把行数上限定在 5000 的依据。

### 1.5.1 读值不能用 `DataFormatter`（实测）

`/tmp/FormatProbe.java` 造两种单元格：金额列 `#,##0.00`、日期列 `yyyy-mm-dd`、一个手打的文本 `1,234.50`：

| 单元格 | `DataFormatter.formatCellValue` | `NumberToTextConverter.toText(double)` |
|---|---|---|
| `12345.6` + `#,##0.00` | **`12,345.60`**（带千分位逗号） | `12345.6` |
| `12.3456` + `#,##0.00` | **`12.35`**（按格式四舍五入，精度丢了） | `12.3456` |
| 文本 `1,234.50` | `1,234.50` | —（字符串列要自己清洗） |
| `LocalDate` + `yyyy-mm-dd` | `2026-12-26` | —（日期是 NUMERIC，需先判 `DateUtil.isCellDateFormatted`） |

第二行是硬伤：**用户把金额列设成两位小数格式，`DataFormatter` 读回来的就是两位小数**，四位小数的单价直接失真。这是 D3 的实证依据，也是「必须按单元格类型取原始值」而非「取显示文本」的原因。

### 1.6 开放平台的物料增量排序只有 `updated_time` 单列

```java
// OpenApiQueryService.applyTime
if (after != null) {
    w.ge(column, after).orderByAsc(column);   // 只有 updated_time，没有 id
}
```

而 MES 侧 `MaterialSyncService` 是「**固定水位 + offset 翻页**」（`PAGE_SIZE=200`、`MAX_PAGES=50`、水位取「已落库的最大 `erp_updated_time`」，下一轮从该水位重拉）。

单字段排序 + LIMIT/OFFSET 翻页的组合，对**排序键相同的行**不保证稳定：同一行可能在两页各出现一次（重复，MES upsert 幂等，无害），也可能在两个相邻页的边界处被跳过（有害——水位一旦前移到该时间戳，被跳过的行 `updated_time <= 水位`，**永远不再被拉取**）。

现在没出问题是因为主数据一直是「手工一条一条建」，`updated_time` 天然分散。本里程碑要一次插 5000 行、事务内耗时几十毫秒，**大量行会落在同一毫秒**，把「理论风险」变成「大概率事件」。所以导入必须连带把这个排序补成全序（D17）。

### 1.7 前端：三页共用一个 `BaseList.vue`

`Material.vue` / `Customer.vue` / `Supplier.vue` 都是 20~70 行的薄壳，把 `columns` / `formFields` / `emptyForm` 传给 `views/base/BaseList.vue`。`BaseList.vue` 已有「导出 CSV」（纯前端 `utils/csv.ts` 拼串，不是 M92 的后端导出）。导入弹窗加在 `BaseList.vue` 一处即可覆盖三页（D15）。

按钮显隐用既有模式 `useUserStore().hasPermission(code)`（`sales/Return.vue` 等页面已这么写）。

### 1.8 需要翻译的「编码型外键」

| 列 | 文件里填什么 | 落到哪个字段 | 怎么翻 |
|---|---|---|---|
| 物料 · 默认供应商编码 | 供应商**编码** | `base_material.default_supplier_id` | 查 `base_supplier` |
| 客户 · 归属业务员 | 用户**登录名** | `base_customer.salesman_id` | 查 `sys_user.username` |

手工新建时这两列是下拉选 id；导入只能填可读编码。`UserDisplayPort` 现有 `displayNames` / `load` / `searchIds` 三个方法，**没有「按登录名精确批量查 id」**，需要加一个（D10）。

## 2 方案取舍

| 方案 | 取舍 |
|---|---|
| **A. 读用 POI（选）** | 已在依赖（M92 引入）、与写入同栈、测试造数与读取用同一套库；5000 行实测 1.2s。读值分派见 D3，不用 `DataFormatter` |
| B. 读用 fastexcel-reader | 纯 Java 流式读，但会新拖进 `aalto-xml` 传递依赖；收益只在「几万行以上」才体现。**留作触发条件**：行数上限提到 5 万时再换，`ExcelImportReader` 是唯一要改的类 |
| C. 前端 SheetJS 解析成 JSON 再 POST | 5000 行 JSON 约 1.5MB，且校验仍要回后端；前端解析的数值精度（浮点）与后端不一致。否 |
| D. 逐行调现有 `POST /base/materials` | 5000 次 HTTP、5000 次 `selectCount`、无整体事务。否 |
| E. 一次事务 + 全成功或全失败（选） | 与「单据不过账不落库」一致；部分成功会让用户无法判断「到底进了哪些」，重导又全撞唯一索引 |
| F. 顺带做 upsert（编码存在则更新） | 已否决（§9）。导入文件里少一列就会把库里该列刷成空，误伤面太大 |

## 3 决策

| # | 决策 | 理由 |
|---|---|---|
| D1 | **校验下沉 Service**：新增 `MaterialService` / `CustomerService` / `SupplierService`（接口 + impl），controller 只留参数编排；`validate*` 拆成「字段级校验（不查库，返回错误列表）」+「编码唯一性（查库）」两半 | 导入要复用同一套规则；同时把「业务逻辑在 Service」这条包结构规范补回来 |
| D2 | **内核 + spec 分层**：内核 `ImportKernel` 管读文件/表头/行数/错误收集/事务/批量查重；每个主数据一份 `ImportSpec` 只声明「列定义 + 行 → 实体映射 + 编码取值」 | 三份 spec 各约 60 行，不做三份 500 行的复制粘贴 |
| D3 | **读值按单元格类型取原始值，不用 `DataFormatter`**：NUMERIC → `NumberToTextConverter.toText(double)`；STRING → `getStringCellValue()`；BOOLEAN → `TRUE`/`FALSE`；FORMULA → 取 `getCachedFormulaResultType()` 再按上表分派；BLANK → null；ERROR → 该行错误。取到的字符串统一清洗（trim、去全角空格、去千分位逗号、去 `¥`/`￥`、空串→null） | §1.5.1 实测：`#,##0.00` 格式下 `DataFormatter` 把 `12.3456` 读成 **`12.35`**（精度丢失）、把 `12345.6` 读成 `12,345.60`（`BigDecimal` 解析直接抛异常） |
| D4 | **按表头名定位列，不按序号**；缺必需列整份拒绝（列出缺哪几列）；多余列忽略但在结果里回报列名 | 用户会调整列顺序、会保留自己加的辅助列 |
| D5 | **行数上限 5000**（不含表头），超了整份拒绝（10001） | §1.5 实测；也防「一份 20 万行的表把 JVM 打满」 |
| D6 | 文件 ≤ 5MB，只收 `.xlsx`；`spring.servlet.multipart` 显式配 10MB | `.xls`（HSSF）与 CSV 不在 v1；模板由我们自己的导出通道产出，必定是 xlsx |
| D7 | 错误清单最多回 200 条明细 + `totalErrors`，超了标 `errorsTruncated` | 5000 行全错时响应体不能是 30MB |
| D8 | 编码查重**批量预查**：按 500 一批 `code IN (...)`；文件内自身重复也算该行错误 | 逐行 `selectCount` 是 5000 次往返 |
| D9 | 写库**逐条 `insert`**（事务内），不写批量 SQL | 批量 SQL 不触发 `MetaObjectHandler`，`tenant_id`/审计字段/雪花 id 要自己填（坑 37 同源）；5000 条单插在 PG 上约 1~2 秒 |
| D10 | SPI 加 `Map<String, Long> idsByUsernames(Collection<String>)`；供应商编码查询在 base 模块内直接查 | 「默认供应商填编码、业务员填登录名」只做精确匹配，不做模糊猜测 |
| D11 | 枚举列接受**代码值与中文别名**双写法（`NONE`/`不追踪`）；不认识的取值算该行错误并列出可选值 | 用户是从页面抄词进表格的 |
| D12 | 错误码：整份拒绝 `10001`（文件/表头/行数/校验失败），无权限 `10003` | 与全仓一致 |
| D13 | **模板下载复用 `ExcelExporter`**：sheet1「数据」**只有表头**；sheet2「填写说明」= 列名 / 是否必填 / 取值说明 / **示例值** | 不在数据 sheet 放示例行——留着的示例会被用户当数据导进去（还过得了校验，因为编码看起来像真的）。示例放在说明 sheet，不参与解析 |
| D14 | 新增 `base:material:import` / `base:customer:import` / `base:supplier:import` 三个 BUTTON 权限，授 ADMIN；写 `V86`，动态取号（坑 48/56） | 导入是批量写入，必须有独立授权 |
| D15 | 前端在 `BaseList.vue` 加「导入」按钮与弹窗，按钮显隐由 `props.importPerm` 控制（不传则不显示） | 一处改覆盖三页；不影响用同一组件的其它页面 |
| D16 | 返回结构 `ImportResult{ total, created, willCreate, failed, dryRun, errors[], ignoredColumns[], totalErrors, errorsTruncated }` | dryRun 下 `created=0`、`willCreate=N` |
| D17 | **连带修复：`OpenApiQueryService.applyTime` 的增量排序补 `orderByAsc(id)` 二级键** | §1.6：`updated_time` 单列排序 + offset 翻页，同毫秒行跨页会漏；导入 5000 行必然产生大批同毫秒行。全序化后 offset 翻页才确定。这也让 MES 侧现有「固定水位」逻辑真正安全 |

## 4 内核 API

新增包 `yichen-erp-base/src/main/java/com/yichen/base/imports/`：

```java
/** 一列的定义：表头名、是否必填、类型、取值说明（说明会写进模板 sheet2） */
public record ImportColumn(String header, boolean required, Kind kind, String hint) {
    public enum Kind { TEXT, MONEY, INTEGER }
    // text/money/integer 三个静态工厂；hint 会写进模板 sheet2「填写说明」
}

/** 一行解析后的取值：按表头名取值 + 行号（Excel 里的 1 基行号，报错要用） */
public final class ImportRow { int rowNum; Map<String,String> values; String get(String header); }

/** 预取上下文：编码型外键的批量翻译结果，避免逐行查库 */
public interface ImportContext { /* 由 spec 自己定义实现，内核只透传 */ }

/** 一个主数据的导入声明 */
public interface ImportSpec<T> {
    String name();                             // "物料"，用于提示文案
    List<ImportColumn> columns();              // 列定义（顺序即模板列顺序）
    ImportContext prefetch(List<ImportRow> rows);  // 第一趟：批量翻译外键（供应商编码 → id、用户名 → id）
    T map(ImportRow row, ImportContext ctx);   // 第二趟：行 → 实体（外键从 ctx 取，取不到抛 RowError）
    List<String> checkFields(T entity);        // 字段级校验（不查库）；返回错误消息
    String code(T entity);                     // 业务唯一键，用于批量查重
}

/** 内核：一次导入的全流程 */
public final class ImportKernel<T> {
    public ImportResult run(InputStream xlsx, ImportSpec<T> spec, Sink<T> sink, boolean dryRun);
    public interface Sink<T> {
        Set<String> existingCodes(Collection<String> codes);  // 批量查已存在编码（500 一批）
        void insert(T entity);                               // 事务内逐条
    }
}
```

**为什么是两趟**：5000 行如果每行都查一次「默认供应商编码是否存在」「用户名是否存在」，就是上万次 SQL（§D8 同一个理由）。所以内核先读完全部行（≤5000，内存可承受），再 `spec.prefetch(rows)` 一次性把编码型外键批量翻译进 `ctx`，最后才逐行 `map`。

`run` 的固定顺序：

1. 读表头 → 校验必需列（缺则整份拒绝）
2. 读全部数据行（超 5000 整份拒绝）
3. 抽 `code` 列 → `sink.existingCodes()` → 标记「库里已存在」
4. `spec.prefetch(rows)` → ctx
5. 逐行 `map` + `checkFields` + 文件内 `seen` 查重 → 收集错误
6. 有错误 → 抛 10001（带全部错误，上限 200 条）；无错误 → 逐条 `sink.insert`（`dryRun` 时跳过）

其中 `map` 里抛 `RowError(rowNum, header, message)` 表示「这一行这一列不合法」，内核捕获后继续下一行；`checkFields` 返回的消息由内核补上行号。

`ImportResult` 里的 `errors` 是 `record ImportError(int rowNum, String column, String message)`。

三个 spec：`MaterialImportSpec` / `CustomerImportSpec` / `SupplierImportSpec`，各自注入自己需要的 mapper/SPI。

读文件单独一个类，**将来换 fastexcel-reader 只改它**：

```java
public final class ExcelImportReader implements Closeable {
    ExcelImportReader(InputStream in);            // 只接 .xlsx；非 zip 头 / OLE2 头直接拒
    List<String> headers();                       // 第一张 sheet 的表头（已 trim）
    List<ImportRow> rows(int maxRows);            // 逐行读，超上限抛；全空行跳过；values 按表头名索引
}
```

读值分派（D3）就在 `rows()` 里：`NUMERIC` → `NumberToTextConverter.toText`、`STRING` → `getStringCellValue`、`BOOLEAN` → `TRUE`/`FALSE`、`FORMULA` → 按 `getCachedFormulaResultType()` 再分派、`BLANK` → null、`ERROR` → 该行错误，最后统一清洗。日期单元格（`DateUtil.isCellDateFormatted`）v1 直接报「不支持日期列」——三张主数据都没有日期列，等做单据导入时再补。

## 5 三张主数据的列定义与校验

表头文案与页面表头**同词**（坑 178 的推广）：用户从页面抄到表格里不会对不上。

### 5.1 物料（13 列，2 列必填）

| 列 | 必填 | 类型 | 落库字段 | 取值 / 校验 |
|---|---|---|---|---|
| 物料编码 | 是 | TEXT | `code` | 非空；≤64 字符；租户内不重复（含文件内重复） |
| 物料名称 | 是 | TEXT | `name` | 非空；≤128 |
| 分类 | 否 | TEXT | `category` | ≤64 |
| 规格型号 | 否 | TEXT | `spec` | ≤128 |
| 单位 | 否 | TEXT | `unit` | ≤32 |
| 采购价 | 否 | MONEY | `purchasePrice` | ≥0，4 位小数；空 = 0 |
| 销售价 | 否 | MONEY | `salePrice` | ≥0，4 位小数；空 = 0 |
| 安全库存 | 否 | MONEY | `safetyStock` | ≥0；空 = 0（NOT NULL 列，显式兜底） |
| 采购提前期 | 否 | INTEGER | `leadTimeDays` | 0~3650；空 = 0 |
| 保质期 | 否 | INTEGER | `shelfLifeDays` | 0~36500；空 = null（不按效期管控） |
| 追踪方式 | 否 | TEXT | `tracking` | `NONE`/`LOT`/`SERIAL` 或 `不追踪`/`按批次`/`按序列号`；空 = `NONE` |
| 默认供应商编码 | 否 | TEXT | `defaultSupplierId` | 按编码精确匹配 `base_supplier`（未删除）；找不到 = 该行错误 |
| 备注 | 否 | TEXT | `remark` | ≤500 |

`status` 不由文件决定，一律 `ENABLED`（与手工新建一致）。

### 5.2 客户（12 列，2 列必填）

| 列 | 必填 | 类型 | 落库字段 | 取值 / 校验 |
|---|---|---|---|---|
| 客户编码 | 是 | TEXT | `code` | 同物料 |
| 客户名称 | 是 | TEXT | `name` | 同物料 |
| 联系人 | 否 | TEXT | `contact` | ≤64 |
| 电话 | 否 | TEXT | `phone` | ≤32 |
| 邮箱 | 否 | TEXT | `email` | ≤128 |
| 地址 | 否 | TEXT | `address` | ≤256 |
| 信用额度 | 否 | MONEY | `creditLimit` | ≥0；空 = 0（0 = 不控） |
| 账期(天) | 否 | INTEGER | `creditDays` | 0~365；空 = 30 |
| 超额动作 | 否 | TEXT | `creditCheck` | `WARN`/`BLOCK` 或 `提示`/`拒绝`；空 = `BLOCK` |
| 逾期阻断(天) | 否 | INTEGER | `creditOverdueDays` | 0~365；空 = 0 |
| 归属业务员 | 否 | TEXT | `salesmanId` | 按 `sys_user.username` 精确匹配；找不到 = 该行错误 |
| 备注 | 否 | TEXT | `remark` | ≤500 |

### 5.3 供应商（8 列，2 列必填）

| 列 | 必填 | 类型 | 落库字段 | 取值 / 校验 |
|---|---|---|---|---|
| 供应商编码 | 是 | TEXT | `code` | 同物料 |
| 供应商名称 | 是 | TEXT | `name` | 同物料 |
| 联系人 / 电话 / 邮箱 / 地址 | 否 | TEXT | 同名 | 长度同上 |
| 账期(天) | 否 | INTEGER | `creditDays` | 0~365；空 = 30 |
| 备注 | 否 | TEXT | `remark` | ≤500 |

### 5.4 校验分两类，别混为一谈

上面的表里的校验是两类，必须分开看，否则「同一套校验」这句话会被误读：

**① 业务校验——与手工新建完全同一段代码**（D1 下沉到 Service 的那份）：编码/名称非空、租户内编码唯一、账期 0~365、业务员必须存在、超额动作只能是 `WARN`/`BLOCK`、追踪方式只能是 `NONE`/`LOT`/`SERIAL`。

**② 文件合理性检查——只在导入侧**：非负、整数范围、字符串长度不超列宽。这类校验前端控件本来就在兜（`el-input-number :min="0"`、`maxlength`、下拉枚举），HTTP 接口层面没有——所以手工新建走「前端控件 + DDL 截断」，导入走「显式检查并在错误清单里说明」。**v1 不把这些检查搬进 Service**，避免改动既有接口的行为（真有人传 `purchasePrice = -1` 现在也能存进去，那是另一个问题，不在本里程碑）。

### 5.5 与手工新建的差异（必须写清，否则是两套口径）

| 项 | 手工新建 | 导入 |
|---|---|---|
| 默认供应商 / 归属业务员 | 下拉选 id | 填编码 / 登录名，服务端翻译 |
| `status` | 强制 `ENABLED` | 同样强制（文件里写了也不认） |
| 编码重复 | 单条抛 10001 | 该行记错误，整份不写 |
| 错误反馈 | 第一条就抛 | 收集全部（上限 200 条），一次给全 |
| 负价 / 超长字符串 | 前端控件拦（后端不限） | 后端显式拦（§5.4 第 ② 类） |

## 6 端点与权限

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/base/materials/import-template` | `base:material:import` | 下载模板 xlsx（数据 + 填写说明两 sheet） |
| POST | `/api/v1/base/materials/import?dryRun=false` | `base:material:import` | multipart，字段名 `file`；返回 `Result<ImportResult>` |
| GET | `/api/v1/base/customers/import-template` | `base:customer:import` | 同上 |
| POST | `/api/v1/base/customers/import` | `base:customer:import` | 同上 |
| GET | `/api/v1/base/suppliers/import-template` | `base:supplier:import` | 同上 |
| POST | `/api/v1/base/suppliers/import` | `base:supplier:import` | 同上 |

模板文件名：`物料导入模板.xlsx`（走 `ExcelResponse.filename`）。

### 6.1 事务落在哪一层

`ImportKernel` **不管事务**（它只是「读 → 校验 → 交给你写」）。事务在 Service，且因为「dryRun 不能进事务、真实导入必须在事务里」，`@Transactional` 不能挂在一个带 `dryRun` 参数的方法上（注解在方法进入时就生效，条件不起作用）。所以每个 Service 给两个入口：

```java
ImportResult preview(InputStream xlsx);   // 无事务，kernel.run(..., dryRun=true)
@Transactional(rollbackFor = Exception.class)
ImportResult commit(InputStream xlsx);    // 事务，kernel.run(..., dryRun=false)
```

`Sink` 只有一个实现（`existingCodes` 查库、`insert` 写库），**dryRun 与否由 `kernel.run` 的布尔参数决定**——dryRun 时内核照常跑「批量查重 + 逐行校验」（否则「编码已存在」这类错误 dryRun 就报不出来），只是不调 `sink.insert`。两个入口的差别只有事务。

## 7 前端

`views/base/BaseList.vue` 增加：

1. 工具栏「导入」按钮（`v-if="hasPerm(props.importPerm)"`）。
2. `el-dialog` 三步：**① 下载模板（说明文字 + 「下载模板」按钮）→ ② 选择文件（`el-upload` 手动模式，`accept=".xlsx"`，显示文件名与体积）→ ③ 结果（成功 N 行 / 失败 M 行 + 错误表格 行号 · 列 · 原因）**。
3. 两个提交按钮：**「仅校验」（`dryRun=true`）** 与 **「开始导入」（`dryRun=false`）**。
4. 导入成功后关闭弹窗、刷新列表、`ElMessage.success`。
5. 失败时弹窗不关，错误表格用 `el-table` 渲染（`max-height` 300，超过滚动）；`errorsTruncated` 时提示「仅显示前 200 条」。

`api/base.ts` 的 `makeApi` 加两个方法：

```ts
importTemplate: () => downloadExcel(`/v1/base/${resource}/import-template`, {}, `${name}导入模板.xlsx`)
importFile: (file: File, dryRun: boolean) => FormData POST（字段名 file）
```

两个已知前提（已核实）：

- `request.ts` 没有设默认 `Content-Type`，传 `FormData` 时 axios 会自动设 `multipart/form-data; boundary=...`——**不要在调用处手写 `Content-Type`**，手写会丢 boundary。
- 模板下载直接复用 M92 的 `downloadExcel(url, params, fallbackName)`（`utils/download.ts`），它已经处理了 blob 与 `filename*` 解码。

`Supplier.vue` / `Material.vue` / `Customer.vue` 各传 `:import-perm="'base:supplier:import'"` 等一个 prop。

## 8 测试

### 8.1 `ImportKernelTest`（内核，纯 JUnit + POI 造文件，不起 Spring）

| # | 用例 |
|---|---|
| T1 | 正常文件：表头乱序也能按名取到值 |
| T2 | 缺必需列 → 整份拒绝，消息里列出缺的列名 |
| T3 | 多余列被忽略，并在 `ignoredColumns` 回报 |
| T4 | 表头之前的空行被跳过；全空行被跳过 |
| T5 | 数值单元格 `12.3456` → `BigDecimal("12.3456")`（不经 `DataFormatter`） |
| T6 | 文本单元格写成 `1,234.50` / `¥100` → 清洗成 `1234.50` / `100` |
| T7 | 空单元格 → `null`；全角空格 → `null` |
| T8 | 行数超 5000 → 拒绝，消息含上限 |
| T9 | 非 xlsx（随便一个字节流 / `.xls` 头）→ 拒绝 |
| T10 | 单行多个错误全部收集（不是抛第一个就停） |
| T11 | 错误数 > 200 时 `errorsTruncated=true`、`totalErrors` 是真实总数 |
| T12 | `dryRun=true`：`willCreate=N`、`created=0`、`sink.insert` 一次都没被调用 |

### 8.2 `MasterDataImportTest`（三张 spec + 端点契约，`@SpringBootTest` + Testcontainers）

| # | 用例 |
|---|---|
| T13 | 物料：2 行正常导入，落库字段逐一核对（含 `safety_stock` 空值兜底 0、`tracking` 空值兜底 `NONE`） |
| T14 | 物料：中文别名「按批次」→ `LOT` |
| T15 | 物料：默认供应商编码不存在 → 该行错误，整份不写（库里 0 行） |
| T16 | 物料：文件内两行同编码 → **两行都标错并互指行号**，整份不写 |
| T17 | 物料：库里已存在编码 → 该行错误（`existingCodes` 走批量预查） |
| T18 | 客户：账期 400 → 错误；账期空 → 30 |
| T19 | 客户：归属业务员填 admin → 翻译成该用户 id；填不存在 → 错误 |
| T20 | 客户：超额动作填「拒绝」→ `BLOCK`；填 `MAYBE` → 错误且消息列出可选值 |
| T21 | 供应商：正常导入 + 账期空 → 30 |
| T22 | 三张模板下载：200、`Content-Disposition` 文件名正确、POI 读回两个 sheet、表头与 `spec.columns()` 逐字相等、数据 sheet 只有一行表头 |
| T23 | 三个导入端点 + 三个模板端点：反射断言 `@PreAuthorize` 权限码与 `@PostMapping`/`@GetMapping` 路径 |
| T24 | 导入后 `tenant_id` 与 `created_by` 被自动填充（不是 null） |
| T25 | **增量排序全序化**（D17）：造 30 行 `updated_time` 完全相同的物料，调 `OpenApiQueryService.materials(pageNum, 10, null, 同值)` 翻 3 页，断言三页并集 = 30 条、无重复；连续调两次，第二次的记录顺序与第一次逐条相等 |

反向验证（先红后恢复）：

- 把 D3 改回 `DataFormatter`：T6 必红（`1,234.50` 洗不掉逗号 → `BigDecimal` 抛异常），并把用例里的小数改成 4 位（`12.3456`）时 T5 也红（变成 `12.35`）。
- 把事务去掉（逐条 insert 各自提交）：T15/T17 必红（错误行之前的行已经落库，库里不是 0 行）。
- D17 不做「必红」型反向验证：PG 的同键排序在同一份数据上**往往**是稳定的，移除 `orderByAsc(id)` 不保证每次都能观测到重复或缺失。T25 因此定位为**守护用例**（正向断言：30 行同 `updated_time` 分三页取回，不重不漏、两次调用顺序一致），并在用例注释里写明它防的是「排序不确定」而不是「必然出错」。

### 8.3 回归范围

`ImportKernelTest, MasterDataImportTest` + 既有受 D1 重构影响的类：`SerialTest`（若存在）、凡走 `/base/materials|customers|suppliers` 的测试类（`grep` 一遍 `base/materials`）。至少跑：`MasterDataImportTest, ImportKernelTest` + 单据侧对主数据依赖较强的 1~2 类。

## 9 不做

- CSV / `.xls` 导入（v1 只收 xlsx）
- 部分成功与「跳过错误行继续」
- upsert / 覆盖更新模式
- 导入历史表、导入任务表、异步导入
- 字段映射配置、自定义列、列顺序拖拽
- 数据校验通过后的「预览表格」（dryRun 只回计数，不回逐行数据）
- 错误清单下载成 Excel（前端表格够看；200 条上限）
- 单据导入（采购订单 / 销售订单等）
- 批量修改 / 批量删除
- 前端 SheetJS 解析

## 10 局限

1. **文件内同编码的两行都标错**：核心里维护 `seen`（编码 → 首次出现行号），第二次出现时**给两行都追加错误**（第一行「与第 M 行重复」、第 M 行「与第 N 行重复」），用户改任意一行即可。整份仍然一行不写。
2. **编码型外键的翻译是「全表精确匹配」**：供应商编码 / 用户名必须完全一致（大小写敏感，与 DB 唯一索引一致）。不做「张三」「zhangsan」的模糊匹配。
3. **不做 Excel 公式求值**：单元格是公式时，POI 读到的是「缓存值」；如果文件由程序生成且从未被 Excel 打开过，缓存值可能是 `0` 或空。模板由我们生成，不含公式。
4. **不做合并单元格展开**：模板不含合并单元格；用户自己合并后，只有左上角单元格有值，其余为空——表现为「某几行缺编码」。
5. **不做数字精度纠偏**：`12.345600000000001` 这种由 Excel 浮点产生的尾数，按 `NumberToTextConverter` 的字符串原样解析（它是 POI 里最短往返表示，`12.3456` 会原样还原），但 `1234567.8912345` 这类超 4 位小数的值不会被拦，落库时 PG 按 `DECIMAL(18,4)` 四舍五入——不额外报错。
6. **5000 行是一次请求的硬上限**：更多行请拆文件，或等将来的异步导入。
7. **dryRun 与真实导入之间有时间窗**：dryRun 通过后，别人可能插了同编码，真实导入仍会失败（兜底是唯一索引 + 全局异常）。
8. **日期单元格不支持**：v1 三张主数据没有日期列；读到日期格式的单元格直接报该行错误，不猜格式。
9. **D17 只解决「同时间戳翻页」，不解决「同步过程中新增数据」**：MES 同步期间新插入的行如果 `updated_time` 大于本次水位起点，可能本轮拉不到，下一轮补——这是增量同步的固有语义，不是缺陷。

## 11 发布顺序

1. `V86` 迁移：三个 BUTTON 权限 + 授 ADMIN（动态取号，一行一条 `INSERT`，坑 48/56）。
2. `common`：`UserDisplayPort.idsByUsernames` + `UserDisplayPortImpl` 实现（`select username, id from sys_user where username in (...)`）。改 common 后必须 `mvn install -pl yichen-erp-common`。
3. `base` 模块：三个 Service（下沉校验）+ controller 改薄 + `imports` 包（内核 + 三个 spec）+ 六个端点。
4. `openapi` 模块：`OpenApiQueryService.applyTime` 补 `orderByAsc(id)`（D17）。改 openapi 后 `mvn install -pl yichen-erp-openapi`。
5. `application.yml`：`spring.servlet.multipart.max-file-size: 10MB` / `max-request-size: 10MB`。
6. 测试（T1~T25 + 反向验证）。
7. 前端：`api/base.ts` 两个方法、`BaseList.vue` 弹窗、三个页面传 `importPerm`。
8. 真机验收（真实 xlsx 上传 + 查库 + 错误场景 + MES 同步一次）。
9. 浏览器回归 `e2e/m93-master-import.mjs`。
10. 文档同步（本文件补 §12 实测、progress-log、AGENTS 新坑）→ 提交推送 → 查 CI。

## 12 真机验收（2026-12-26 实测）

后端 `mvn -o -q -DskipTests clean package -pl yichen-erp-admin` 重打 → 重启 18080，`V86` 于 13:08:34 执行成功（`Migrating schema "public" to version "86 - master data import"`）。

**模板下载**：三端点全 200，物料 5,604 B / 客户 5,585 B / 供应商 5,279 B，各 10 个 zip entry（2 个 sheet）。响应头同时给 `filename="=?UTF-8?Q?...?="` 与 `filename*=UTF-8''%E7%89%A9%E6%96%99...xlsx`，浏览器取后者（坑 177）。

**逐行校验**：好文件（5 行）`?dryRun=true` → `total 5 / willCreate 5 / failed 0 / dryRun true`；坏文件（4 行）→ `failed 4`，四条错误正是：
```
第 3 行「物料编码」：与第 2 行编码重复
第 2 行「物料编码」：与第 3 行编码重复
第 4 行（整行）：物料名称不能为空
第 5 行（整行）：采购价不能为负数
```
（文件内重复的两行**都报**，各自指出对方行号。）

**文件级错误**：只给「物料编码/分类」两列 → `10001 缺少必需列：物料名称。请下载「物料导入模板」按表头填写（当前文件表头：物料编码、分类）`。

**真导入 + 逐列核对**：`created 5 / failed 0`，`select * from base_material where code='E2E-IMP-001'` 与 Excel 逐列一致——`purchase_price 2.2500`（Excel 2.25）、`sale_price 3.5000`、`safety_stock 100.0000`、`lead_time_days 7`、`shelf_life_days NULL`（留空即不控效期）、`tracking LOT`（Excel 写「按批次」→ 中文别名翻译生效）、`status ENABLED`、`tenant_id 1`、`remark` 一致。

**权限**：无 token → 401；临时 `delete from sys_role_permission where role_id=1 and permission_id=202` 后重新登录 → `10003 无权限访问`；插回后同一 token 复验 `willCreate 5`。（`sys_role_permission.id` 非空、必须自己取号，首版裸 `insert(role_id, permission_id)` 报 not-null 违反。）

**重复导入**：同一文件连导两次 → 第二次 5 行全报「已存在」。逻辑删除后再导同编码可成功（唯一索引带 `WHERE deleted = FALSE`）。

**MES 跨仓回归**：M93 唯一影响 MES 的点是 D17（开放平台增量排序），MES 侧 `MaterialSyncTest`（本地 HTTP 桩模拟 ERP，8 例）全绿。MES 代码零改动。

**浏览器回归** `e2e/m93-master-import.mjs`：**34 OK / 0 FAIL / 0 页面错误**，7 张截图（`m93-01..07-*.png`）。覆盖按钮渲染 → 模板下载（文件名 + 体积）→ 4 行行级错误逐条 → 缺列文件级错误 → dryRun 通过 → 真导入 5 行 → 列表搜到 5 行 → 二次导入报重复 → 供应商真导入 2 行 → 客户页按钮/弹窗 → 收尾清理。脚本自带「开跑前清理残留 + 收尾删 7 行」，连跑两遍均 34/0（第二遍开跑前清 0 行）。

## 13 实施偏差（与 §3~§6 不一致之处，以本节为准）

| # | 设计原稿 | 实际实现 | 原因 |
|---|----------|----------|------|
| 1 | D1 写「`MasterDataImporter` 接口 + 三实现」 | 单类 `MasterDataImportService` + `enum Kind` 分派 | 与 base 模块既有范式（Service 直连 mapper）一致，接口层没有第二个实现者 |
| 2 | §6.1 每个 Service 各加 `preview`/`commit` | 收成一个 `MasterDataImportService.preview()` / `@Transactional commit()` | 事务归属只有一处，散在三个 Service 里反而重复 |
| 3 | `Sink<T>` 独立接口 | 并入 `ImportSpec<T>` 的 `insert(entity)` / `existingCodes(codes)` | 一个 spec 就一个落库方式，多一层接口是空壳 |
| 4 | §10 局限 8「读日期单元格报错」 | 改为按 ISO 日期文本取值 | 三张主数据无日期列，报错反而挡住「用户把日期列当文本填」；行为变化影响为零 |
| 5 | 行级错误也抛 10001 | HTTP 200 + `failed > 0`，明细走 `Result.data` | 抛异常只剩一句 message，看不到行号/列（详见 AGENTS 坑 184） |
| 6 | 每行报全部错误 | 每行只报**第一个**解析类错误（类型/枚举），必填与范围由 `checkFields` 一次报全 | 解析不出数字就没法继续校验该行其余数值列，混报会产生误导性的连带错误 |

**实测支撑数据**（本轮真机 + 单测）：POI 读 5000 行 1189 ms / 堆 +82 MB；`DataFormatter` 在 `#,##0.00` 下把 `12.3456` 读成 `12.35`、`12345.6` 读成 `12,345.60`（`BigDecimal` 直接抛异常）——所以按单元格类型取原始值，不用 `DataFormatter`。

