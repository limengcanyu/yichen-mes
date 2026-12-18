package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/** 产能负荷图：区间内每台可用工位每天一格 */
@Data
public class ApsLoadView {

    private LocalDate from;
    private LocalDate to;
    private List<ApsLoadCell> cells;
    /** 区间总负荷分钟 */
    private Long totalLoadMinutes;
    /** 区间总可用分钟 */
    private Long totalCapacityMinutes;
    /** 排满的「工位 × 天」格数（不是天数：两台工位同一天都排满算 2） */
    private Long fullCells;
}
