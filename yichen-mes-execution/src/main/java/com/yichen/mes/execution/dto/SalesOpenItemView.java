package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 销售待交行（M28）：直接透传 ERP 的待交销售订单行，并标出物料是否已同步到 MES。
 *
 * <p>id 口径（踩过一次才写下来）：MES 全域的 {@code materialId} <b>就是 ERP 物料 id</b>
 * （{@code md_material.erp_material_id}；ATP/MRP 取库存、展 BOM、查工单全按这个 id）。
 * 所以这里两个字段值相同，页面可以直接把 {@code materialId} 喂回 {@code /atp/check}。
 * <b>不能换成 {@code md_material.id}</b>：本地雪花 id 与 ERP id 不同，喂回去只会查不到库存，
 * 表现为「仓库明明有货，结论却是窗口内给不出」。
 *
 * <p>{@code mapped=false} 表示 md_material 里没有这条（ERP 新物料还没同步），页面要禁用「算交期」。
 */
@Data
public class SalesOpenItemView {

    /** ERP 销售订单明细 id（写回时用它，不是 MES 的任何 id） */
    private Long itemId;

    private String orderNo;

    /** ERP 物料 id（= md_material.erp_material_id） */
    private Long erpMaterialId;

    /** MES 全域物料 id = ERP 物料 id（可直接传给 /atp/check）；物料未同步时仍是 ERP id，但 mapped=false */
    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    private BigDecimal openQty;

    /** 客户要求日（ERP 侧已做「行交期为空退订单日期」兜底） */
    private LocalDate deliveryDate;

    /** 交期是否由订单日期兜底得来 */
    private Boolean dateFallback;

    /** 已承诺的交付日；为空表示尚未承诺 */
    private LocalDate promisedDate;

    private String customerName;

    private BigDecimal price;

    /** 物料是否已在 MES 同步（false = 不能用 ATP 算这行） */
    private Boolean mapped;
}
