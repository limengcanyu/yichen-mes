package com.yichen.mes.execution.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 批量重投结果：逐条判定，不因个别不可重投而整体失败 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OutboxRetryResult {

    /** 成功重置为 NEW 的条数 */
    private int retried;

    /** 状态不允许重投而跳过的条数 */
    private int skipped;
}
