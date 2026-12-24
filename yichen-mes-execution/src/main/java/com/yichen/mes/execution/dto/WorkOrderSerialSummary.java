package com.yichen.mes.execution.dto;

import lombok.Data;

import java.util.List;

/**
 * 工单序列号汇总（M66）：工单页一个请求同时拿到「要不要填号、要填几个、已填了什么」。
 *
 * <p>合成一个接口而不是三个 marshal 调用：前端点完工时才知道要不要弹采号框，
 * 拆成三个接口等于一次点击打三次 HTTP，还多两个可能不一致的时刻。
 */
@Data
public class WorkOrderSerialSummary {

    /** 产出物料的追踪方式：NONE / LOT / SERIAL；镜像缺失时为 null（MES 放行，ERP 裁决） */
    private String tracking;

    /** 本次完工是否必须逐台给号 */
    private boolean required;

    /** 本次完工合格数（整数形式）；required 为 false 时仅作参考 */
    private int expectedQty;

    /** 已申报的号（工单详情「序列号」小节） */
    private List<WorkOrderSerialView> serialNos;
}
