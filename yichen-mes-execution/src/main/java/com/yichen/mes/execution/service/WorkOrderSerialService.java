package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.WorkOrderSerialSummary;
import com.yichen.mes.execution.dto.WorkOrderSerialView;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.entity.WorkOrderSerial;
import com.yichen.mes.execution.mapper.WorkOrderSerialMapper;
import com.yichen.mes.execution.support.SerialNos;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 完工序列号的校验、留痕与读取（M66）。
 *
 * <p>三条铁律（设计见 {@code docs/serial-production-design.md}）：
 * ① <b>只对 tracking = SERIAL 的物料生效</b>，其它物料传了号一律忽略（与 ERP 侧一致）；
 * ② <b>号数必须等于本次完工合格数</b>，且校验发生在工单状态变更之前——完工一旦落定，
 * 倒冲缺口、谱系、outbox 全跟着走，此时被 ERP 拒就成了「工单已完工、库存没入」的半截状态；
 * ③ <b>本表只是留痕</b>，件在哪、卖没卖，由 ERP 从库存流水派生，这里不存状态。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkOrderSerialService {

    private final WorkOrderSerialMapper serialMapper;
    private final MaterialMapper materialMapper;

    /**
     * 校验并返回本次要送 ERP 的序列号（不落库）。
     *
     * @param order 已通过完工前置校验（工序未完成、倒冲缺口等）的工单
     * @param raw   前端/接口传入的原始串，可为空
     * @return 序列号列表；空列表表示「不涉及序列号」（物料不按号管理 / 镜像缺失）
     */
    public List<String> resolve(WorkOrder order, String raw) {
        Material material = materialOf(order.getProductMaterialId());
        String tracking = material == null ? null : material.getTracking();
        List<String> parsed = SerialNos.parse(raw);

        if (!"SERIAL".equals(tracking)) {
            if (!parsed.isEmpty()) {
                // 与 ERP 同款：非序列号物料传了号不落库、不阻断，只留日志——用户可能是在给还没改成 SERIAL 的物料提前填
                log.warn("工单 {} 产出物料 {} 的追踪方式为 {}，忽略传入的 {} 个序列号",
                        order.getDocNo(), order.getProductMaterialId(),
                        tracking == null ? "未知（镜像缺失）" : tracking, parsed.size());
            }
            return List.of();
        }

        int expected = wholeQty(order);
        if (parsed.isEmpty()) {
            throw new BusinessException(ErrorCode.SERIAL_REQUIRED,
                    "物料「" + materialName(material) + "」按序列号管理，本次完工 " + expected
                            + " 台，请填写 " + expected + " 个序列号");
        }
        for (String sn : parsed) {
            if (sn.length() > SerialNos.MAX_LENGTH) {
                throw new BusinessException(ErrorCode.SERIAL_INVALID,
                        "序列号「" + abbreviate(sn) + "」超过 " + SerialNos.MAX_LENGTH + " 个字符");
            }
        }
        List<String> dup = SerialNos.duplicates(parsed);
        if (!dup.isEmpty()) {
            throw new BusinessException(ErrorCode.SERIAL_DUPLICATED,
                    "序列号 " + String.join("、", dup) + " 在本次填写中重复出现");
        }
        if (parsed.size() != expected) {
            throw new BusinessException(ErrorCode.SERIAL_QTY_MISMATCH,
                    "序列号个数 " + parsed.size() + " 与本次完工数量 " + expected
                            + " 不一致（按序列号管理的物料必须逐台给号）");
        }
        assertNotReportedBefore(order, parsed);
        return parsed;
    }

    /** 落留痕（与完工同一事务；失败整单回滚，不留「工单已完工、号没记住」） */
    public void record(WorkOrder order, List<String> serialNos, String materialCode) {
        if (serialNos.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        for (String sn : serialNos) {
            WorkOrderSerial row = new WorkOrderSerial();
            row.setWorkOrderId(order.getId());
            row.setWorkOrderNo(order.getDocNo());
            row.setMaterialId(order.getProductMaterialId());
            row.setMaterialCode(materialCode);
            row.setSerialNo(sn);
            row.setReportedAt(now);
            serialMapper.insert(row);
        }
    }

    /** 工单序列号汇总：前端一个请求拿到「要不要填 / 填几个 / 已填什么」 */
    public WorkOrderSerialSummary summary(WorkOrder order) {
        Material material = materialOf(order.getProductMaterialId());
        String tracking = material == null ? null : material.getTracking();
        WorkOrderSerialSummary summary = new WorkOrderSerialSummary();
        summary.setTracking(tracking);
        summary.setRequired("SERIAL".equals(tracking));
        summary.setExpectedQty(wholeQty(order));
        summary.setSerialNos(list(order.getId()));
        return summary;
    }

    /** 本单已申报的号（工单详情用） */
    public List<WorkOrderSerialView> list(Long workOrderId) {
        List<WorkOrderSerialView> views = new ArrayList<>();
        for (WorkOrderSerial row : serialMapper.selectList(Wrappers.<WorkOrderSerial>lambdaQuery()
                .eq(WorkOrderSerial::getWorkOrderId, workOrderId)
                .orderByAsc(WorkOrderSerial::getReportedAt)
                .orderByAsc(WorkOrderSerial::getId))) {
            WorkOrderSerialView v = new WorkOrderSerialView();
            v.setSerialNo(row.getSerialNo());
            v.setReportedAt(row.getReportedAt());
            views.add(v);
        }
        return views;
    }

    /** 本单已申报的号拼成逗号串（写 outbox payload 用）；没有则 null */
    public String serialNosOf(Long workOrderId) {
        List<String> nos = new ArrayList<>();
        for (WorkOrderSerial row : serialMapper.selectList(Wrappers.<WorkOrderSerial>lambdaQuery()
                .eq(WorkOrderSerial::getWorkOrderId, workOrderId)
                .orderByAsc(WorkOrderSerial::getId))) {
            nos.add(row.getSerialNo());
        }
        return SerialNos.join(nos);
    }

    /** 产出物料的编码（留痕表冗余一份，工单详情不必再查主数据） */
    public String materialCodeOf(Long erpMaterialId) {
        Material material = materialOf(erpMaterialId);
        return material == null ? null : material.getCode();
    }

    // ---------------------------------------------------------------- 内部

    private void assertNotReportedBefore(WorkOrder order, List<String> serialNos) {
        List<WorkOrderSerial> existing = serialMapper.selectList(Wrappers.<WorkOrderSerial>lambdaQuery()
                .eq(WorkOrderSerial::getMaterialId, order.getProductMaterialId())
                .in(WorkOrderSerial::getSerialNo, serialNos));
        if (existing.isEmpty()) {
            return;
        }
        WorkOrderSerial hit = existing.get(0);
        throw new BusinessException(ErrorCode.SERIAL_DUPLICATED,
                "序列号 " + hit.getSerialNo() + " 已在工单 " + hit.getWorkOrderNo()
                        + " 申报过，同一台设备不能报两次");
    }

    private Material materialOf(Long erpMaterialId) {
        if (erpMaterialId == null) {
            return null;
        }
        return materialMapper.selectOne(Wrappers.<Material>lambdaQuery()
                .eq(Material::getErpMaterialId, erpMaterialId).last("LIMIT 1"));
    }

    private String materialName(Material material) {
        if (material == null) {
            return "";
        }
        return StringUtils.hasText(material.getName()) ? material.getName() : material.getCode();
    }

    /**
     * 完工合格数的整数形式。
     *
     * <p>用 {@code intValueExact} 而不是 {@code intValue}：后者会把 3.5 静默截成 3，
     * 而「按序列号管理的物料报出 3.5 台」本身就该报错（一台一个号，没有半台）。
     */
    private int wholeQty(WorkOrder order) {
        BigDecimal qty = order.getProducedQty();
        if (qty == null || qty.signum() <= 0) {
            return 0;
        }
        try {
            return qty.stripTrailingZeros().intValueExact();
        } catch (ArithmeticException e) {
            throw new BusinessException(ErrorCode.SERIAL_INVALID,
                    "按序列号管理的物料报工数量必须是整数，当前完工数量为 "
                            + qty.stripTrailingZeros().toPlainString());
        }
    }

    private String abbreviate(String sn) {
        return sn.length() <= 32 ? sn : sn.substring(0, 32) + "…";
    }
}
