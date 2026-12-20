package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 一行承诺结论。
 *
 * <p>{@code promiseDate} 永远是最早能给的日子（不是「能/不能」布尔）——销售要的是一个日期；
 * 给不出时 null + {@code feasible=false} + {@code binding=BEYOND_HORIZON}。
 */
@Data
public class AtpLineResult {

    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    private BigDecimal qty;

    private LocalDate requestDate;

    private LocalDate promiseDate;

    private boolean feasible;

    /** 承诺日不晚于期望日 */
    private boolean onTime;

    /** DUE_DATE_OK / STOCK / MATERIAL / CAPACITY / BEYOND_HORIZON */
    private String binding;

    /** 一句话说明「为什么是这个日期」，可带单号与资源组 */
    private String bindingDetail;

    private AtpDetail atp;

    private CtpDetail ctp;

    /** 没有日期、因此不参与承诺的供给（在途 / 工单），必须点名 */
    private List<UndatedSupply> undatedSupply = new ArrayList<>();

    /** 材料侧的可疑点（提前期未维护等），不阻断但要让人看见 */
    private List<String> materialWarnings = new ArrayList<>();

    private List<String> notes = new ArrayList<>();
}
