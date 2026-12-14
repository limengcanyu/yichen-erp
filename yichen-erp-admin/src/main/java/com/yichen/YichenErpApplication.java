package com.yichen;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 易宸 ERP 启动入口
 */
@SpringBootApplication
@MapperScan("com.yichen.**.mapper")
public class YichenErpApplication {

    public static void main(String[] args) {
        SpringApplication.run(YichenErpApplication.class, args);
    }
}
