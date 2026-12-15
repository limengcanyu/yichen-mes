package com.yichen.mes;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.OutboxEventView;
import com.yichen.mes.execution.dto.OutboxRetryResult;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.execution.service.OutboxOpsService;
import com.yichen.mes.framework.config.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M8-A Outbox 运维：失败事件查询与手动重投。
 * 共享 H2 库，用例前清空 sys_outbox，避免投递器或其它用例的事件干扰。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OutboxOpsTest {

    @Autowired private OutboxOpsService opsService;
    @Autowired private OutboxEventMapper outboxMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            outboxMapper.delete(new LambdaQueryWrapper<>());
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("分页筛选：按状态/主题/关键词命中，列表不带 payload")
    void pageFilters() {
        insert("WO_COMPLETED", "SENT", "{\"docNo\":\"WO202612150001\"}", 0, null);
        insert("MATERIAL_ISSUED", "FAILED", "{\"issueDocNo\":\"MR202612150001\"}", 2, LocalDateTime.now().plusSeconds(60));
        insert("MATERIAL_RETURNED", "DEAD", "{\"issueDocNo\":\"MR202612150002\"}", 5, null);

        assertEquals(1, opsService.page(1, 20, "FAILED", null, null).getTotal());
        assertEquals(1, opsService.page(1, 20, null, "MATERIAL_ISSUED", null).getTotal());
        assertEquals(1, opsService.page(1, 20, null, "MATERIAL_RETURNED", null).getTotal());
        IPage<OutboxEventView> byKeyword = opsService.page(1, 20, null, null, "MR202612150001");
        assertEquals(1, byKeyword.getTotal(), "关键词应能在 payload 里命中领料单号");
        assertEquals("MATERIAL_ISSUED", byKeyword.getRecords().get(0).getTopic());
        assertNull(byKeyword.getRecords().get(0).getPayload(), "列表不返回 payload，避免响应被大 JSON 撑爆");
    }

    @Test
    @DisplayName("详情返回完整 payload")
    void detailCarriesPayload() {
        OutboxEvent event = insert("WO_COMPLETED", "SENT", "{\"docNo\":\"WO202612150001\"}", 0, null);

        OutboxEventView view = opsService.detail(event.getId());

        assertEquals(event.getId(), view.getId());
        assertEquals("{\"docNo\":\"WO202612150001\"}", view.getPayload());
        assertEquals("SENT", view.getSendStatus());
    }

    @Test
    @DisplayName("FAILED 重投：重置为 NEW、清退避、保留失败原因")
    void retryFailed() {
        OutboxEvent event = insert("MATERIAL_ISSUED", "FAILED", "{\"issueDocNo\":\"MR202612150003\"}", 3,
                LocalDateTime.now().plusSeconds(120));

        opsService.retry(event.getId());

        OutboxEvent reloaded = outboxMapper.selectById(event.getId());
        assertEquals("NEW", reloaded.getSendStatus());
        assertEquals(0, reloaded.getRetryCount().intValue());
        assertNull(reloaded.getNextRetryAt(), "重投必须清掉退避时间，否则要干等");
        assertNotNull(reloaded.getLastError(), "原失败原因保留到下次投递覆盖");
    }

    @Test
    @DisplayName("DEAD 可重投；SENT / NEW 被拒 30028")
    void retryRules() {
        OutboxEvent dead = insert("MATERIAL_RETURNED", "DEAD", "{}", 5, null);
        opsService.retry(dead.getId());
        assertEquals("NEW", outboxMapper.selectById(dead.getId()).getSendStatus());

        OutboxEvent sent = insert("WO_COMPLETED", "SENT", "{}", 0, null);
        OutboxEvent fresh = insert("WO_COMPLETED", "NEW", "{}", 0, null);

        assertRetryRejected(sent.getId());
        assertRetryRejected(fresh.getId());
        assertEquals("SENT", outboxMapper.selectById(sent.getId()).getSendStatus());
        assertEquals("NEW", outboxMapper.selectById(fresh.getId()).getSendStatus());
    }

    @Test
    @DisplayName("批量重投：可重投的置 NEW，其它跳过且不改动")
    void retryBatchSkipsIneligible() {
        OutboxEvent failed = insert("WO_COMPLETED", "FAILED", "{}", 1, LocalDateTime.now().plusSeconds(30));
        OutboxEvent sent = insert("WO_COMPLETED", "SENT", "{}", 0, null);

        OutboxRetryResult result = opsService.retryBatch(List.of(failed.getId(), sent.getId()));

        assertEquals(1, result.getRetried());
        assertEquals(1, result.getSkipped());
        assertEquals("NEW", outboxMapper.selectById(failed.getId()).getSendStatus());
        assertEquals("SENT", outboxMapper.selectById(sent.getId()).getSendStatus(), "跳过的那条不能被改动");
    }

    private void assertRetryRejected(Long id) {
        BusinessException ex = assertThrows(BusinessException.class, () -> opsService.retry(id));
        assertEquals(ErrorCode.OUTBOX_RETRY_REJECTED.getCode(), ex.getCode());
    }

    private OutboxEvent insert(String topic, String status, String payload, int retryCount, LocalDateTime nextRetryAt) {
        OutboxEvent event = new OutboxEvent();
        event.setTopic(topic);
        event.setPayload(payload);
        event.setSendStatus(status);
        event.setRetryCount(retryCount);
        event.setLastError("上次失败原因");
        event.setNextRetryAt(nextRetryAt);
        outboxMapper.insert(event);
        return event;
    }
}
