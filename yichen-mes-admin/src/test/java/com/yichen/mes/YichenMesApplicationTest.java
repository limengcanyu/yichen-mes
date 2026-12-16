package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import com.yichen.mes.common.Result;
import com.yichen.mes.controller.HealthController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M0 冒烟测试：上下文能启动、健康检查接口可用
 */
class YichenMesApplicationTest extends PostgresIntegrationTest {

    @Autowired
    private HealthController healthController;

    @Test
    void contextLoads() {
        assertNotNull(healthController);
    }

    @Test
    void healthReturnsUp() {
        Result<Map<String, Object>> result = healthController.health();
        assertEquals(0, result.getCode());
        assertEquals("UP", result.getData().get("status"));
        assertEquals("yichen-mes", result.getData().get("service"));
    }
}
