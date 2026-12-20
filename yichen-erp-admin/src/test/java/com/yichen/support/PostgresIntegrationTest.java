package com.yichen.support;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.Set;

/**
 * 集成测试基类：所有 @Test 都跑在真实 PostgreSQL 18 上。
 *
 * <p>设计与取舍见 docs/test-db-testcontainers-design.md：
 * <ul>
 *   <li>容器用 static 单例，JVM 内所有测试类共用一个库（避免每个类起一次库 + 跑 26 个迁移）；</li>
 *   <li>数据源由 {@link DynamicPropertySource} 动态注入，application-test.yml 不再写 datasource；</li>
 *   <li>库结构由 Flyway 迁移创建（与生产同一套脚本），不再有 schema.sql；</li>
 *   <li>每个用例前清业务表（不用 @Transactional 回滚：内层事务会参与外层事务，抛异常时数据不真回滚，
 *       会破坏"整单回滚"这类断言）。</li>
 * </ul>
 *
 * <p>跑测试前需要 Docker Desktop 已启动；镜像 postgres:18-alpine 与生产同版本。
 */
@SpringBootTest
@ActiveProfiles("test")
public abstract class PostgresIntegrationTest {

    private static final String IMAGE = "postgres:18-alpine";

    /** 保留表：Flyway 历史、平台基础种子、admin 账号、会计科目种子。其余表一律每个用例清空。 */
    private static final Set<String> KEEP_TABLES = Set.of(
            "flyway_schema_history",
            "sys_tenant",
            "sys_role",
            "sys_permission",
            "sys_user_role",
            "sys_role_permission",
            "sys_user",
            "fin_account");

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(IMAGE)
            .withDatabaseName("yichen_test")
            .withUsername("yichen")
            .withPassword("yichen");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired
    protected JdbcTemplate jdbc;

    @BeforeEach
    void cleanBusinessData() {
        // 1. 非 admin 的用户与授权先清（sys_user_role 保留，admin 的角色绑定不能丢）
        jdbc.update("DELETE FROM sys_user_role WHERE user_id NOT IN "
                + "(SELECT id FROM sys_user WHERE username = 'admin')");
        jdbc.update("DELETE FROM sys_user WHERE username <> 'admin'");

        // 2. 其余业务表整表清空
        List<String> tables = jdbc.queryForList(
                "SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename",
                String.class);
        for (String table : tables) {
            if (KEEP_TABLES.contains(table)) {
                continue;
            }
            // Flowable 管理的表一律不清：引擎在 JVM 内缓存了已部署的流程定义，清空 ACT_RE_PROCDEF /
            // ACT_GE_BYTEARRAY 会让缓存与库不一致（表现为"上一条用例能启动、这条报定义不存在"）。
            // 且 Flowable 用 Liquibase 建表，它自己的 changelog 表（act_databasechangelog /
            // flw_ev_databasechangelog）一旦被清而表还在，第二个 Spring 上下文重建 schema 会报
            // "relation flw_event_deployment already exists"（M30 实测踩到）。
            // 用例之间用唯一流程 key 隔离，不靠清表。见 docs/approval-workflow-design.md §11.2
            if (table.startsWith("act_") || table.startsWith("flw_") || table.startsWith("databasechangelog")) {
                continue;
            }
            jdbc.execute("TRUNCATE TABLE " + table + " CASCADE");
        }
    }
}
