package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.AtpCheckRequest;
import com.yichen.mes.execution.dto.AtpCheckResult;

/**
 * 交期承诺（M27）：ATP（库存/在途/在制）→ CTP（材料齐套 + 有限产能正排）。
 *
 * <p>只读、不落库。承诺记录在 ERP 销售订单行上，MES 只回答「最早哪天能交、卡在哪」。
 * 口径见 {@code docs/atp-ctp-design.md}。
 */
public interface AtpCheckService {

    AtpCheckResult check(AtpCheckRequest request);
}
