package com.yichen.mes.execution.dto;

import lombok.Data;

/**
 * 完工请求（M66）。整体可为空：老前端不带 body 调用时行为与之前完全一致。
 */
@Data
public class WorkOrderCompleteRequest {

    /**
     * 序列号清单：逗号 / 分号 / 顿号 / 换行 / 制表分隔，也接受一条一条敲。
     * 只有 {@code md_material.tracking = SERIAL} 的物料会被校验与使用，其它物料传了也忽略。
     */
    private String serialNos;
}
