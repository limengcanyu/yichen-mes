package com.yichen.mes;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.base.controller.FactoryController;
import com.yichen.mes.base.controller.RoutingController;
import com.yichen.mes.base.entity.Factory;
import com.yichen.mes.base.entity.Routing;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.Result;
import com.yichen.mes.framework.config.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M1 集成测试：工厂建模 CRUD + 工艺路线版本守卫
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class M1IntegrationTest {

    @Autowired
    private FactoryController factoryController;

    @Autowired
    private RoutingController routingController;

    @BeforeEach
    void setUpTenant() {
        // 模拟 JWT 过滤器注入的租户上下文（真实运行时由 JwtAuthenticationFilter 设置）
        TenantContext.setTenantId(1L);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    @Order(1)
    void factoryCrud() {
        Factory f = new Factory();
        f.setCode("FAC-TEST-01");
        f.setName("测试厂区");
        f.setAddress("测试地址");
        Result<Factory> created = factoryController.create(f);
        assertEquals(0, created.getCode());
        assertNotNull(created.getData().getId());

        Long id = created.getData().getId();
        Result<Factory> got = factoryController.get(id);
        assertEquals("测试厂区", got.getData().getName());

        Result<IPage<Factory>> list = factoryController.list(1, 20);
        assertEquals(0, list.getCode());
        assertTrue(list.getData().getTotal() >= 1);

        factoryController.delete(id);
        assertNull(factoryController.get(id).getData());
    }

    @Test
    @Order(2)
    void routingActiveGuard() {
        Routing r = new Routing();
        r.setCode("RT-TEST-01");
        r.setName("测试工艺路线");
        r.setRouteVersion("1.0");
        Result<Routing> created = routingController.create(r);
        assertEquals(0, created.getCode());
        assertEquals("DRAFT", created.getData().getStatus());

        Long id = created.getData().getId();
        // DRAFT 可修改
        Routing update = new Routing();
        update.setName("改名后的路线");
        assertDoesNotThrow(() -> routingController.update(id, update));

        // 置为 ACTIVE 后不可修改
        Routing activate = new Routing();
        activate.setStatus("ACTIVE");
        assertDoesNotThrow(() -> routingController.update(id, activate));
        assertThrows(BusinessException.class, () -> routingController.update(id, update));
        // ACTIVE 不可直接删除
        assertThrows(BusinessException.class, () -> routingController.delete(id));

        // 通过 archive 归档后可删除（版本管理的标准流程）
        assertDoesNotThrow(() -> routingController.archive(id));
        routingController.delete(id);
    }
}
