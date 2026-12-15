package com.yichen.mes.openapi.masterdata;

import lombok.Data;

/**
 * 一次物料同步的结果快照，用于接口返回与 /sync/status 查看。
 */
@Data
public class MaterialSyncResult {

    /** ERP 未启用或未开启物料同步，本次未执行 */
    private boolean skipped;

    private String message;

    private int fetched;

    private int inserted;

    private int updated;

    private int removed;

    /** 本次同步结束后的水位（已落库的最大 erp_updated_time） */
    private String watermark;

    private long durationMs;

    private String finishedAt;
}
