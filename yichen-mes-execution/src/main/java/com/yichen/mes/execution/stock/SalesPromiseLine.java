package com.yichen.mes.execution.stock;

import lombok.Data;

import java.time.LocalDate;

/**
 * 一条销售承诺（M28）：把「这行能哪天交」写回 ERP 销售订单行。
 *
 * <p>itemId 是 <b>ERP 销售订单明细 id</b>（open-items 返回的那个），不是 MES 的任何本地 id。
 */
@Data
public class SalesPromiseLine {

    private Long itemId;

    private LocalDate promisedDate;
}
