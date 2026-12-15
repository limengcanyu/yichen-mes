package com.yichen.mes.openapi.masterdata;

import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 物料缓存定时同步：ERP 关闭时直接返回，异常只记日志（同步失败不能影响 MES 主业务）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MaterialSyncScheduler {

    private final MaterialSyncService syncService;
    private final ErpIntegrationProperties properties;

    private final AtomicBoolean running = new AtomicBoolean(false);

    @Scheduled(fixedDelayString = "${yichen.mes.erp.material-sync-interval-ms:600000}",
            initialDelayString = "${yichen.mes.erp.material-sync-initial-delay-ms:20000}")
    public void scheduledSync() {
        if (!properties.isEnabled() || !properties.isMaterialSyncEnabled()) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            syncService.syncOnce();
        } catch (Exception e) {
            log.warn("物料同步失败（下次定时重试）：{}", e.getMessage());
        } finally {
            running.set(false);
        }
    }
}
