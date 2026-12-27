package com.yichen.mes;

import com.yichen.mes.common.spi.OutboxDispatchTrigger;
import com.yichen.mes.execution.dto.OutboxRepushRequest;
import com.yichen.mes.execution.dto.OutboxRepushResult;
import com.yichen.mes.execution.dto.OutboxSummaryView;
import com.yichen.mes.execution.service.OutboxOpsService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M110 Outbox 死信台账与一键收敛。设计见 docs/outbox-deadletter-ops-design.md。
 *
 * <p>四条最容易错的（各有用例）：
 * <ol>
 *   <li><b>只推 DEAD</b>：FAILED 在 {@code includeFailed=false} 时一条都不能动；</li>
 *   <li><b>无消费者的主题不能重置</b>：重置了也永远推不走，只会让用户白等（skipped）；</li>
 *   <li><b>回执要看「推完的现状」</b>：投递器返回 N 不等于成功 N，仍失败的要能从 samples 看到原因；</li>
 *   <li><b>幂等与截断</b>：连点第二次 matched=0；超过上限 truncated=true 且只处理 50 条。</li>
 * </ol>
 *
 * <p>投递器用 {@link Stub} 的 @Primary 记录型实现替掉（项目约定不用 Mockito，见 AGENTS 坑 26）；
 * 多个实现时 {@code ObjectProvider.getIfAvailable()} 靠 @Primary 选定，与本例的用法一致。
 */
@Import(OutboxDeadLetterTest.Stub.class)
class OutboxDeadLetterTest extends PostgresIntegrationTest {

    private static final String WO = "WO_COMPLETED";
    private static final String ISSUE = "MATERIAL_ISSUED";

    @Autowired
    private OutboxOpsService service;

    private long idSeq = 9_600_000L;

    @BeforeEach
    void resetStub() {
        // MP 的租户拦截器会给 list()/updateById() 自动拼 tenant_id，不设就一条也查不到（表现为「造数没生效」）
        TenantContext.setTenantId(1L);
        Stub.triggerReturn = 0;
        Stub.triggerCalls = 0;
        Stub.failDocNoOnTrigger = null;
        Stub.supportedTopics = Set.of(WO, ISSUE, "MATERIAL_RETURNED", "INSPECTION_DECIDED");
    }

    @Test
    @DisplayName("汇总按主题透视：四态各自累加，earliestDeadTime 取最早那条死信")
    void summaryGroupsByTopic() {
        seedEvent(WO, "WO-A", "DEAD", "未配置 default-warehouse-id", 10);
        seedEvent(WO, "WO-B", "DEAD", "库存不足", 1);
        seedEvent(WO, "WO-C", "SENT", "入库成功", 2);
        seedEvent(ISSUE, "MB-A", "FAILED", "连接超时", 0);
        seedEvent(ISSUE, "MB-B", "NEW", null, 0);

        OutboxSummaryView summary = service.summary();

        assertEquals(2, summary.getTotal().getDead());
        assertEquals(1, summary.getTotal().getFailed());
        assertEquals(1, summary.getTotal().getPending());
        assertEquals(1, summary.getTotal().getSent());
        assertEquals(2, summary.getTopics().size());

        OutboxSummaryView.TopicStat wo = topicOf(summary, WO);
        assertEquals(2, wo.getDead());
        assertEquals(1, wo.getSent());
        assertNotNull(wo.getEarliestDeadTime(), "死信最早时间必须带出来（告诉运维挂了多久）");
        // 造数是 10 小时前与 1 小时前，最早应落在 10 小时前（容差 2 分钟，避开 now() 抖动）
        long minutes = Duration.between(wo.getEarliestDeadTime(), LocalDateTime.now().minusHours(10)).abs().toMinutes();
        assertTrue(minutes <= 2, "earliestDeadTime 应取最早那条，实际偏差 " + minutes + " 分钟");

        OutboxSummaryView.TopicStat issue = topicOf(summary, ISSUE);
        assertEquals(1, issue.getFailed());
        assertEquals(1, issue.getPending());
        assertNull(issue.getEarliestDeadTime(), "该主题没有死信时 earliestDeadTime 必须为 null");
    }

    @Test
    @DisplayName("不传条件：只重置 DEAD，FAILED 一条都不动")
    void repushAllTopicsResetsOnlyDead() {
        long deadA = seedEvent(WO, "WO-A", "DEAD", "库存不足", 1);
        long deadB = seedEvent(ISSUE, "MB-A", "DEAD", "库存不足", 1);
        long failed = seedEvent(ISSUE, "MB-B", "FAILED", "连接超时", 0);
        long sent = seedEvent(ISSUE, "MB-C", "SENT", "成功", 0);

        OutboxRepushResult result = service.repush(new OutboxRepushRequest());

        assertEquals(2, result.getMatched());
        assertEquals(2, result.getReset());
        assertEquals(0, result.getSkipped());
        assertEquals(2, result.getTopics().size());
        assertEquals("NEW", statusOf(deadA));
        assertEquals("NEW", statusOf(deadB));
        assertEquals("FAILED", statusOf(failed), "includeFailed=false 时 FAILED 不能动");
        assertEquals("SENT", statusOf(sent), "SENT 不能动");
    }

    @Test
    @DisplayName("传 topic：别的主题的死信一条不动")
    void repushWithTopicFiltersOthers() {
        long woDead = seedEvent(WO, "WO-A", "DEAD", "库存不足", 1);
        long issueDead = seedEvent(ISSUE, "MB-A", "DEAD", "库存不足", 1);

        OutboxRepushRequest request = new OutboxRepushRequest();
        request.setTopic(WO);
        OutboxRepushResult result = service.repush(request);

        assertEquals(1, result.getReset());
        assertEquals(List.of(WO), result.getTopics());
        assertEquals("NEW", statusOf(woDead));
        assertEquals("DEAD", statusOf(issueDead), "不在筛选范围内的死信不能被动");
    }

    @Test
    @DisplayName("重置后同步触发一轮投递，dispatched 取投递器返回值")
    void repushTriggersDispatchOnce() {
        seedEvent(WO, "WO-A", "DEAD", "库存不足", 1);
        seedEvent(WO, "WO-B", "DEAD", "库存不足", 1);
        Stub.triggerReturn = 2;

        OutboxRepushResult result = service.repush(new OutboxRepushRequest());

        assertEquals(1, Stub.triggerCalls, "重推必须同步投递一轮，且只触发一次");
        assertEquals(2, result.getDispatched());
    }

    @Test
    @DisplayName("投递器一条都没投出去：事件停在 NEW 且退避时间已清，调度器下一轮能捡起")
    void repushWithNothingDispatchedKeepsEventsNew() {
        long id = seedWithNextRetry("WO-A", 600);
        Stub.triggerReturn = 0;

        OutboxRepushResult result = service.repush(new OutboxRepushRequest());

        assertEquals(0, result.getDispatched());
        assertEquals("NEW", statusOf(id));
        assertNull(jdbc.queryForObject("SELECT next_retry_at FROM sys_outbox WHERE id = ?",
                Timestamp.class, id), "重推后必须清掉退避时间，否则要干等到下次重试");
    }

    @Test
    @DisplayName("推完仍是 DEAD：stillDead 与 samples 带单号和原因（不能只报「处理了 N 条」）")
    void repushReportsStillDeadWithReason() {
        seedEvent(WO, "WO-A", "DEAD", "旧原因", 1);
        Stub.triggerReturn = 1;
        Stub.failDocNoOnTrigger = "WO-A";
        Stub.failReasonOnTrigger = "ERP 业务错误：库存不足：可用 0，需要 20";

        OutboxRepushResult result = service.repush(new OutboxRepushRequest());

        assertEquals(1, result.getReset());
        assertEquals(1, result.getStillDead());
        assertEquals(0, result.getStillFailed());
        assertEquals(1, result.getSamples().size());
        assertEquals("WO-A", result.getSamples().get(0).getDocNo());
        assertEquals(WO, result.getSamples().get(0).getTopic());
        assertTrue(result.getSamples().get(0).getLastError().contains("可用 0"),
                "样本必须带对方拒绝原因，否则用户只能反复点");
    }

    @Test
    @DisplayName("连点两次：第二次 matched=0 / reset=0（幂等）")
    void repushIsIdempotent() {
        seedEvent(WO, "WO-A", "DEAD", "库存不足", 1);

        OutboxRepushResult first = service.repush(new OutboxRepushRequest());
        OutboxRepushResult second = service.repush(new OutboxRepushRequest());

        assertEquals(1, first.getReset());
        assertEquals(0, second.getMatched(), "第二次没有 DEAD 了，命中应为 0");
        assertEquals(0, second.getReset());
        assertFalse(second.isTruncated());
    }

    @Test
    @DisplayName("超过上限：truncated=true，只处理 50 条")
    void repushRespectsLimitAndTruncated() {
        for (int i = 0; i < 55; i++) {
            seedEvent(WO, "WO-M110-" + i, "DEAD", "库存不足", 1);
        }

        OutboxRepushResult result = service.repush(new OutboxRepushRequest());

        assertTrue(result.isTruncated());
        assertEquals(50, result.getMatched());
        assertEquals(50, result.getReset());
        assertEquals(5, countByStatus("DEAD"), "剩下的 5 条留到下一次点");
    }

    @Test
    @DisplayName("没有消费者的主题：不重置、计入 skipped（重置了也永远推不走）")
    void repushSkipsUnsupportedTopic() {
        Stub.supportedTopics = Set.of(WO);
        long unknown = seedEvent("UNKNOWN_TOPIC", "X-1", "DEAD", "没人消费", 1);
        long woDead = seedEvent(WO, "WO-A", "DEAD", "库存不足", 1);

        OutboxRepushResult result = service.repush(new OutboxRepushRequest());

        assertEquals(2, result.getMatched());
        assertEquals(1, result.getReset());
        assertEquals(1, result.getSkipped());
        assertEquals("DEAD", statusOf(unknown), "无消费者的主题必须留在 DEAD，不能假装在推");
        assertEquals("NEW", statusOf(woDead));
        assertEquals(List.of(WO), result.getTopics());
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 造数与断言

    private long seedEvent(String topic, String docNo, String status, String lastError, int hoursAgo) {
        long id = ++idSeq;
        jdbc.update("INSERT INTO sys_outbox (id, tenant_id, doc_no, topic, payload, send_status, retry_count,"
                        + " last_error, next_retry_at, created_time, deleted) VALUES (?,1,?,?,'{}',?,?,?,?,?,false)",
                id, docNo, topic, status, "DEAD".equals(status) ? 5 : 0, lastError, null,
                Timestamp.valueOf(LocalDateTime.now().minusHours(hoursAgo)));
        return id;
    }

    /** 造一条「还在退避中」的 DEAD，用来验证重推会清 next_retry_at */
    private long seedWithNextRetry(String docNo, int secondsLater) {
        long id = ++idSeq;
        jdbc.update("INSERT INTO sys_outbox (id, tenant_id, doc_no, topic, payload, send_status, retry_count,"
                        + " last_error, next_retry_at, created_time, deleted) VALUES (?,1,?,?,'{}','DEAD',5,?,?,?,false)",
                id, docNo, WO, "库存不足",
                Timestamp.valueOf(LocalDateTime.now().plusSeconds(secondsLater)),
                Timestamp.valueOf(LocalDateTime.now().minusHours(1)));
        return id;
    }

    private OutboxSummaryView.TopicStat topicOf(OutboxSummaryView summary, String topic) {
        return summary.getTopics().stream()
                .filter(t -> topic.equals(t.getTopic()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("汇总里没有主题 " + topic));
    }

    private String statusOf(long id) {
        return jdbc.queryForObject("SELECT send_status FROM sys_outbox WHERE id = ?", String.class, id);
    }

    private int countByStatus(String status) {
        Integer count = jdbc.queryForObject("SELECT COUNT(1) FROM sys_outbox WHERE send_status = ?",
                Integer.class, status);
        return count == null ? 0 : count;
    }

    /** 投递器替身：记录调用次数，可让指定单号在「投递」后仍回到 DEAD 并写原因 */
    @TestConfiguration
    static class Stub {

        static volatile int triggerReturn = 0;

        static volatile int triggerCalls = 0;

        static volatile String failDocNoOnTrigger;

        static volatile String failReasonOnTrigger;

        static volatile Set<String> supportedTopics = Set.of();

        @Bean
        @Primary
        OutboxDispatchTrigger stubDispatchTrigger(JdbcTemplate jdbc) {
            return new OutboxDispatchTrigger() {
                @Override
                public int triggerOnce() {
                    triggerCalls++;
                    if (failDocNoOnTrigger != null) {
                        jdbc.update("UPDATE sys_outbox SET send_status = 'DEAD', last_error = ? WHERE doc_no = ?",
                                failReasonOnTrigger, failDocNoOnTrigger);
                    }
                    return triggerReturn;
                }

                @Override
                public boolean supports(String topic) {
                    return supportedTopics.contains(topic);
                }
            };
        }
    }
}
