# 列表筛选与分页同步 URL 设计

> 对应待办「分页与筛选同步」。目标是让列表页的状态可分享、可刷新、可后退，而不是只在内存里活着。

## 1. 现状问题

改造前每个列表页都是「一堆 `ref` + `load()`」：筛选条件和页码只活在组件内存里。

- 刷新页面 → 筛选清空、回到第 1 页，重新筛一次
- 把链接发给同事 → 对方看到的是无条件全量
- 点进详情再后退 → 之前筛好的条件没了
- 每页条数写死 20，看不清全貌时只能一页页翻

## 2. 设计

新增 `src/composables/useListQuery.ts`，把「筛选 + 页码 + 每页条数」收成一份状态，并与 URL query 双向绑定。

```
const { pageNum, pageSize, filters, sizes, syncQuery, watchUrl, changeSize } =
  useListQuery({ filters: { keyword: 'string', status: 'string' } })
```

| 规则 | 说明 |
|------|------|
| 默认值不写 URL | `page=1`、`size=默认 20` 一律省略，地址栏只在有筛选时才变长 |
| 变化即 push | 每次筛选/翻页/换条数 push 一条历史，浏览器「后退」= 退回上一组筛选；URL 与状态一致时不 push（`fingerprint` 排序后比较，避免重复条目） |
| 回填不写回 | 从 URL 回填状态后不再 `push`，否则后退→回填→写回会形成循环 |
| 前进/后退 | `watchUrl(cb)` 监听 `route.query`，与当前状态不一致才回填并回调重新加载 |
| 类型 | `string` / `number` / `boolean` 三种；`boolean` 的 `false` 是有效值（如「只看失败」），不能当空值丢掉 |
| 雪花 ID | `number` 型若匹配 `^-?\d{16,}$` 则原样保留字符串——`Number("2132780654155288577")` 会变成 `…8600`，这是本项目踩过的老坑在 URL 上的复发 |

## 3. 接入范围

| 页面 | 同步字段 |
|------|----------|
| 基础资料（物料/客户/供应商，共用 `BaseList.vue`）| `keyword` |
| 库存台账 | `materialId` / `warehouseId` / `warn`（只看预警） |
| 采购订单 | `keyword` / `status` |
| 销售订单 | `keyword` / `status` |
| 操作日志 | `username` / `module` / `success` / `keyword` / `startTime` / `endTime` |

分页统一改成 `layout="total, sizes, prev, pager, next"`，`page-sizes=[10,20,50,100]`，换条数回到第 1 页。

页面内部尽量保留原有变量名（如库存页的 `materialId` 用 `computed` 包一层读写 `filters`），这样模板和业务逻辑不用跟着改一遍。

## 4. 验收

真实浏览器 21 条断言全绿：

- 默认状态 URL 干净（无 `page` / `size`），每页 20 行
- 采购页筛「已审核」→ URL `?status=APPROVED`，刷新后筛选与结果都还原
- 换每页 50 → URL `?status=APPROVED&size=50`，24 条一次显示完
- 后退：回到「已审核 + 默认条数」→ 再后退回到无筛选；前进再回到已审核
- 直开 `?size=10` 的库存页：8 行；选物料后 `?materialId=…&size=10`，刷新后下拉仍选中该物料（ID 未丢精度）
- 操作日志 `?success=false` 刷新后仍只看失败；物料页 `?keyword=MES-E2E` 命中 1 条
- 无 pageerror / console error

回归验证：CSV 导出 14 条、操作日志页 14 条断言仍全绿（页面重构没有破坏导出与审计查询）。

## 5. 已知取舍

- 每次筛选变化都 push 历史：连续换几个筛选会留下几条历史记录，但换来「后退可回退筛选」这一明确收益。
- 时间范围筛选写成两个字段（`startTime` / `endTime`），而不是一个 `range=a,b`：后端参数本来就是两个，少一层解析。
