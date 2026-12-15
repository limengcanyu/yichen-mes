package com.yichen.mes.openapi.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * ERP 集成所需的基础设施装配。
 * 定时调度只在本模块被引入时开启，避免影响未接入 ERP 的部署。
 */
@Configuration
@EnableScheduling
public class ErpIntegrationConfig {
}
