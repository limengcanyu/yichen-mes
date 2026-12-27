package com.yichen.mes.openapi.dto;

import lombok.Data;

/**
 * 缺口行对应的事件状态（M107）：同一单号取「最差」那条，见设计 §5。
 */
@Data
public class GapEventRow {

    private String docNo;

    /** sys_outbox.send_status：NEW / FAILED / SENT / DEAD（注意不是 status，见 AGENTS 坑 152） */
    private String sendStatus;

    /** 最后一次投递失败的原因（成功时也可能是 handler 的说明文本，见 AGENTS 坑 152） */
    private String lastError;
}
