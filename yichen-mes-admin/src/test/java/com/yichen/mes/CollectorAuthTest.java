package com.yichen.mes;

import com.yichen.mes.collector.dto.CollectorDeviceRequest;
import com.yichen.mes.collector.dto.DeviceWithSecret;
import com.yichen.mes.collector.security.CollectorAuthFilter;
import com.yichen.mes.collector.service.CollectorDeviceService;
import com.yichen.mes.framework.config.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M9-A 设备 HMAC 认证：签名串 timestamp\nnonce\nbody，时间窗 ±5 分钟，nonce 一次性。
 * 这类校验必须在过滤器里、且在 MockMvc 之外用真 HTTP 跑 —— 过滤链顺序错（比如被主链 JWT 先拦）
 * 只有真请求才能暴露。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CollectorAuthTest {

    private static final Long TENANT = 1L;
    private static final Long EQUIPMENT = 9_971_001L;
    private static final String PATH = "/api/v1/openapi/collector/signals";

    @Autowired private CollectorDeviceService deviceService;
    @Autowired private TestRestTemplate rest;
    @Autowired private JdbcTemplate jdbc;

    private String appKey;
    private String secret;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        jdbc.update("DELETE FROM dev_signal");
        jdbc.update("DELETE FROM dev_counter");
        jdbc.update("DELETE FROM md_collector_device");
        jdbc.update("DELETE FROM base_equipment");
        jdbc.update("INSERT INTO base_equipment (id, tenant_id, code, name, status) VALUES (?,?,?,?,'IDLE')",
                EQUIPMENT, TENANT, "EQ-AUTH-1", "认证测试设备");

        CollectorDeviceRequest request = new CollectorDeviceRequest();
        request.setName("认证测试设备");
        request.setEquipmentId(EQUIPMENT);
        DeviceWithSecret created = deviceService.create(request);
        appKey = created.getAppKey();
        secret = created.getSecret();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("签名正确可通过，信号落库（无运行中任务 → UNMATCHED）")
    void validSignaturePasses() throws Exception {
        String body = "{\"signals\":[{\"signalId\":\"AUTH-OK-1\",\"signalType\":\"COUNT\",\"qty\":1}]}";
        ResponseEntity<String> response = post(body, secret, 0, "nonce-ok-1");

        assertTrue(response.getBody() != null && response.getBody().contains("UNMATCHED"),
                "期望业务受理并返回 UNMATCHED，实际: " + response.getBody());
    }

    @Test
    @DisplayName("密钥错 → 30037 签名不匹配")
    void wrongSecretRejected() throws Exception {
        String body = "{\"signals\":[{\"signalId\":\"AUTH-BAD-1\",\"signalType\":\"COUNT\",\"qty\":1}]}";
        ResponseEntity<String> response = post(body, "wrong-secret", 0, "nonce-bad-1");

        assertTrue(response.getBody().contains("30037"), response.getBody());
        Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM dev_signal", Integer.class);
        assertEquals(0, rows);
    }

    @Test
    @DisplayName("时间戳超窗 → 30037，报文不入库")
    void expiredTimestampRejected() throws Exception {
        String body = "{\"signals\":[{\"signalId\":\"AUTH-TS-1\",\"signalType\":\"COUNT\",\"qty\":1}]}";
        ResponseEntity<String> response = post(body, secret, -10 * 60 * 1000L, "nonce-ts-1");

        assertTrue(response.getBody().contains("时间戳超出"), response.getBody());
        Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM dev_signal", Integer.class);
        assertEquals(0, rows);
    }

    @Test
    @DisplayName("同 nonce 重放 → 第二次 30037")
    void nonceReplayRejected() throws Exception {
        String body = "{\"signals\":[{\"signalId\":\"AUTH-RP-1\",\"signalType\":\"COUNT\",\"qty\":1}]}";
        String nonce = "nonce-replay-1";
        ResponseEntity<String> first = post(body, secret, 0, nonce);
        ResponseEntity<String> second = post(body, secret, 0, nonce);

        assertTrue(first.getBody().contains("UNMATCHED"), first.getBody());
        assertTrue(second.getBody().contains("nonce 重放"), second.getBody());
    }

    @Test
    @DisplayName("停用设备 → 30037 设备已停用")
    void disabledDeviceRejected() throws Exception {
        deviceService.listMine().forEach(d -> deviceService.changeStatus(d.getId(), "DISABLED"));
        String body = "{\"signals\":[{\"signalId\":\"AUTH-OFF-1\",\"signalType\":\"COUNT\",\"qty\":1}]}";
        ResponseEntity<String> response = post(body, secret, 0, "nonce-off-1");

        assertTrue(response.getBody().contains("设备已停用"), response.getBody());
    }

    private ResponseEntity<String> post(String body, String secret, long tsOffsetMs, String nonce) throws Exception {
        String timestamp = String.valueOf(System.currentTimeMillis() + tsOffsetMs);
        String sign = CollectorAuthFilter.sign(secret, timestamp, nonce, body);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add("X-Collector-Key", appKey);
        headers.add("X-Collector-Timestamp", timestamp);
        headers.add("X-Collector-Nonce", nonce);
        headers.add("X-Collector-Sign", sign);
        return rest.postForEntity(PATH, new HttpEntity<>(body, headers), String.class);
    }
}
