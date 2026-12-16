package com.yichen.mes.collector.job;

import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.collector.entity.DevCounter;
import com.yichen.mes.collector.mapper.DevCounterMapper;
import com.yichen.mes.collector.service.CollectorFlushService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 兜底冲账：设备停了不再推信号时，桶里的余量靠它报出去。
 * 定时任务没有租户上下文，必须跨租户扫描 + 逐条设置租户，
 * 与 OutboxDispatcher 同一写法（否则拦截器拼不上 tenant_id 条件，一条也扫不到）。
 * 默认 60 秒阈值，阈值本身由设备配置里的 flush_seconds 决定，这里只按最保守的 60 秒扫。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CollectorFlushJob {

    private static final int IDLE_SECONDS = 60;
    private static final int MAX_FAIL = 5;

    private final DevCounterMapper counterMapper;
    private final CollectorFlushService flushService;

    @Scheduled(fixedDelayString = "${yichen.mes.collector.flush-interval-ms:30000}")
    public void run() {
        List<DevCounter> buckets = loadBuckets();
        for (DevCounter counter : buckets) {
            TenantContext.setTenantId(counter.getTenantId() == null ? 0L : counter.getTenantId());
            try {
                flushService.flush(counter.getId(), null);
            } catch (Exception e) {
                log.warn("兜底冲账异常 counter={}：{}", counter.getId(), e.getMessage());
            } finally {
                TenantContext.clear();
            }
        }
    }

    private List<DevCounter> loadBuckets() {
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            LocalDateTime deadline = LocalDateTime.now().minusSeconds(IDLE_SECONDS);
            // 合格或报废任一有余额，且首信号已超 60 秒（设备安静了才兜底冲）
            return counterMapper.selectList(Wrappers.<DevCounter>lambdaQuery()
                    .and(w -> w.gt(DevCounter::getPendingQualified, BigDecimal.ZERO)
                            .or()
                            .gt(DevCounter::getPendingScrap, BigDecimal.ZERO))
                    .lt(DevCounter::getFirstSignalTime, deadline)
                    .lt(DevCounter::getFailCount, MAX_FAIL)
                    .orderByAsc(DevCounter::getId)
                    .last("limit 200"));
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }
}
