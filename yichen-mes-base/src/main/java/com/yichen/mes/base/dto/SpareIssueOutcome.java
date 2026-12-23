package com.yichen.mes.base.dto;

import java.util.List;

/**
 * 备件出库结果（M40）：部分成功是正常结局，不是异常。
 *
 * @param issuedLines 本次真正出库成功的行数
 * @param failedLines 本次失败的行数
 * @param allIssued   全部行都已出库（单头已转 ISSUED）
 * @param failures    失败明细，形如「第 2 行 轴承 6204：库存不足（可用 0）」
 * @param message     给用户看的一句话总结
 */
public record SpareIssueOutcome(int issuedLines, int failedLines, boolean allIssued,
                                List<String> failures, String message) {
}
