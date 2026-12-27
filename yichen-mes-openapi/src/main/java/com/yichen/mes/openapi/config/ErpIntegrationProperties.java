package com.yichen.mes.openapi.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * ERP 集成配置（yichen.mes.erp.*）。
 * 凭据只从环境变量注入，禁止写入仓库与数据库。
 */
@Data
@Component
@ConfigurationProperties(prefix = "yichen.mes.erp")
public class ErpIntegrationProperties {

    /** 总开关：未配置凭据时保持关闭，MES 可独立运行 */
    private boolean enabled = false;

    /** ERP 服务地址，只到 scheme+host+port，不含 /api/v1 */
    private String baseUrl = "http://127.0.0.1:18080";

    private String appKey;

    private String appSecret;

    /** 成品入库仓库 ID（ERP 仓库主键）；为空时投递直接失败 */
    private Long defaultWarehouseId;

    /** 原料出库仓库 ID（领料发料用）；为空时领料投递直接失败 */
    private Long defaultIssueWarehouseId;

    /**
     * 备件仓 ID（M40 设备备件领用用）。
     *
     * <p>为空回落到 {@link #defaultIssueWarehouseId}；两者都为空时备件出库直接失败并点名配置项——
     * 不静默用 0（0 号仓库不存在，报错会变成一句看不懂的「仓库不存在」）。
     */
    private Long defaultSpareWarehouseId;

    /** 成品入库成本单价；为空时由 ERP 按 0 成本记账 */
    private BigDecimal defaultInboundPrice;

    /**
     * 领料出库批次降级（M111）：MES 自造批次在 ERP 无可用量时，改按 FIFO 跨批出库并回写实际批次。
     *
     * <p>默认开启。关闭后行为回到 M111 之前——带一个 ERP 不认识的批次号，事件会一路重试到 DEAD，
     * 成本永远回不来。只在「必须严格按批次出库、宁可卡单也不许跨批」的账套里才关。
     */
    private boolean issueBatchFallback = true;

    /** 是否开启物料主数据同步 */
    private boolean materialSyncEnabled = true;

    /** 物料同步间隔（毫秒），默认 10 分钟 */
    private long materialSyncIntervalMs = 600000;

    /** 物料同步首次延迟（毫秒），避免与启动争抢 */
    private long materialSyncInitialDelayMs = 20000;

    /** 物料缓存归属租户：定时任务线程无租户上下文，同步时显式设置 */
    private Long syncTenantId = 1L;

    /** 轮询间隔（毫秒） */
    private long dispatchIntervalMs = 5000;

    /** 单批处理条数 */
    private int batchSize = 50;

    /** 失败重试上限，超过转 DEAD */
    private int maxRetry = 5;

    /** 连接与读取超时（毫秒） */
    private int timeoutMs = 5000;

    /** 退避基数（毫秒）：第 n 次失败后等待 base * 2^(n-1)，上限 5 分钟 */
    private long retryBackoffMs = 5000;
}
