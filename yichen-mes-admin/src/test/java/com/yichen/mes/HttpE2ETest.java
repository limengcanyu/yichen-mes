package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import org.springframework.boot.test.context.SpringBootTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * M1 端到端 HTTP 测试：走完整 Security → JWT Filter → 多租户 → Controller 链路。
 * 覆盖登录、鉴权拦截、工厂建模 CRUD、工艺路线版本守卫与 archive 新接口。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HttpE2ETest extends PostgresIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("${yichen.mes.admin.username}")
    private String adminUsername;

    @Value("${yichen.mes.admin.password}")
    private String adminPassword;

    private String token;
    private Long factoryId;
    private Long routingId;

    private JsonNode json(MvcResult r) throws Exception {
        return objectMapper.readTree(r.getResponse().getContentAsString());
    }

    @Test
    @Order(1)
    void healthIsPublic() throws Exception {
        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.status").value("UP"));
    }

    @Test
    @Order(2)
    void protectedEndpointRequiresAuth() throws Exception {
        mockMvc.perform(get("/api/v1/base/factories"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @Order(3)
    void loginAndMe() throws Exception {
        String body = "{\"username\":\"" + adminUsername + "\",\"password\":\"" + adminPassword + "\"}";
        MvcResult r = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode root = json(r);
        assertEquals(0, root.get("code").asInt(), "登录应成功");
        token = root.get("data").get("token").asText();
        assertFalse(token.isBlank(), "应返回 JWT");

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value(adminUsername));
    }

    @Test
    @Order(4)
    void factoryCrudOverHttp() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/base/factories")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"FAC-E2E-01\",\"name\":\"E2E测试厂区\",\"address\":\"深圳\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode created = json(r);
        assertEquals(0, created.get("code").asInt());
        // 雪花 ID 必须以字符串下发，否则前端 JS 丢精度后按 ID 查改会命中错误记录
        assertTrue(created.get("data").get("id").isTextual(), "id 应序列化为字符串");
        factoryId = created.get("data").get("id").asLong();
        assertNotNull(factoryId);

        mockMvc.perform(get("/api/v1/base/factories").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(put("/api/v1/base/factories/" + factoryId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"FAC-E2E-01\",\"name\":\"E2E测试厂区-改\",\"address\":\"深圳南山\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/v1/base/factories/" + factoryId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.name").value("E2E测试厂区-改"));

        mockMvc.perform(delete("/api/v1/base/factories/" + factoryId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/v1/base/factories/" + factoryId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    @Order(5)
    void routingVersionGuardOverHttp() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/base/routings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"RT-E2E-01\",\"name\":\"E2E路线\",\"routeVersion\":\"1.0\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode created = json(r);
        assertEquals(0, created.get("code").asInt());
        assertEquals("DRAFT", created.get("data").get("status").asText());
        routingId = created.get("data").get("id").asLong();

        // DRAFT → ACTIVE
        mockMvc.perform(put("/api/v1/base/routings/" + routingId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACTIVE\"}"))
                .andExpect(jsonPath("$.code").value(0));

        // ACTIVE 不可修改
        MvcResult upd = mockMvc.perform(put("/api/v1/base/routings/" + routingId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"偷改名称\"}"))
                .andReturn();
        assertTrue(json(upd).get("code").asInt() != 0, "ACTIVE 版本修改应被拒绝");

        // ACTIVE 不可删除
        MvcResult del = mockMvc.perform(delete("/api/v1/base/routings/" + routingId)
                        .header("Authorization", "Bearer " + token))
                .andReturn();
        assertTrue(json(del).get("code").asInt() != 0, "ACTIVE 版本删除应被拒绝");

        // archive 新接口：ACTIVE → ARCHIVED
        mockMvc.perform(put("/api/v1/base/routings/" + routingId + "/archive")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/v1/base/routings/" + routingId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.status").value("ARCHIVED"));

        // 归档后可删除
        mockMvc.perform(delete("/api/v1/base/routings/" + routingId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
    }

    @Test
    @Order(6)
    void workOrderExecutionLoopOverHttp() throws Exception {
        // 准备：路线 + 两道工序（HTTP 创建）
        MvcResult rr = mockMvc.perform(post("/api/v1/base/routings")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"RT-E2E-WO\",\"name\":\"E2E工单路线\",\"routeVersion\":\"1.0\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Long routeId = json(rr).get("data").get("id").asLong();

        Long[] opIds = new Long[2];
        for (int i = 0; i < 2; i++) {
            MvcResult or = mockMvc.perform(post("/api/v1/base/operations")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"routingId\":" + routeId + ",\"seq\":" + (10 + 10 * i)
                                    + ",\"code\":\"OP-E2E-" + i + "\",\"name\":\"工序" + i + "\"}"))
                    .andExpect(status().isOk())
                    .andReturn();
            opIds[i] = json(or).get("data").get("id").asLong();
        }

        // GET 分页（回归：把 service.lambdaQuery() 的 chain wrapper 传给分页插件会 500，报 ew.sqlFirst 不可用）
        MvcResult ol = mockMvc.perform(get("/api/v1/base/operations")
                        .param("pageNum", "1").param("pageSize", "500")
                        .param("routingId", String.valueOf(routeId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(0, json(ol).get("code").asInt());
        assertEquals(2, json(ol).get("data").get("records").size());

        // 创建工单 → 排程 → 下达
        MvcResult wr = mockMvc.perform(post("/api/v1/execution/orders")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"routingId\":" + routeId + ",\"planQty\":10,\"sourceOrderNo\":\"MO-E2E-1\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(0, json(wr).get("code").asInt());
        Long orderId = json(wr).get("data").get("id").asLong();
        assertTrue(json(wr).get("data").get("docNo").asText().startsWith("WO"));

        mockMvc.perform(post("/api/v1/execution/orders/" + orderId + "/schedule")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        MvcResult rel = mockMvc.perform(post("/api/v1/execution/orders/" + orderId + "/release")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        JsonNode taskList = json(rel).get("data");
        assertEquals(2, taskList.size(), "按工序展开 2 个任务");
        Long t1 = taskList.get(0).get("id").asLong();
        Long t2 = taskList.get(1).get("id").asLong();

        // T1 派工 → 开工 → 报工 → 完工
        mockMvc.perform(post("/api/v1/execution/tasks/" + t1 + "/dispatch")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        mockMvc.perform(post("/api/v1/execution/tasks/" + t1 + "/start")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        // 首工序开工联动工单 IN_PROGRESS
        mockMvc.perform(get("/api/v1/execution/orders/" + orderId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.status").value("IN_PROGRESS"));

        MvcResult rep = mockMvc.perform(post("/api/v1/execution/tasks/" + t1 + "/reports")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"qualifiedQty\":10,\"scrapQty\":0,\"clientRef\":\"e2e-ref-1\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(0, json(rep).get("code").asInt());
        String reportNo = json(rep).get("data").get("docNo").asText();
        assertTrue(reportNo.startsWith("WR"), "报工单号规则 WRyyyyMMddNNNN");

        mockMvc.perform(post("/api/v1/execution/tasks/" + t1 + "/complete")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        // T2 派工 → 开工 → 报工 → 完工
        mockMvc.perform(post("/api/v1/execution/tasks/" + t2 + "/dispatch")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        mockMvc.perform(post("/api/v1/execution/tasks/" + t2 + "/start")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        mockMvc.perform(post("/api/v1/execution/tasks/" + t2 + "/reports")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"qualifiedQty\":10}"))
                .andExpect(jsonPath("$.code").value(0));
        mockMvc.perform(post("/api/v1/execution/tasks/" + t2 + "/complete")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        // 工单完工 → 校验汇总 → 关闭
        mockMvc.perform(post("/api/v1/execution/orders/" + orderId + "/complete")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/v1/execution/orders/" + orderId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.producedQty").value(10));

        mockMvc.perform(post("/api/v1/execution/orders/" + orderId + "/close")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/v1/execution/orders/" + orderId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.status").value("CLOSED"));
    }

    @Test
    @Order(7)
    void batchTraceOverHttp() throws Exception {
        // 创建来料批次 → 锁定 → 消耗
        MvcResult br = mockMvc.perform(post("/api/v1/trace/batches")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"materialCode\":\"RM-E2E\",\"batchType\":\"INCOMING\",\"qty\":100}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        Long batchId = json(br).get("data").get("id").asLong();
        String batchNo = json(br).get("data").get("batchNo").asText();
        assertTrue(batchNo.startsWith("RM-E2E-"));

        mockMvc.perform(post("/api/v1/trace/batches/" + batchId + "/lock")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(post("/api/v1/trace/batches/consume")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"batchId\":" + batchId + ",\"qty\":100}"))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/v1/trace/batches/" + batchId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.status").value("CONSUMED"))
                .andExpect(jsonPath("$.data.remainingQty").value(0));

        // 创建成品批次（投入=来料批次）→ 正反向追溯
        MvcResult pr = mockMvc.perform(post("/api/v1/trace/batches/produce")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"materialCode\":\"FG-E2E\",\"qty\":100,\"workOrderId\":999,\"inputBatchIds\":[" + batchId + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        Long productId = json(pr).get("data").get("id").asLong();

        mockMvc.perform(get("/api/v1/trace/" + batchId + "/forward")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].batchId").value(productId));

        mockMvc.perform(get("/api/v1/trace/" + productId + "/backward")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].batchId").value(batchId));

        mockMvc.perform(get("/api/v1/trace/" + productId + "/graph")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.nodes.length()").value(2))
                .andExpect(jsonPath("$.data.edges.length()").value(1));
    }

    @Test
    @Order(8)
    void qualityInspectionOverHttp() throws Exception {
        // 创建检验计划
        MvcResult pr = mockMvc.perform(post("/api/v1/quality/plans")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"PLAN-E2E\",\"name\":\"E2E检验计划\",\"inspectionType\":\"FIRST\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        Long planId = json(pr).get("data").get("id").asLong();

        // 创建检验单 → 开始 → 记录 NG 项 → 判 FAIL → 确认（自动生成 NCR）
        MvcResult ir = mockMvc.perform(post("/api/v1/quality/orders")
                        .param("planId", String.valueOf(planId))
                        .param("sampleQty", "5")
                        .param("inspectorId", "9101")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        Long inspectionId = json(ir).get("data").get("id").asLong();
        assertTrue(json(ir).get("data").get("docNo").asText().startsWith("QI"));

        mockMvc.perform(post("/api/v1/quality/orders/" + inspectionId + "/start")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(post("/api/v1/quality/orders/" + inspectionId + "/items")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"itemName\":\"尺寸\",\"measuredValue\":\"9.0\",\"spec\":\"9.5~10.5\",\"judgement\":\"NG\"}]"))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(post("/api/v1/quality/orders/" + inspectionId + "/judge")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"result\":\"FAIL\"}"))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(post("/api/v1/quality/orders/" + inspectionId + "/confirm")
                        .param("reviewerId", "9102")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/v1/quality/orders/" + inspectionId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.data.result").value("FAIL"));

        // FAIL 自动生成 NCR
        MvcResult nr = mockMvc.perform(get("/api/v1/quality/ncr")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        assertTrue(json(nr).get("data").get("total").asInt() >= 1, "FAIL 应生成 NCR");
    }
}
