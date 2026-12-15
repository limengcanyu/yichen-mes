package com.yichen.mes.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Demo 数据启动初始化（M5）。
 *
 * <p>默认关闭，避免污染生产库。按需通过配置开启：
 * <pre>
 *   java -jar yichen-mes-admin.jar --yichen.mes.demo.enabled=true
 * </pre>
 * 幂等由 {@link DemoDataSeeder} 保证，重复启动不会重复播种。
 */
@Slf4j
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
@ConditionalOnProperty(prefix = "yichen.mes.demo", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class DemoDataInitializer implements ApplicationRunner {

    private final DemoDataSeeder seeder;

    @Value("${yichen.mes.demo.tenant-id:1}")
    private long tenantId;

    @Override
    public void run(ApplicationArguments args) {
        log.info("Demo 数据开关已开启，开始播种（租户 {}）...", tenantId);
        var result = seeder.seed(tenantId);
        log.info("Demo 数据播种结果: {}", result);
    }
}
