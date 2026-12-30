package com.yichen.mes.execution.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 领料红冲回执（M122）：告诉调用方「这次红冲有没有连带通知 ERP」。
 *
 * <p>为什么红冲要分两种语义：发料事件 {@code MATERIAL_ISSUED} 还没 {@code SENT} 时，
 * ERP 根本不知道这张单发过料，此时再推一笔 {@code MATERIAL_RETURNED} 等于「退回一笔它没收到过的料」——
 * 委外场景会被 ERP 按 {@code 可退 0} 拒成死信，普通场景则可能凭空把库存加回去。
 * 所以这种单只做本地红冲（撤销单据与已发口径），不写事件。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MaterialIssueReverseResult {

    private Long id;

    private String docNo;

    /** 是否已红冲（目前恒为 true，保留字段便于将来做幂等命中） */
    private boolean reversed;

    /** 是否向 ERP 推送了反向入库/委外退货事件 */
    private boolean erpNotified;

    /** 判定依据（中文，直接给页面提示用） */
    private String reason;
}
