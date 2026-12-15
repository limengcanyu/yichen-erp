# ERP 操作审计日志（M8）

> 状态：已实现（V19 迁移 + 切面 + 查询页）
> 关联：`AGENTS.md` 待办「操作审计日志（大）」

## 1. 问题

ERP 目前只有 `traceId` 能串日志，但日志落文件、按天滚动，出了事查不了：

- 「这张采购单是谁改的、改成什么了」没有记录；
- 金额/库存类写操作无追溯，等保与审计要求过不去；
- 开放平台写入（MES 完工入库、领料出库）也只能靠业务流水反推调用方。

## 2. 目标与非目标

**目标**

1. 落 `sys_oper_log`，记录每一次**写操作**（POST/PUT/DELETE/PATCH）的上下文；
2. 自动记录，不动业务代码（切面 + 控制器层拦截），新增接口天然被覆盖；
3. 密码/密钥类参数脱敏，绝不明文入库；
4. 业务失败也留痕（成功/失败、错误码、错误信息）；
5. 提供分页查询接口与「操作日志」页面，支持按人、模块、结果、时间段筛。

**非目标**

- 不做操作前后的数据快照 diff（成本高，先用参数+错误信息定位，需要时再加 `before_json/after_json`）；
- 不替代应用日志（logback 仍负责排查）；不记录 GET 查询（量大、价值低）；
- 不做日志归档/清理任务（表增长到千万级再上分区与 TTL）。

## 3. 表设计（V19）

`sys_oper_log`（日志表，**不继承 BaseEntity**：无更新、无逻辑删除、无乐观锁）：

| 列 | 类型 | 说明 |
|---|---|---|
| id | BIGINT PK | 雪花 |
| tenant_id | BIGINT | 租户（多租户拦截器自动过滤） |
| user_id | BIGINT | 操作人 ID（JWT 用户）；开放平台调用为空 |
| username | VARCHAR(64) | 操作人用户名；开放平台写 `app:应用名` |
| module | VARCHAR(32) | 模块：URI 第 4 段（system/base/inventory/purchase/sales/finance/open） |
| action | VARCHAR(16) | CREATE / UPDATE / DELETE / PATCH |
| http_method | VARCHAR(8) | POST/PUT/DELETE/PATCH |
| uri | VARCHAR(255) | 完整路径（含 `/api/v1`） |
| handler | VARCHAR(128) | `Controller#method`，精确定位入口 |
| request_params | TEXT | 请求体/参数 JSON（脱敏 + 截断 2000 字符） |
| result_code | INT | 统一响应 code（无响应体时为 NULL） |
| success | BOOLEAN | 是否成功（无异常且 code=0） |
| error_msg | VARCHAR(1000) | 异常信息或业务错误消息 |
| client_ip | VARCHAR(64) | X-Forwarded-For 首段，缺省 remoteAddr |
| user_agent | VARCHAR(255) | 截断 |
| duration_ms | INT | 控制器耗时 |
| created_time | TIMESTAMP | 落库时间 |

索引：`(tenant_id, created_time DESC)`、`(tenant_id, username)`、`(tenant_id, module)`。

## 4. 采集方式

`yichen-erp-system` 内 `log/aspect/OperLogAspect`：

```
@Around("execution(* com.yichen..controller..*.*(..))
        && (@annotation(PostMapping) || @annotation(PutMapping)
            || @annotation(DeleteMapping) || @annotation(PatchMapping))")
```

- 放在**控制器层**，此时业务事务已提交，日志写入（`REQUIRES_NEW`）不会被业务回滚带走；
- 切面吞掉自身异常（写日志失败只 WARN），绝不影响业务返回；
- 操作人：JWT 用户取 `userId + username`（username 从 JWT claim 放到 `Authentication.details`，避免每次查库）；开放平台 HMAC 调用取 principal（appKey）；
- 脱敏：对 `password / appSecret / secret / token / authorization` 的 JSON 值替换为 `***`；
- 模块：URI 去掉 `/api/v1/` 后的第一段，`auth/login` 记为 `system`；
- 成功判定：无异常且 `Result.code == 0`；业务异常（`BusinessException`）记 `success=false` 并保留错误消息，然后原样抛出。

## 5. 接口与页面

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/system/oper-logs` | `sys:operlog` | 分页查询：`username/module/success/keyword/startTime/endTime` |

页面 `/system/oper-logs`：筛选栏（用户名、模块、结果、时间范围、关键字）+ 表格（时间/操作人/模块/动作/路径/结果/耗时/IP）+ 详情抽屉（完整参数与错误信息）。菜单种子 `sys:operlog`（id 115，父 10；114 已被 V15 的经营分析占用），ADMIN 角色绑定。

## 6. 测试

`OperLogTest`（H2 + MockMvc）：

1. 登录成功写一条日志：`username=admin`、`uri=/api/v1/auth/login`、参数里密码被脱敏成 `***`；
2. GET 查询不产生日志；
3. 业务失败（重复编码建物料）记 `success=false`、`result_code≠0`、`error_msg` 非空，且业务异常仍按原样返回给调用方；
4. 查询接口按 `username` 过滤生效、按时间倒序。

## 7. 风险与取舍

- **同步写库**：每次写请求多一次 INSERT，单机 QPS 千级以内可接受；后续可改异步队列；
- **参数体积**：大单据（批量导入）截断到 2000 字符，够定位不够复盘，需要复盘时再加 `before/after` 快照；
- **脱敏是关键字匹配**：新增强敏感字段必须把字段名加入白名单，否则会明文落库——这条写进 AGENTS 踩坑；
- **日志表不受租户忽略清单影响**：它带 `tenant_id`，走正常租户隔离。
