package com.yichen.mes.openapi.outbox;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.yichen.mes.common.spi.OutboxDispatchTrigger;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Outbox 投递器：把 MES 侧的跨系统事件最终一致地推给 ERP。
 *
 * 设计要点：
 * 1. 轮询而非事务后同步发送——进程崩溃后重启仍能补齐；
 * 2. 跨租户扫描后逐条设置 TenantContext，保证后续查询/更新命中正确租户；
 * 3. 指数退避（next_retry_at）避免 ERP 故障期被打爆；
 * 4. 不可恢复错误（参数/权限/幂等冲突）直接 DEAD，不做无意义重试；
 * 5. AtomicBoolean 防重入，定时任务异常只记日志，不影响主业务。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxDispatcher implements OutboxDispatchTrigger {

    public static final String TOPIC_WO_COMPLETED = "WO_COMPLETED";
    public static final String TOPIC_MATERIAL_ISSUED = "MATERIAL_ISSUED";
    public static final String TOPIC_MATERIAL_RETURNED = "MATERIAL_RETURNED";
    /** 质检判定确认（M15）：MES 判定落定后让 ERP 自动搬库存状态 */
    public static final String TOPIC_INSPECTION_DECIDED = "INSPECTION_DECIDED";
    public static final String STATUS_NEW = "NEW";
    public static final String STATUS_SENT = "SENT";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_DEAD = "DEAD";

    private static final int ERROR_MAX_LENGTH = 500;
    private static final long MAX_BACKOFF_SECONDS = 300;

    private final OutboxEventMapper outboxMapper;
    private final WorkOrderCompletedHandler workOrderCompletedHandler;
    private final MaterialIssueHandler materialIssueHandler;
    private final MaterialReturnHandler materialReturnHandler;
    private final InspectionDecidedHandler inspectionDecidedHandler;
    private final ErpIntegrationProperties properties;

    private final AtomicBoolean running = new AtomicBoolean(false);

    @Scheduled(fixedDelayString = "${yichen.mes.erp.dispatch-interval-ms:5000}",
            initialDelayString = "${yichen.mes.erp.dispatch-initial-delay-ms:10000}")
    public void scheduledDispatch() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            dispatchOnce();
        } catch (Exception e) {
            log.warn("Outbox 投递轮询异常：{}", e.getMessage());
        }
    }

    /**
     * 执行一轮投递。
     *
     * @return 本轮成功投递条数
     */
    public int dispatchOnce() {
        if (!properties.isEnabled()) {
            return 0;
        }
        if (!running.compareAndSet(false, true)) {
            log.debug("上一轮投递尚未结束，跳过本轮");
            return 0;
        }
        try {
            List<OutboxEvent> events = loadPending();
            int sent = 0;
            for (OutboxEvent event : events) {
                sent += dispatch(event);
            }
            return sent;
        } finally {
            running.set(false);
        }
    }

    private List<OutboxEvent> loadPending() {
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            return outboxMapper.selectList(new LambdaQueryWrapper<OutboxEvent>()
                    .in(OutboxEvent::getSendStatus, List.of(STATUS_NEW, STATUS_FAILED))
                    .orderByAsc(OutboxEvent::getId)
                    .last("LIMIT " + Math.max(1, properties.getBatchSize())));
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }

    @Override
    public int triggerOnce() {
        return dispatchOnce();
    }

    @Override
    public boolean supports(String topic) {
        return TOPIC_WO_COMPLETED.equals(topic)
                || TOPIC_MATERIAL_ISSUED.equals(topic)
                || TOPIC_MATERIAL_RETURNED.equals(topic)
                || TOPIC_INSPECTION_DECIDED.equals(topic);
    }

    private int dispatch(OutboxEvent event) {
        LocalDateTime now = LocalDateTime.now();
        if (event.getNextRetryAt() != null && event.getNextRetryAt().isAfter(now)) {
            return 0;
        }
        // 其它主题留给后续消费者，避免被误标 SENT
        if (!supports(event.getTopic())) {
            return 0;
        }
        // 保存调用方的租户再切换：dispatch 既会被调度线程调用（无上下文），也会被
        // OutboxOpsService 之外的同步路径调用（M108 的「一键重推」在 HTTP 请求线程里调 dispatchOnce）。
        // 老实现无条件 clear() 会把请求线程的租户一起清掉，之后同一请求里的查询就落到 tenant 0 上
        // ——M108 真机表现：重推接口返回 gapLinesAfter=0，而库里明明还有 7 行缺口。
        Long previousTenant = TenantContext.getTenantId();
        TenantContext.setTenantId(event.getTenantId() == null ? 0L : event.getTenantId());
        try {
            String note;
            if (TOPIC_MATERIAL_ISSUED.equals(event.getTopic())) {
                note = materialIssueHandler.handle(event);
            } else if (TOPIC_MATERIAL_RETURNED.equals(event.getTopic())) {
                note = materialReturnHandler.handle(event);
            } else if (TOPIC_INSPECTION_DECIDED.equals(event.getTopic())) {
                note = inspectionDecidedHandler.handle(event);
            } else {
                note = workOrderCompletedHandler.handle(event);
            }
            markSent(event, note);
            return 1;
        } catch (ErpCallException e) {
            markFailed(event, e.getMessage(), e.isRetryable());
            return 0;
        } catch (Exception e) {
            markFailed(event, e.getClass().getSimpleName() + ": " + e.getMessage(), true);
            return 0;
        } finally {
            // 恢复而不是清空：清空会让同步调用方的后续查询丢掉租户
            if (previousTenant == null) {
                TenantContext.clear();
            } else {
                TenantContext.setTenantId(previousTenant);
            }
        }
    }

    private void markSent(OutboxEvent event, String note) {
        outboxMapper.update(null, new LambdaUpdateWrapper<OutboxEvent>()
                .eq(OutboxEvent::getId, event.getId())
                .set(OutboxEvent::getSendStatus, STATUS_SENT)
                .set(OutboxEvent::getSentAt, LocalDateTime.now())
                .set(OutboxEvent::getNextRetryAt, null)
                .set(OutboxEvent::getLastError, note == null ? null : truncate(note))
                .set(OutboxEvent::getUpdatedTime, LocalDateTime.now()));
    }

    private void markFailed(OutboxEvent event, String message, boolean retryable) {
        int retry = (event.getRetryCount() == null ? 0 : event.getRetryCount()) + 1;
        boolean dead = !retryable || retry >= Math.max(1, properties.getMaxRetry());
        LocalDateTime nextRetryAt = dead ? null : LocalDateTime.now().plusSeconds(backoffSeconds(retry));
        outboxMapper.update(null, new LambdaUpdateWrapper<OutboxEvent>()
                .eq(OutboxEvent::getId, event.getId())
                .set(OutboxEvent::getSendStatus, dead ? STATUS_DEAD : STATUS_FAILED)
                .set(OutboxEvent::getRetryCount, retry)
                .set(OutboxEvent::getLastError, truncate(message))
                .set(OutboxEvent::getNextRetryAt, nextRetryAt)
                .set(OutboxEvent::getUpdatedTime, LocalDateTime.now()));
        if (dead) {
            log.error("Outbox 事件投递终止（{}）：id={}, topic={}, retry={}, error={}",
                    retryable ? "超过重试上限" : "不可恢复错误", event.getId(), event.getTopic(), retry, message);
        } else {
            log.warn("Outbox 事件投递失败，{} 秒后重试：id={}, retry={}, error={}",
                    backoffSeconds(retry), event.getId(), retry, message);
        }
    }

    private long backoffSeconds(int retry) {
        long base = Math.max(1, properties.getRetryBackoffMs() / 1000);
        int shift = Math.min(retry - 1, 10);
        return Math.min(base << shift, MAX_BACKOFF_SECONDS);
    }

    private String truncate(String message) {
        if (message == null) {
            return null;
        }
        return message.length() <= ERROR_MAX_LENGTH ? message : message.substring(0, ERROR_MAX_LENGTH);
    }
}
