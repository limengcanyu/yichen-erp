# 组织架构（sys:org）设计

## 1. 背景

`sys_org` 表在 V1 已随初始化脚本落库，`sys:org` 权限种子在 V2 已存在（id 13，父级「系统管理」，path `/system/orgs`），`SysUser`/`UserCreateRequest`/`UserUpdateRequest`/`UserView` 也早已带 `orgId`，`SysUserMapper` 的 `@Select` 甚至已经把 `org_id` 查出来了——但从头到尾缺三样东西：

- 后端没有 `SysOrg` 实体、Mapper、Service、Controller，组织数据无法读写；
- 前端没有组织页、没有 `api/org.ts`，菜单里 `sys:org` 权限渲染不出来；
- 用户管理页的新建/编辑弹窗没有「所属组织」字段，导致 `org_id` 永远写不进值。

本次交付闭合这三段：组织树 CRUD + 用户归属组织。

## 2. 表结构（沿用 V1，不改）

| 列 | 类型 | 说明 |
|----|------|------|
| id | BIGINT | 雪花主键 |
| tenant_id | BIGINT | 租户 |
| version | INT | 乐观锁 |
| parent_id | BIGINT | 父组织，空表示根 |
| name | VARCHAR(128) | 名称，必填 |
| code | VARCHAR(64) | 编码，租户内唯一（可空，空则不做唯一校验） |
| sort_no | INT | 同级排序，升序 |
| status | VARCHAR(16) | ENABLED / DISABLED |
| 审计/软删/remark | - | 与 BaseEntity 对齐 |

`SysOrg` 继承 `BaseEntity`，用 `parentId/name/code/sortNo` 四个业务字段。`doc_no` 列 V1 没有，与 `sys_role` 同样处理：不赋值即不出现在 INSERT 列里，查询也不映射（MyBatis-Plus 只对非空字段拼 `insert`）。**不新增迁移脚本**，表结构够用。

## 3. 接口

统一前缀 `/api/v1/system/orgs`，读写权限均为 `sys:org`；`/all` 额外放行 `sys:user`（用户弹窗选组织要用）。

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/tree` | 组织树（一次性返回全部节点，前端按 `children` 组装） |
| GET | `/all` | 扁平列表（下拉/树选择用） |
| POST | `/` | 新建 |
| PUT | `/{id}` | 编辑 |
| DELETE | `/{id}` | 删除 |

响应体走统一 `Result<T>`，`OrgNode` = `id/parentId/name/code/sortNo/status/remark/children`。

## 4. 业务规则（放 Service，Controller 只做参数校验）

1. **名称必填**，去空格后不能为空；长度靠库表约束兜底。
2. **编码租户内唯一**：`code` 非空时查重（编辑时排除自身）。
3. **父组织必须存在且未删除**；`parentId` 不能等于自身。
4. **禁止成环**：编辑时若把 `parentId` 指向自己的子孙，直接拒绝。校验方式是不做递归查询，而是从目标父节点沿 `parent_id` 向上走，若中途遇到自身 id 即成环（最多走 100 层防御脏数据）。
5. **删除保护**：仍有子组织或仍有用户挂在该组织下时禁止删除（`sys_user.org_id`）；`sys_user` 是全局租户表内数据，用 `SysUserMapper` 计数即可，租户拦截器自动加条件。
6. **停用不级联**：停用父组织不自动停用子组织与用户，只作为展示状态；避免隐式副作用。
7. 删除走逻辑删除（`BaseEntity.deleted` 的 `@TableLogic`）。

错误码沿用项目分段：参数/业务校验失败统一 `10001`，资源不存在 `10004`。

## 5. 前端

- `src/api/org.ts`：`treeOrgs / allOrgs / createOrg / updateOrg / deleteOrg`。
- `src/views/system/OrgList.vue`：`el-table` 树形展示（`row-key=id` + `children`），列：名称、编码、排序、状态、备注、操作（新增下级 / 编辑 / 删除）。顶部「新建根组织」。弹窗字段：上级组织（`el-tree-select`，可清空）、名称、编码、排序、状态、备注。
- 路由 `/system/orgs`（`meta.permission = sys:org`），系统管理菜单加「组织架构」项，排在「角色管理」后。
- 用户管理弹窗加「所属组织」`el-tree-select`，提交时带 `orgId`；列表加「所属组织」列，用 `/orgs/all` 的 id→name 映射显示。

## 6. 测试

- `yichen-erp-admin/src/test/resources/schema.sql` 补 `sys_org` 建表（H2 与 PG 语法兼容）。
- `OrgIntegrationTest`（MockMvc + JdbcTemplate）：
  1. 建根 → 建子 → `/tree` 返回嵌套结构；
  2. 编码重复 → `10001`；
  3. 父节点不存在 → `10001`；
  4. 编辑时 parent 指向自己的子孙 → 成环拒绝 `10001`；
  5. 有子组织时删除 → `10001`，叶子删除成功且 `/tree` 不再返回；
  6. 无 `sys:org` 权限的账号访问 → `10003`（沿用既有鉴权用例写法）。
- 前端回归：真机浏览器（Playwright）走「新建根 → 新建下级 → 树展开 → 编辑改名 → 删除保护 → 用户页选组织并保存」全链路。

## 7. 验收口径

- 真库（PG 15432）里 `sys_org` 出现新建记录，`sys_user.org_id` 能写入；
- 后端 `mvn -q -pl yichen-erp-admin -am package` 含测试全绿；
- 前端 `npm run build` 通过，浏览器断言全绿；
- 文档：本文 + `docs/progress-log.md` + `AGENTS.md` 待办勾选。
