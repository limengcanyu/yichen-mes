package com.yichen.mes.base.dto;

/**
 * 点检结果录入（草稿保存 / 提交前保存都走它）：只允许改「结果 + 备注」。
 *
 * @param id     结果行 id
 * @param result OK / NG / NA / null（清空）
 * @param remark 备注（NG 提交时必填）
 */
public record CheckResultInput(Long id, String result, String remark) {
}
