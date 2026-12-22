package com.yichen.mes.execution.job;

import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.execution.entity.ExceptionEvent;
import com.yichen.mes.execution.mapper.ExceptionEventMapper;
import com.yichen.mes.execution.support.AndonSla;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 安灯超时升级（M32）：把超过该类型 SLA 还停在 OPEN 的呼叫置成 ESCALATED 并留痕。
 * <p>
 * 与看板的 {@code overdue} 是<b>互补</b>而不是重复：看板每次现算（不依赖本任务是否跑过，机器没开也有真相），
 * 本任务负责把「超时」变成一个能进报表、能筛的持久状态。
 * <p>
 * 定时任务没有租户上下文，必须跨租户扫描（与 CollectorFlushJob / OutboxDispatcher 同一写法），
 * 否则拦截器拼上 tenant_id 条件后一条也扫不到。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AndonEscalationJob {

    private final ExceptionEventMapper eventMapper;
    private final AndonSla sla;

    @Scheduled(
            fixedDelayString = "${yichen.mes.andon.escalate-interval-ms:60000}",
            initialDelayString = "${yichen.mes.andon.escalate-initial-delay-ms:30000}")
    public void run() {
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            // 只升级人工呼叫：AUTO 事件的关闭责任在系统链路，把「强行下达缺料」这类留痕
            // 扫成红色已升级只会污染台账（与看板同一口径）
            List<ExceptionEvent> opens = eventMapper.selectList(Wrappers.<ExceptionEvent>lambdaQuery()
                    .eq(ExceptionEvent::getStatus, "OPEN")
                    .eq(ExceptionEvent::getSource, "MANUAL"));
            if (opens.isEmpty()) {
                return;
            }
            LocalDateTime now = LocalDateTime.now();
            int escalated = 0;
            for (ExceptionEvent event : opens) {
                if (event.getCreatedTime() == null) {
                    continue;
                }
                if (Duration.between(event.getCreatedTime(), now).toMinutes() <= sla.of(event.getType())) {
                    continue;
                }
                event.setStatus("ESCALATED");
                event.setEscalatedAt(now);
                escalated += eventMapper.updateById(event);
            }
            if (escalated > 0) {
                log.info("安灯超时升级 {} 条", escalated);
            }
        } catch (Exception e) {
            // 定时任务失败不能把调度线程打停，看板的 overdue 仍然是真相
            log.warn("安灯超时升级失败：{}", e.getMessage());
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }
}
