package com.yichen.mes.execution.dto;

import lombok.Data;

import java.util.List;

/**
 * 一键重推死信请求（M110）。
 *
 * <p>四个条件都可省：全都不传 = 「把所有主题的死信都推一遍」，
 * 这也是真机上最常见的运维动作（M110 之前只能一页页勾选，50 条一批）。
 */
@Data
public class OutboxRepushRequest {

    /** 只推这个主题；为空 = 全部主题 */
    private String topic;

    /** 只推这些单号（M108 的「按单号重推」走这条）；为空 = 不限单号 */
    private List<String> docNos;

    /** true 时把 FAILED（可重试失败）一起推；默认 false，只推 DEAD */
    private Boolean includeFailed;

    /** 单次上限，默认 50、最大 50；超出的部分返回 truncated=true，需再点一次 */
    private Integer limit;
}
