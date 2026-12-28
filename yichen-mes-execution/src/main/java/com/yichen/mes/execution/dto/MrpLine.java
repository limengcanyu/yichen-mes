package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * MRP 需求的一行，唯一键 = {@code (materialId, earliestDate)}（M24-E 起按需求日拆行）。
 *
 * <p>拆行的原因：供给按物料汇总、需求按日期分布，合并成一行会让「落单后生成的工单」抵减
 * 该物料的<b>全部</b>需求，远期缺口被凭空抹掉。
 *
 * <p>{@code minLevel} = 该物料在展开树上的最浅层级：0 = 直接来自销售订单的顶层物料，
 * 1 = 成品的一级组件，以此类推。同一物料出现在多条路径时只留至多 3 条代表路径，避免页面被撑爆。
 */
@Data
public class MrpLine {

    /** ERP 物料 id（= MES erpMaterialId） */
    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    /** 毛需求数量（已含各层损耗，逐层累乘） */
    private BigDecimal demandQty = BigDecimal.ZERO;

    /** 在展开树上的最浅层级（0 = 顶层） */
    private Integer minLevel;

    /**
     * 需求日 = 来源销售订单行的交期（同一 (物料, 交期) 合并成一行）。
     *
     * <p>M24-E 起它是<b>行标识的一部分</b>，不只是展示字段：供给按它做时间分档抵减，
     * 落单围栏按它判断是否在围栏内。null = 销售行没有交期，排在所有有日期行之后，
     * 落单时会因 {@code MISSING_DUE_DATE} 被跳过。
     */
    private LocalDate earliestDate;

    /** 来源销售订单号（去重，全部保留） */
    private List<String> orderNos = new ArrayList<>();

    /** 自制件的生效 BOM（BUY 行为空） */
    private Long bomId;

    /** 自制件的工艺路线（BOM 绑定优先） */
    private Long routingId;

    /** 代表性展开路径（至多 3 条） */
    private List<String> paths = new ArrayList<>();

    // ---------------- 净需求（M24-B） ----------------

    /**
     * <b>本行可用的</b>现库存余额（不是该物料总库存）。
     *
     * <p>M24-E 起供给按需求日升序逐行消耗，同一物料的多行会显示递减的余额：
     * 库存 100、12-22 需 30、12-30 需 50 时，两行分别显示 100 与 70（SAP MD04 的逐行可用量口径）。
     * 三列（库存/在制/已计划）相加 = {@link #supplyQty}。null = 库存未知，不能当 0。
     */
    private BigDecimal stockQty;

    /**
     * <b>本行可用的</b>采购在途余额（仅采购件有值；自制件恒为 null，不是 0）。
     *
     * <p>M24-F 起 = 无日期在途 + 到货日不晚于本行的有日期在途。两者必须相加：
     * 只取无日期部分会让「按交期分档命中本行」的在途在页面上显示成 0（净需求算对、列看着像错）。
     */
    private BigDecimal inTransitQty;

    /**
     * 本行<b>之后</b>才到的采购在途剩余量（M24-F，仅采购件有值，只展示不参与净需求计算）。
     *
     * <p>为什么需要：分档后 12-24 行在途可能是 0（PO 12-27 才到），计划员看到「明明买了 2761 件」
     * 会去重复下单。null = 在途未分档（降级），不是 0——0 会被读成「确认没有晚到货」。
     */
    private BigDecimal laterSupplyQty;

    /**
     * <b>本行可用的</b>在制余量余额（仅自制件有值；只算已下达工单，plan − 完工 − 报废，下限 0）。
     *
     * <p>可用日取 {@code plan_end_time → due_time → 无}：只有可用日不晚于本行需求日的工单才计入，
     * 12-30 才完工的 50 件不会抵 12-22 的需求。
     */
    private BigDecimal wipQty;

    /**
     * <b>本行可用的</b>已计划量余额（仅自制件有值；M24-C）：{@code CREATED / SCHEDULED} 工单的余量，
     * 同样按可用日分档（M24-E）。
     *
     * <p>与 {@link #wipQty} 的状态集互斥（那边只算 {@code RELEASED / IN_PROGRESS / ON_HOLD}），
     * 语义对标 SAP 的「计划订单」与「生产订单」：都是已决定要做的量，成熟度不同。
     * 不加这一项，落单生成的草稿工单不进任何供给，净需求不会下降，人会反复落单。
     */
    private BigDecimal plannedQty;

    /**
     * 安全库存（M24-D，来自物料同步镜像，恒为数值，未设置为 0）。
     *
     * <p>它不是供给的一部分，而是<b>需求侧的加项</b>：{@code 净需求 = max(0, 毛需求 + 安全库存 − 供给)}。
     * 不设「未知」状态：物料没同步过来时 BOM 展不开，轮不到算这一项。
     *
     * <p><b>M24-E 起只在同一物料最早的那一行有值</b>，其余行为 0——每行都加会放大 N 倍。
     */
    private BigDecimal safetyStockQty = BigDecimal.ZERO;

    /** <b>本行可用</b>供给合计 = 库存 + 在途 / (库存 + 在制 + 已计划)；null = 供给未知（不含安全库存） */
    private BigDecimal supplyQty;

    /** 净需求 = max(0, 毛需求 + 安全库存 − 供给)；null = 未知（未知不能显示成 0 或毛需求） */
    private BigDecimal netQty;

    /** 未知原因：STOCK（库存未知）/ IN_TRANSIT（在途未知）；null = 已知 */
    private String unknownReason;

    // ---------------- 采购提前期偏移（M24-G） ----------------

    /**
     * 物料采购提前期天数（来自 ERP 物料主数据的同步镜像，原样回显）：<b>0 = 未维护</b>，不是当天到货。
     *
     * <p>仅采购件有值；自制件恒为 null（本段不做制造提前期，开工时机归 APS 倒排）。
     */
    private Integer leadTimeDays;

    /**
     * 建议下单日 = {@code 需求日 − 采购提前期}（仅采购件、且提前期 &gt; 0 且需求日非空时才有值）。
     *
     * <p>null = 算不出来（缺需求日 / 提前期未维护），<b>不要显示成需求日当天</b>——
     * 那会把「主数据没维护」伪装成「今天下单」。
     */
    private LocalDate suggestedOrderDate;

    /**
     * 下单时点三态：{@code OVERDUE} / {@code SOON}（今天起 3 天内）/ {@code NORMAL}。
     *
     * <p><b>只在「净需求 &gt; 0」时判定</b>：已满足与供给未知的行没有「今天要不要动手」这个问题，
     * 标红会出现「红了一片但都不用管」，也让统计卡与红色行数对不上。
     * 与 ERP 采购订单的 {@code deliveryStatus}（M12-D）同构，同一套阈值与同一个「今天」。
     */
    private String orderDateState;

    // ---------------- 批量取整（M115） ----------------

    /**
     * 最小起订量（ERP {@code base_material.min_order_qty} 的同步镜像，原样回显）：0 = 不设。
     *
     * <p>只对采购件有值；自制件恒为 null（生产批量是另一套字段，M115 不做）。
     */
    private BigDecimal minOrderQty;

    /** 整箱倍数（ERP {@code base_material.order_multiple} 的同步镜像，原样回显）：0 = 不取整 */
    private BigDecimal orderMultiple;

    /**
     * 建议下单量 = 净需求按批量参数取整后的量。
     *
     * <p>取整顺序：<b>先按倍数向上取整，再抬到最小起订量</b>——
     * 需求 37、MOQ 500、倍数 300 → 300 → 500；顺序反了会得 600（比供应商要求的还多）。
     *
     * <p><b>不写回 {@link #netQty}</b>：净需求是「缺口事实」，取整是「下单建议」，
     * 合并成一个数会让页面出现「净需求 500 而实际只缺 37」，也会让缺口行数统计失真。
     *
     * <p>null = 本行没有下单建议（供给未知 / 没缺口 / 自制件）。
     */
    private BigDecimal lotSizingQty;

    /** 是否被批量参数取整过（false = 未配置或正好整除，页面不显示「取整」标签） */
    private Boolean lotSizeRounded;

    /** 多下的量 = {@code lotSizingQty − netQty}（用户要能看出「这单是为凑整箱，不是需求涨了」） */
    private BigDecimal lotExcessQty;

    // ---------------- 生产批量（M117） ----------------

    /**
     * 最小生产量（ERP {@code base_material.min_production_qty} 的同步镜像，原样回显）：0 = 不设。
     *
     * <p>只对自制件有值；采购件恒为 null（采购批量是另一套字段，M115 已定「不复用」）。
     */
    private BigDecimal minProductionQty;

    /** 生产舍入倍数（ERP {@code base_material.production_rounding} 的同步镜像，原样回显）：0 = 不取整 */
    private BigDecimal productionRounding;
}
