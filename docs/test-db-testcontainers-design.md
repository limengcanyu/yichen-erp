# M13-A 测试底座迁移：H2 内存库 → 真实 PostgreSQL（Testcontainers）

## 1. 背景与问题

当前 `@Test` 共 69 个，全部跑在 H2 内存库上：

- `yichen-erp-admin/src/test/resources/application-test.yml`：`jdbc:h2:mem:yichen_test;MODE=PostgreSQL`，`spring.flyway.enabled: false`，用 `spring.sql.init` 加载手写的 `schema.sql`。
- `yichen-erp-admin/pom.xml`：`com.h2database:h2`（test scope）。

H2 与 PostgreSQL 18 的差异已经反复造成真实损失，AGENTS.md 里记了一长串：

- `schema.sql` 长期滞后于 Flyway（`sales_delivery` / `sales_delivery_item` 从 V7 就存在，但测试库一直没有 → **销售出库链路长期零测试覆盖**）；
- 科目种子、权限种子在 `schema.sql` 与 Flyway 里两份维护，靠人工对齐；
- 每加一张表、每加一列都要"改两处"，漏一次就是运行期 500 或测试直接抛 `Unknown column`；
- H2 的 `MODE=PostgreSQL` 只是语法兼容，部分类型/索引/DML 行为（`ON CONFLICT`、部分唯一索引、`DECIMAL` 精度、`TRUNCATE` 语义）仍与真库不一致，"测试绿了线上挂"的风险一直都在。

结论：测试库必须与生产同源（同一 PG 大版本 + 同一套 Flyway 迁移），不再维护第二份 DDL。

## 2. 目标

1. `mvn test` 起来的是**真实 PostgreSQL 18**，库结构由 **Flyway 迁移**创建，`schema.sql` 彻底删除。
2. 不依赖用户本机已有的数据库实例（不碰 `yichen-postgres` / `yichen-mes-postgres`），每个 `mvn test` 自建、自毁。
3. 测试之间互不污染，且**不能用 `@Transactional` 回滚**做隔离（业务方法内层事务会参与外层事务，抛异常时数据不会真回滚，会破坏"整单回滚"类断言，如超量转单"已转量与订单都不动"）。
4. 失败信息可读：连库失败要能一眼看出是 Docker 没起还是镜像缺。

## 3. 方案

### 3.1 容器

- 镜像：`postgres:18-alpine`（与 `docker-compose` 生产版本一致，本机已存在）。
- 生命周期：`static` 单例，在基类静态块启动；JVM 内所有测试类**共用一个容器**（上下文复用，避免每类起一个新库）。
- 数据库：`yichen_test` / 用户 `yichen` / 密码 `yichen`（仅容器内部，无外网暴露，随机宿主机端口）。

为什么不用 `@Testcontainers` 注解：该注解是 JUnit 扩展，`@ServiceConnection` 需要 Spring Boot 3.1+ 的额外支持；直接静态启动更直白，也不受"注解不被子类继承"的影响。

### 3.2 数据源注入

基类用 `@DynamicPropertySource` 把容器的 `jdbcUrl / username / password` 注入 `spring.datasource.*`，因此：

- `application-test.yml` 里**不再写 datasource**（避免两处配置打架）；
- `spring.flyway.enabled: true`，`locations` 用默认 `classpath:db/migration`；
- 删除 `spring.sql.init.*` 配置与 `schema.sql`。

Flyway 跑完整的 V1~V26 → 租户、ADMIN 角色、权限码、5 个会计科目（含 1122 应收账款）等种子天然具备，`DataInitializer` 再建 `admin` 账号。这两段在真库上首次跑通，等于顺带验证了"迁移脚本本身能在干净库上跑通"（此前这条只有在生产 compose 建库时验过）。

### 3.3 测试隔离

基类 `@BeforeEach` 清业务数据：

1. 查 `pg_tables` 拿全部 public 表；
2. 跳过保留表：`flyway_schema_history`、`sys_tenant`、`sys_role`、`sys_permission`、`sys_user_role`、`sys_role_permission`、`sys_user`（只保留 admin）、`fin_account`（科目种子）；
3. 其余一律 `TRUNCATE TABLE ... CASCADE`（库内无外键，CASCADE 只是保险）；
4. `sys_user` 单独处理：先删非 admin 的 `sys_user_role`，再 `DELETE FROM sys_user WHERE username <> 'admin'`。

不保留 `sys_org` / `sys_oper_log` 的原因：`OperLogTest` 断言"登录成功应留**一条**审计"，跨类累积必然失败；组织树测试也自带全量预期。

为什么用"每用例清表"而不是"每个类一个新库"：清表是毫秒级，建库 + 跑 26 个迁移要数秒；69 个用例按类清库会把测试时间拉长一个数量级。

### 3.4 清理（用户既有约束，严格沿用）

Testcontainers 自带 Ryuk 会回收，但仍按用户要求显式执行一次，**只删 `label=org.testcontainers=true`**：

```bash
docker rm -f $(docker ps -a --filter "label=org.testcontainers=true" --format "{{.ID}}")
```

绝不触碰 `yichen-postgres`、`yichen-mes-postgres`、`yc-redis`、`asura-*` 等用户自己的容器。

### 3.5 依赖变更

`yichen-erp-admin/pom.xml`：

- 删除 `com.h2database:h2`；
- 新增 `org.testcontainers:postgresql`、`org.testcontainers:junit-jupiter`（test scope）。

`pom.xml`（根）：

- 新增属性 `<testcontainers.version>1.21.4</testcontainers.version>`；
- 在 `dependencyManagement` 中**把 `org.testcontainers:testcontainers-bom:${testcontainers.version}` 排在 `spring-boot-dependencies` 之前**导入。

原因（实测踩坑）：Spring Boot 3.2.5 的 BOM 是通过**嵌套 import** `testcontainers-bom:1.19.7` 管理版本的，覆盖 `testcontainers.version` 属性对它无效；而 1.19.7 的 docker-java（3.3.6）发出的 API 版本低于本机 Docker Desktop 4.101（Engine 29，MinAPIVersion 1.40），`GET /info` 直接 400（body 是全是空值的 DockerInfo），表现是 `Could not find a valid Docker environment`。升到 1.21.4（docker-java 3.4.2）后正常。

PG JDBC 驱动已在 admin 模块（runtime scope，测试类路径可见），无需重复声明。

## 4. 影响面

| 文件 | 变更 |
|------|------|
| `yichen-erp-admin/pom.xml` | 去 h2，加 testcontainers-postgresql |
| `src/test/resources/application-test.yml` | 去 datasource/sql.init，开 flyway |
| `src/test/java/com/yichen/support/PostgresIntegrationTest.java` | 新增基类 |
| 15 个测试类 | 改为 `extends PostgresIntegrationTest`，去掉各自的 `@SpringBootTest` / `@ActiveProfiles` |
| `src/test/resources/schema.sql` | 删除 |
| `AGENTS.md` | 「如何运行」「踩坑」里 H2 相关表述改为真实库 |

业务代码零改动。

上下文数量：带 `@AutoConfigureMockMvc` 的 5 个类与其余 10 个类的上下文 key 不同 → 两次上下文启动，其余复用。

## 5. 验收标准

1. `mvn -q clean package` 全绿，69 个测试通过，`surefire` 报告无 skip。
2. 测试过程 `docker ps` 能看到 `label=org.testcontainers=true` 的 `postgres:18-alpine` 容器；跑完按上面命令清理干净。
3. 故意造错验证真库生效：例如把某条断言改到与 PG 实际行为冲突（保留 `ON CONFLICT` / `DECIMAL` 场景），确认不是 H2 在兜底 —— 通过 Flyway 实际执行 + `pg_tables` 表清单核对表数量与迁移一致。
4. 删除 `schema.sql` 后仍全绿（证明没有隐式依赖）。
5. 连续两次 `mvn test` 结果一致（容器不复用，无残留状态）。

## 6. 风险

- **首次跑要拉镜像/起库**：本机已有 `postgres:18-alpine`，无拉取耗时；冷启动约 3~5s。
- **Docker 未启动**：容器启动失败，异常栈里是 `Could not find a valid Docker environment`，需在 README/AGENTS 注明"跑测试前先启动 Docker Desktop"。
- **Truncate 漏表**：新增业务表若被加进保留清单会污染后续用例；保留清单只放"种子/平台基础表"，其余默认清空，新增表无需改代码。
- **与 MES 仓不一致**：MES 的测试底座本轮不动，待 ERP 验收后按同一方案迁移（M13-B）。
