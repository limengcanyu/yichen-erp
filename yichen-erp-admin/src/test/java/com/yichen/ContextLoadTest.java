package com.yichen;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * 冒烟测试：验证 Spring 上下文、所有 Bean 装配、安全配置、MyBatis 拦截器是否正常
 */
@SpringBootTest
@ActiveProfiles("test")
class ContextLoadTest {

    @Test
    void contextLoads() {
        // 上下文加载成功即通过
    }
}
