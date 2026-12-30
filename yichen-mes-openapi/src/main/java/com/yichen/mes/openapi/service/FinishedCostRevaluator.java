package com.yichen.mes.openapi.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.WorkOrderLaborCostCalculator;
import com.yichen.mes.execution.service.WorkOrderMaterialCostCalculator;
import com.yichen.mes.execution.service.WorkOrderOverheadCalculator;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpCostAdjustRequest;
import com.yichen.mes.openapi.dto.ErpCostAdjustResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;

/**
 * 产成品成本重估（M22-B）：把「按默认价暂估入库」的成品纠正到工单实际材料成本。
 *
 * <p>为什么要有这一步：M22-A 的降级路径只是「不把成本打成 0」，暂估价本身仍然是错的。
 * 领料成本事后补齐后若不纠正，材料成本链在最后一步断着，成品成本永远停在默认价。
 *
 * <p>三个边界都是刻意的：
 * <ul>
 *   <li><b>只在 {@code finished_cost_amount} 为空时自动重估</b>：算准过一次就不再自动改，
 *       否则每来一笔退料都重估一遍，成本会随补料节奏来回跳；要改走手工接口。</li>
 *   <li><b>净额不完整就一个字都不发</b>：半截账比暂估更危险——账面有成本、实际少算几行，没人会发现。</li>
 *   <li><b>自动触发失败只 WARN</b>：重估是收尾动作，不能因为 ERP 暂时不可用就把领料投递也拖成失败。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FinishedCostRevaluator {

    /** ERP 的 ErrorCode.NOT_FOUND（这里的语义是「这张工单没有完工入库流水」） */
    private static final int ERP_NOT_FOUND = 10004;

    /** 与 ERP 的 MIN_DIFF 同口径 */
    private static final BigDecimal AMOUNT_TOLERANCE = new BigDecimal("0.01");

    private final WorkOrderMapper workOrderMapper;
    private final WorkOrderMaterialCostCalculator costCalculator;
    private final WorkOrderLaborCostCalculator laborCostCalculator;
    private final WorkOrderOverheadCalculator overheadCostCalculator;
    private final ErpOpenApiClient client;
    private final ErpIntegrationProperties properties;

    /** 重估结果：revalued=false 时 message 说明原因，供前端提示与日志核对 */
    public record Result(boolean revalued, String docNo, BigDecimal amount,
                         BigDecimal diffAmount, boolean skipped, String message) {
        static Result skipped(String message) {
            return new Result(false, null, null, null, false, message);
        }
    }

    /**
     * 手工触发：管理端对单张工单要求重估。
     * 前置条件不满足时直接抛业务异常（用户点按钮需要知道为什么不行）。
     */
    public Result revalue(Long workOrderId) {
        WorkOrder order = workOrderMapper.selectById(workOrderId);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (!"COMPLETED".equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.WORK_ORDER_STATUS_ERROR,
                    "工单 " + order.getDocNo() + " 未完工，暂时没有完工入库成本可重估");
        }
        Amounts amounts = amounts(order);
        BigDecimal target = amounts.total();
        // M22-C-1：人工进来后「已归集」不再是终态——补报工时会改变目标金额。
        // 只有「目标金额与已落定金额一致」才没有重估的必要，金额不同就该再调一次账
        if (order.getFinishedCostAmount() != null
                && order.getFinishedCostAmount().compareTo(target) == 0) {
            throw new BusinessException(ErrorCode.WORK_ORDER_STATUS_ERROR,
                    "工单 " + order.getDocNo() + " 的成品成本已与当前归集一致（"
                            + target.stripTrailingZeros().toPlainString() + "），无需重估");
        }
        return doRevalue(order, amounts);
    }

    /**
     * M125 批量收口用：不判「金额是否已一致」，只要成本算得齐就按当前归集推一次。
     *
     * <p>与 {@link #revalue(Long)} 的区别只有一个：金额一致时它<b>也</b>发请求——
     * ERP 在「目标金额一致（SKIPPED）」分支里同样会把材料/人工/费用三列回填到入库流水，
     * 这正是「金额对了但分项空」那批工单唯一的修复通道。
     */
    public Result push(WorkOrder order) {
        WorkOrderMaterialCostCalculator.Result cost = costCalculator.evaluate(order);
        if (!cost.complete()) {
            return Result.skipped(cost.note());
        }
        return doRevalue(order, amountsOf(cost, laborCostCalculator.evaluate(order)));
    }

    /** 目标成本（材料+人工+费用）；材料不完整时返回 null（调用方据此判 SKIP） */
    public BigDecimal targetAmount(WorkOrder order) {
        WorkOrderMaterialCostCalculator.Result cost = costCalculator.evaluate(order);
        if (!cost.complete()) {
            return null;
        }
        return amountsOf(cost, laborCostCalculator.evaluate(order)).total();
    }

    /** 三个分项；total 是参与 ERP 计算的总额（C-3：分项只用于单据留痕） */
    private record Amounts(BigDecimal material, BigDecimal labor, BigDecimal overhead) {

        BigDecimal total() {
            return material.add(labor).add(overhead);
        }
    }

    /**
     * 目标成本 = 材料 + 人工 + 制造费用（M22-C 三项）。
     *
     * <p>材料不完整就没有目标：半截材料金额算出来的总额会把已入账成本改小。
     * 人工与费用缺失（0）不算不完整，正好对应「只有料没有工时」或「没配附加率」的真实工单。
     */
    private Amounts amounts(WorkOrder order) {
        WorkOrderMaterialCostCalculator.Result cost = costCalculator.evaluate(order);
        if (!cost.complete()) {
            throw new BusinessException(ErrorCode.WORK_ORDER_STATUS_ERROR, cost.note());
        }
        return amountsOf(cost, laborCostCalculator.evaluate(order));
    }

    /** 材料 + 人工 + 费用：重估必须带上全部三项，只传材料会把已经入账的人工与费用冲掉 */
    private Amounts amountsOf(WorkOrderMaterialCostCalculator.Result cost,
                              WorkOrderLaborCostCalculator.Result labor) {
        BigDecimal material = cost.netAmount() == null ? BigDecimal.ZERO : cost.netAmount();
        BigDecimal laborAmount = labor.amount() == null ? BigDecimal.ZERO : labor.amount();
        WorkOrderOverheadCalculator.Result overheadResult = overheadCostCalculator.evaluate(laborAmount);
        BigDecimal overhead = overheadResult.amount() == null ? BigDecimal.ZERO : overheadResult.amount();
        return new Amounts(material, laborAmount, overhead);
    }

    /**
     * 自动触发（领料/退料成本回写之后调用）：条件不足就静默跳过，任何异常只 WARN。
     * 用单号而不是 id：Outbox 载荷里带的是单号。
     */
    public Result tryAutoRevalue(String workOrderDocNo) {
        if (!StringUtils.hasText(workOrderDocNo)) {
            return Result.skipped("未提供工单号");
        }
        try {
            WorkOrder order = workOrderMapper.selectOne(Wrappers.<WorkOrder>lambdaQuery()
                    .eq(WorkOrder::getDocNo, workOrderDocNo.trim())
                    .last("LIMIT 1"));
            if (order == null) {
                return Result.skipped("工单 " + workOrderDocNo + " 不存在");
            }
            if (!"COMPLETED".equals(order.getStatus())) {
                return Result.skipped("工单 " + workOrderDocNo + " 未完工，无需重估");
            }
            // M125：判据必须与手工入口 revalue(id) 同构——「金额一致」才没有重估的必要。
            // 原来只判 finished_cost_amount 是否非空，而 ERP 暂估入库就会把 newAmount 回填成它，
            // 于是「完工时成本 pending、事后成本补齐」的工单从此再也不会自动重估（真机 64/71 笔
            // 完工入库因此永远没有材料分项）。金额没变时仍跳过：分项缺失由批量收口处理，不在这里刷噪音。
            WorkOrderMaterialCostCalculator.Result cost = costCalculator.evaluate(order);
            if (!cost.complete()) {
                return Result.skipped(cost.note());
            }
            BigDecimal target = amountsOf(cost, laborCostCalculator.evaluate(order)).total();
            if (order.getFinishedCostAmount() != null
                    && order.getFinishedCostAmount().subtract(target).abs().compareTo(AMOUNT_TOLERANCE) < 0) {
                return Result.skipped("工单 " + workOrderDocNo + " 成品成本已与当前归集一致");
            }
            // 自动重估同样按「材料 + 人工 + 费用」定价，否则会把已入账的人工与费用冲掉
            return doRevalue(order, amountsOf(cost, laborCostCalculator.evaluate(order)));
        } catch (Exception e) {
            // 重估是收尾动作：失败不能反向拖累领料成本回写与 outbox 投递
            log.warn("工单 {} 自动成本重估失败（可稍后手工触发）：{}", workOrderDocNo, e.getMessage(), e);
            return Result.skipped("重估失败：" + e.getMessage());
        }
    }

    private Result doRevalue(WorkOrder order, Amounts amounts) {
        BigDecimal amount = amounts.total();
        if (!properties.isEnabled()) {
            return Result.skipped("未启用 ERP 集成，无法重估");
        }
        ErpCostAdjustRequest request = new ErpCostAdjustRequest();
        // 幂等键带金额：金额变了是另一件事，ERP 侧会再调一次（这本就是允许的语义）
        request.setIdempotencyKey("CA:" + order.getDocNo() + ":"
                + amount.stripTrailingZeros().toPlainString());
        request.setWorkOrderNo(order.getDocNo());
        // C-3：总额走 targetAmount，分项只用于 ERP 单据留痕（差额永远按总额算）
        request.setTargetAmount(amount);
        request.setMaterialCostAmount(amounts.material());
        request.setLaborCostAmount(amounts.labor());
        request.setOverheadCostAmount(amounts.overhead());

        ErpCostAdjustResponse response;
        try {
            response = client.adjustCost(request);
        } catch (ErpCallException e) {
            // ERP 说「这张工单没有完工入库流水」时是「无货可补」而不是系统故障：映射成 ERP_DATA_NOT_FOUND，
            // 让批量收口能把它归 SKIP（去查事件投递），不至于混在 FAIL 里让人反复重试。
            ErrorCode errorCode = e.getCode() == ERP_NOT_FOUND
                    ? ErrorCode.ERP_DATA_NOT_FOUND : ErrorCode.SYSTEM_ERROR;
            throw new BusinessException(errorCode, "ERP 成本重估失败：" + e.getMessage());
        }

        // 落定金额 = ERP 的 newAmount（目标金额）；skipped 表示金额本来就一致，同样算落定
        BigDecimal settled = response.getNewAmount() == null ? amount : response.getNewAmount();
        workOrderMapper.update(null, Wrappers.<WorkOrder>lambdaUpdate()
                .set(WorkOrder::getFinishedCostAmount, settled)
                .eq(WorkOrder::getId, order.getId()));

        log.info("工单 {} 成本重估完成：docNo={}, 金额 {} → {}, 差额 {}, skipped={}",
                order.getDocNo(), response.getDocNo(), response.getOldAmount(), settled,
                response.getDiffAmount(), response.isSkipped());
        return new Result(true, response.getDocNo(), settled, response.getDiffAmount(),
                response.isSkipped(),
                response.isSkipped()
                        ? "金额与已入账一致，无需调整（" + response.getSkippedReason() + "）"
                        : "已重估到 " + settled.stripTrailingZeros().toPlainString());
    }
}
