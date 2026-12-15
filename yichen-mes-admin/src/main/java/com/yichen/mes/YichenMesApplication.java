package com.yichen.mes;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 易宸 MES 启动入口
 */
@SpringBootApplication
@MapperScan("com.yichen.mes.**.mapper")
public class YichenMesApplication {

    public static void main(String[] args) {
        SpringApplication.run(YichenMesApplication.class, args);
    }
}
