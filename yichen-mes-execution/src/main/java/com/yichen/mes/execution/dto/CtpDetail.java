package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** CTP 子结果：材料齐套日 → 有限产能正排 */
@Data
public class CtpDetail {

    /** 全部子件里最晚到位的日期（材料齐套日） */
    private LocalDate materialReadyDate;

    private LocalDate promiseDate;

    private List<CtpStep> steps = new ArrayList<>();

    private List<CtpMaterial> materials = new ArrayList<>();

    private List<CtpUnassigned> unassigned = new ArrayList<>();
}
