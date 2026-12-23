package com.yichen.mes.collector.dto;

import com.yichen.mes.collector.entity.DevStopReason;
import com.yichen.mes.common.LossCategory;
import lombok.Data;

/** 停机原因展示：中文分类随 code 一起给，前端不用维护第二份字典 */
@Data
public class StopReasonView {

    private Long id;

    private String code;

    private String name;

    private String lossCategory;

    private String lossCategoryLabel;

    private Boolean planned;

    private Boolean enabled;

    private Integer sortNo;

    public static StopReasonView of(DevStopReason e) {
        StopReasonView v = new StopReasonView();
        v.setId(e.getId());
        v.setCode(e.getCode());
        v.setName(e.getName());
        v.setLossCategory(e.getLossCategory());
        v.setLossCategoryLabel(LossCategory.labelOf(e.getLossCategory()));
        v.setPlanned(Boolean.TRUE.equals(e.getPlanned()));
        v.setEnabled(Boolean.TRUE.equals(e.getEnabled()));
        v.setSortNo(e.getSortNo());
        return v;
    }
}
