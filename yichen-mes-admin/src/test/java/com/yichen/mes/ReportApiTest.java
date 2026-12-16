package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import org.springframework.boot.test.context.SpringBootTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.config.DemoDataSeeder;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.report.dto.DashboardOverview;
import com.yichen.mes.report.dto.OeeResult;
import com.yichen.mes.report.dto.SpcChart;
import com.yichen.mes.report.dto.TrendPoint;
import com.yichen.mes.report.service.ReportService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M6 报表集成测试：基于 demo 播种数据（含 7 天历史工单）验证看板、趋势、OEE、SPC 的真实数值。
 * 使用独立租户 89，避免与 tenant=1 的其它测试数据互相干扰。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReportApiTest extends PostgresIntegrationTest {

    private static final long TENANT = 89L;

    @Autowired private DemoDataSeeder seeder;
    @Autowired private ReportService reportService;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    @Value("${yichen.mes.admin.username}")
    private String adminUsername;
    @Value("${yichen.mes.admin.password}")
    private String adminPassword;

    /** 按 M6 报表口径依赖 demo 播种数据（@BeforeAll 播一次种，用例间不能清库），故关闭基类的用例前清表 */
    @Override
    protected boolean keepDataBetweenTests() {
        return true;
    }

    @BeforeAll
    void seed() {
        TenantContext.setTenantId(TENANT);
        seeder.seed(TENANT);
        TenantContext.clear();
    }

    @BeforeEach void setTenant() { TenantContext.setTenantId(TENANT); }
    @AfterEach void clearTenant() { TenantContext.clear(); }

    @Test
    @DisplayName("看板总览：在制/完工/良率/达成率/检验合格率口径正确")
    void overviewReflectsRealData() {
        DashboardOverview o = reportService.overview(7);

        // 今天 98 件 + 近 6 天历史（7 天前那单在窗口外）
        assertTrue(o.outputQty().compareTo(new BigDecimal("600")) > 0, "近 7 天产量应大于 600");
        assertTrue(o.todayOutput().compareTo(new BigDecimal("90")) >= 0, "今日产量应含 98 件");
        assertTrue(o.yieldRate() > 95 && o.yieldRate() <= 100, "良率应在 95%~100%: " + o.yieldRate());
        assertEquals(1, o.wipWorkOrders(), "应有 1 张在制工单");
        assertTrue(o.totalWorkOrders() >= 9, "总工单数应含完整单 + 在制单 + 7 张历史单");
        assertTrue(o.completedWorkOrders() >= 8, "已完成工单应 ≥ 8");
        assertEquals(100.0, o.inspectionPassRate(), 1e-6, "demo 检验单全 PASS");
        assertEquals(0, o.openNcrCount(), "demo 无未关闭 NCR");
        assertTrue(o.pendingTasks() >= 1, "在制工单应有已开工任务");
        assertTrue(o.workOrderStatus().stream().anyMatch(s -> "CLOSED".equals(s.status()) && s.count() >= 8));
        assertTrue(o.onTimeRate() > 0 && o.onTimeRate() < 100, "存在超期单，达成率应低于 100%");
    }

    @Test
    @DisplayName("产量趋势：7 个自然日连续且每天都有产出")
    void trendIsContinuous() {
        List<TrendPoint> trend = reportService.outputTrend(7);
        assertEquals(7, trend.size());
        assertEquals(LocalDate.now().toString(), trend.get(6).date(), "最后一天应为今天");
        assertEquals(0, new BigDecimal("98").compareTo(trend.get(6).qualifiedQty()),
                "今日合格应为 98，实际序列：" + trend);
        for (TrendPoint p : trend) {
            assertTrue(p.qualifiedQty().compareTo(BigDecimal.ZERO) > 0, p.date() + " 应有产出（历史工单已回填时间）");
        }
    }

    @Test
    @DisplayName("OEE：8 张完工单 × 3 工序，含 120 分钟停机")
    void oeeFromCompletedTasks() {
        OeeResult oee = reportService.oee(30);

        assertEquals(21, oee.taskCount(), "7 张历史单 × 3 工序（今日单时间窗为即时完成，不计入可用性）");
        assertEquals(120, oee.downtimeMinutes(), "6 天前那单精车停机 2 小时");
        assertTrue(oee.availability() > 0.9 && oee.availability() < 1.0, "可用性 " + oee.availability());
        assertTrue(oee.performance() > 0.8 && oee.performance() < 0.95, "性能率 " + oee.performance());
        assertTrue(oee.quality() > 0.95 && oee.quality() <= 1.0, "质量率 " + oee.quality());
        assertTrue(oee.oee() > 0.7 && oee.oee() < 0.98, "OEE " + oee.oee());
        assertNotNull(oee.performanceRaw());
    }

    @Test
    @DisplayName("SPC：外圆尺寸 8 个实测点生成控制限与 Cpk")
    void spcChartForMeasuredItem() {
        List<Map<String, Object>> items = reportService.spcItems();
        Map<String, Object> target = items.stream()
                .filter(m -> DemoDataSeeder.SPC_ITEM_NAME.equals(m.get("itemName")))
                .findFirst().orElseThrow(() -> new AssertionError("应能分析「" + DemoDataSeeder.SPC_ITEM_NAME + "」"));
        assertEquals(8L, ((Number) target.get("count")).longValue(), "主单 1 + 历史 7 个实测值");

        SpcChart chart = reportService.spcChart(DemoDataSeeder.SPC_ITEM_NAME, 30);
        assertEquals(8, chart.count());
        assertEquals(new BigDecimal("40.02").doubleValue(), chart.usl(), 1e-6);
        assertEquals(new BigDecimal("39.98").doubleValue(), chart.lsl(), 1e-6);
        assertEquals(40.0, chart.mean(), 0.02);
        assertNotNull(chart.ucl());
        assertNotNull(chart.lcl());
        assertTrue(chart.ucl() > chart.cl() && chart.cl() > chart.lcl());
        assertNotNull(chart.cpk(), "有规格上下限且 n≥2 时应给出 Cpk");
        assertTrue(chart.cpk() < 1.33, "demo 数据过程能力偏低，应触发提示: " + chart.cpk());
        assertFalse(chart.alarms().isEmpty(), "应给出过程能力提示");
    }

    @Test
    @DisplayName("HTTP：报表接口需鉴权，登录后可读")
    void reportEndpointsRequireAuth() throws Exception {
        mockMvc.perform(get("/api/v1/report/overview"))
                .andExpect(status().isUnauthorized());

        String body = "{\"username\":\"" + adminUsername + "\",\"password\":\"" + adminPassword + "\"}";
        String response = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode root = objectMapper.readTree(response);
        String token = root.get("data").get("token").asText();
        assertFalse(token.isBlank());

        mockMvc.perform(get("/api/v1/report/overview").param("days", "7")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.yieldRate").exists())
                .andExpect(jsonPath("$.data.workOrderStatus").isArray());

        mockMvc.perform(get("/api/v1/report/oee").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.note").exists());

        mockMvc.perform(get("/api/v1/report/output-trend").param("days", "7")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.length()").value(7));
    }
}
