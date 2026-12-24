package com.yichen.mes.trace.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 一张工单的序列号两列（M67）：领用的料号 + 报工的成品号 + 缺口 */
@Data
public class WorkOrderSerialTrace {

    private Long workOrderId;

    private String workOrderDocNo;

    private String productMaterialCode;

    private BigDecimal planQty;

    /** 已报工合格数（wo_order 口径） */
    private BigDecimal producedQty;

    /** 已采到的成品号个数 */
    private int serialCount;

    /** 缺口 = 已报工 − 已采号；>0 说明有件没给号，成本已进 ERP 但件级链路断 */
    private BigDecimal serialGap;

    /** 领用的料号（按领料单分组，只列登记过号的行） */
    private List<IssueSerial> issueSerials = new ArrayList<>();

    /** 报工的成品号 */
    private List<ProductSerial> productSerials = new ArrayList<>();

    private String erpTraceHint;

    @Data
    public static class IssueSerial {

        private String issueDocNo;

        private LocalDateTime issueTime;

        private String materialCode;

        private BigDecimal issueQty;

        private List<String> serialNos = new ArrayList<>();

        /** 该行已退 / 已报废的号（退废过的号不能再动，页面要能看出来） */
        private List<String> returnedOrScrapped = new ArrayList<>();
    }

    @Data
    public static class ProductSerial {

        private String serialNo;

        private LocalDateTime reportedAt;
    }
}
