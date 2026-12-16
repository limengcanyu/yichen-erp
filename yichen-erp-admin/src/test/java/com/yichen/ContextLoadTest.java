package com.yichen;

import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;

/**
 * 冒烟测试：验证 Spring 上下文、所有 Bean 装配、安全配置、MyBatis 拦截器是否正常
 */
class ContextLoadTest extends PostgresIntegrationTest {

    @Test
    void contextLoads() {
        // 上下文加载成功即通过
    }
}
