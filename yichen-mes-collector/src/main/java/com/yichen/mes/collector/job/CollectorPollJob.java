package com.yichen.mes.collector.job;

import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.collector.entity.DevChannel;
import com.yichen.mes.collector.mapper.DevChannelMapper;
import com.yichen.mes.collector.poll.OpcUaConnectionPool;
import com.yichen.mes.collector.service.CollectorPollService;
import com.yichen.mes.framework.config.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 采集轮询：每 poll-scan-ms 扫一次通道，按各通道自己的间隔判到点。
 *
 * 定时任务没有租户上下文，必须跨租户扫描 + 逐条设置租户（与 CollectorFlushJob 同一写法）。
 * 只跳过人工停用（PAUSED）的通道；FAULT 仍然尝试，恢复后自愈。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CollectorPollJob {

    private final DevChannelMapper channelMapper;
    private final CollectorPollService pollService;
    private final OpcUaConnectionPool opcUaPool;

    @Value("${yichen.mes.collector.poll-scan-ms:5000}")
    private long scanMs;

    @Scheduled(initialDelayString = "${yichen.mes.collector.poll-initial-delay-ms:15000}",
            fixedDelayString = "${yichen.mes.collector.poll-scan-ms:5000}")
    public void run() {
        LocalDateTime now = LocalDateTime.now();
        for (DevChannel channel : loadChannels()) {
            if (!due(channel, now)) {
                continue;
            }
            TenantContext.setTenantId(channel.getTenantId() == null ? 0L : channel.getTenantId());
            try {
                pollService.poll(channel, true);
            } catch (Exception e) {
                log.warn("采集通道 {} 轮询异常：{}", channel.getName(), e.getMessage());
            } finally {
                TenantContext.clear();
            }
        }
        // 通道被停用/删除后不会再来 poll，这里把闲置超过 10 分钟的 OPC-UA 会话收掉（Modbus 短连接无此问题）
        opcUaPool.closeIdleExcept(null);
    }

    /** 上次轮询距今不够一个间隔就跳过；从未轮询过则立即执行 */
    private boolean due(DevChannel channel, LocalDateTime now) {
        int interval = channel.getPollIntervalMs() == null ? 5000 : channel.getPollIntervalMs();
        long effective = Math.max(interval, scanMs);
        if (channel.getLastPollAt() == null) {
            return true;
        }
        return Duration.between(channel.getLastPollAt(), now).toMillis() >= effective;
    }

    private List<DevChannel> loadChannels() {
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            return channelMapper.selectList(Wrappers.<DevChannel>lambdaQuery()
                    .ne(DevChannel::getStatus, "PAUSED")
                    .orderByAsc(DevChannel::getId)
                    .last("limit 200"));
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }
}
