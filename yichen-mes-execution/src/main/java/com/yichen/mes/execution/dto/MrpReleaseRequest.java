package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/** 落单请求（M24-C）：默认落整个窗口内所有可落单的净需求行，也可指定物料或重试某个批次 */
@Data
public class MrpReleaseRequest {

    private LocalDate from;

    private LocalDate to;

    /** 只落这些物料（空 = 全部可落单行） */
    private List<Long> materialIds;

    /** 重试已失败批次：传批次号则复用其单号与幂等键，不再新建批次 */
    private String releaseNo;

    /**
     * 落单时间围栏天数（M24-D，0 = 不限）：只落需求日 ≤ 今天 + fenceDays 的缺口。
     *
     * <p>空 = 沿用重试批次上记录的值（没有批次则 0）。围栏会落进批次，重试不传就照旧，
     * 避免同一幂等键前后落出不同的行。
     */
    private Integer fenceDays;

    private String remark;
}
