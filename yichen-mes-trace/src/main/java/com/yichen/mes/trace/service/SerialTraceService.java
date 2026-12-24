package com.yichen.mes.trace.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.MaterialReturnLine;
import com.yichen.mes.execution.entity.MaterialScrapLine;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.entity.WorkOrderSerial;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.mapper.MaterialReturnLineMapper;
import com.yichen.mes.execution.mapper.MaterialScrapLineMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.mapper.WorkOrderSerialMapper;
import com.yichen.mes.execution.support.SerialNos;
import com.yichen.mes.trace.dto.SerialTraceView;
import com.yichen.mes.trace.dto.WorkOrderSerialTrace;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 序列号追溯（M67，设计 D5）：一条链两头都能查，粒度写明「同工单关联」。
 *
 * <p><b>为什么不做到件</b>（Q6）：MES 的报工只记「这道工序做了几件」，不记「这一件装了哪几个料」。
 * 要做到件就得改报工行结构 + 前端逐件扫码，那是装配管理的范围。所以这里只回答
 * 「这张工单领了哪几个料号、产出了哪几个成品号」，件级链路（谁供的、卖给谁）指向 ERP。
 */
@Service
@RequiredArgsConstructor
public class SerialTraceService {

    private static final String ERP_HINT = "件级链路（供应商、客户、当前所在仓库）在 ERP 的序列号档案里查：/base/serials 搜索该号";

    private final WorkOrderSerialMapper orderSerialMapper;
    private final WorkOrderMapper workOrderMapper;
    private final MaterialIssueMapper issueMapper;
    private final MaterialIssueLineMapper issueLineMapper;
    private final MaterialReturnLineMapper returnLineMapper;
    private final MaterialScrapLineMapper scrapLineMapper;
    private final MaterialMapper materialMapper;

    /** 按号查：这件是产出还是用料，两头都给出 */
    public SerialTraceView bySerial(String serialNo) {
        String serial = StringUtils.hasText(serialNo) ? serialNo.trim() : null;
        if (serial == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "序列号不能为空");
        }

        SerialTraceView view = new SerialTraceView();
        view.setSerialNo(serial);
        view.setErpTraceHint(ERP_HINT);

        // ① 作为产出：MES 报工给过号
        WorkOrderSerial produced = orderSerialMapper.selectOne(Wrappers.<WorkOrderSerial>lambdaQuery()
                .eq(WorkOrderSerial::getSerialNo, serial)
                .last("LIMIT 1"));
        if (produced != null) {
            WorkOrder order = workOrderMapper.selectById(produced.getWorkOrderId());
            view.setProducedByWorkOrderNo(produced.getWorkOrderNo());
            view.setProducedMaterialCode(produced.getMaterialCode());
            view.setMaterialCode(produced.getMaterialCode());
            view.setProducedAt(produced.getReportedAt());
            if (order != null) {
                view.setPlanQty(order.getPlanQty());
                List<WorkOrderSerial> siblings = serialsOf(order.getId());
                view.setSiblingSerials(siblings.stream()
                        .map(WorkOrderSerial::getSerialNo)
                        .filter(no -> !no.equals(serial))
                        .toList());
                view.setSerialGap(gap(order, siblings.size()));
                // 同一工单领用的料号 = 这台成品的原料号（这是 MES 能给出的最强口径）
                view.setPeerComponentSerials(componentSerialsOf(order.getId()));
            }
        }

        // ② 作为用料：被哪张领料单领走
        MaterialIssueLine issueLine = findIssueLineBySerial(serial);
        if (issueLine != null) {
            MaterialIssue issue = issueMapper.selectById(issueLine.getIssueId());
            if (issue != null) {
                view.setIssuedByDocNo(issue.getDocNo());
                view.setIssuedAt(issue.getIssueTime());
                view.setIssuedByWorkOrderNo(issue.getWorkOrderDocNo());
                if (view.getMaterialCode() == null) {
                    view.setMaterialCode(issueLine.getMaterialCode());
                }
            }
        }

        if (produced == null && issueLine == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND,
                    "序列号「" + serial + "」在 MES 没有记录（既不是本厂报工的成品号，也没被领料单领过）；"
                            + "件级信息请到 ERP 序列号档案查");
        }
        return view;
    }

    /** 按工单查：两列（领用料号 / 报工成品号）+ 缺口 */
    public WorkOrderSerialTrace byWorkOrder(String docNo) {
        WorkOrder order = workOrderMapper.selectOne(Wrappers.<WorkOrder>lambdaQuery()
                .eq(WorkOrder::getDocNo, docNo)
                .last("LIMIT 1"));
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单 " + docNo + " 不存在");
        }

        WorkOrderSerialTrace trace = new WorkOrderSerialTrace();
        trace.setWorkOrderId(order.getId());
        trace.setWorkOrderDocNo(order.getDocNo());
        trace.setPlanQty(order.getPlanQty());
        trace.setProducedQty(order.getProducedQty());
        trace.setErpTraceHint(ERP_HINT);
        // 工单上的 productMaterialId 是 ERP 物料 id，与全局口径一致（不是 md_material 本地主键）
        Material product = order.getProductMaterialId() == null ? null
                : materialMapper.selectOne(Wrappers.<Material>lambdaQuery()
                        .eq(Material::getErpMaterialId, order.getProductMaterialId())
                        .last("LIMIT 1"));
        trace.setProductMaterialCode(product == null ? null : product.getCode());

        List<WorkOrderSerial> serials = serialsOf(order.getId());
        trace.setSerialCount(serials.size());
        trace.setSerialGap(gap(order, serials.size()));
        for (WorkOrderSerial serial : serials) {
            WorkOrderSerialTrace.ProductSerial row = new WorkOrderSerialTrace.ProductSerial();
            row.setSerialNo(serial.getSerialNo());
            row.setReportedAt(serial.getReportedAt());
            trace.getProductSerials().add(row);
        }

        // 只列「登记过号」的领料行：没记号的历史行列出来只会让人以为追溯断了
        List<MaterialIssue> issues = issueMapper.selectList(Wrappers.<MaterialIssue>lambdaQuery()
                .eq(MaterialIssue::getWorkOrderId, order.getId())
                .ne(MaterialIssue::getStatus, "CANCELED")
                .orderByAsc(MaterialIssue::getId));
        for (MaterialIssue issue : issues) {
            List<MaterialIssueLine> lines = issueLineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                    .eq(MaterialIssueLine::getIssueId, issue.getId())
                    .orderByAsc(MaterialIssueLine::getLineNo));
            for (MaterialIssueLine line : lines) {
                if (!StringUtils.hasText(line.getSerialNos())) {
                    continue;
                }
                WorkOrderSerialTrace.IssueSerial row = new WorkOrderSerialTrace.IssueSerial();
                row.setIssueDocNo(issue.getDocNo());
                row.setIssueTime(issue.getIssueTime());
                row.setMaterialCode(line.getMaterialCode());
                row.setIssueQty(line.getIssueQty());
                row.setSerialNos(SerialNos.parse(line.getSerialNos()));
                row.setReturnedOrScrapped(touchedSerials(line.getId()));
                trace.getIssueSerials().add(row);
            }
        }
        return trace;
    }

    // ---------------------------------------------------------------- 内部

    private List<WorkOrderSerial> serialsOf(Long workOrderId) {
        return orderSerialMapper.selectList(Wrappers.<WorkOrderSerial>lambdaQuery()
                .eq(WorkOrderSerial::getWorkOrderId, workOrderId)
                .orderByAsc(WorkOrderSerial::getReportedAt));
    }

    /** 缺口 = 已报工合格数 − 已采号个数（坑：负数意味着号比件多，一定是数据错，也照实报出来） */
    private BigDecimal gap(WorkOrder order, int serialCount) {
        BigDecimal produced = order.getProducedQty() == null ? BigDecimal.ZERO : order.getProducedQty();
        return produced.subtract(BigDecimal.valueOf(serialCount));
    }

    /** 该工单所有领料行登记过的号（去重、保持出现顺序） */
    private List<String> componentSerialsOf(Long workOrderId) {
        List<MaterialIssue> issues = issueMapper.selectList(Wrappers.<MaterialIssue>lambdaQuery()
                .eq(MaterialIssue::getWorkOrderId, workOrderId)
                .ne(MaterialIssue::getStatus, "CANCELED"));
        if (issues.isEmpty()) {
            return List.of();
        }
        Set<Long> ids = new LinkedHashSet<>(issues.stream().map(MaterialIssue::getId).toList());
        List<MaterialIssueLine> lines = issueLineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                .in(MaterialIssueLine::getIssueId, ids)
                .orderByAsc(MaterialIssueLine::getLineNo));
        Set<String> result = new LinkedHashSet<>();
        for (MaterialIssueLine line : lines) {
            result.addAll(SerialNos.parse(line.getSerialNos()));
        }
        return new ArrayList<>(result);
    }

    /**
     * 找「领过这个号」的领料行。
     *
     * <p>精确匹配而不是 LIKE '%号%'：SN-1 会被 SN-10 的前缀命中（假阳性比查不到更难排查）。
     * 前后补逗号做全等，号里本身不含逗号（SerialNos 用逗号拼）。
     */
    private MaterialIssueLine findIssueLineBySerial(String serial) {
        List<MaterialIssueLine> hits = issueLineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                .apply("',' || serial_nos || ',' LIKE {0}", "%," + serial + ",%")
                .orderByDesc(MaterialIssueLine::getId)
                .last("LIMIT 1"));
        return hits.isEmpty() ? null : hits.get(0);
    }

    /** 该领料行已退/已废的号（退废过的号不能再动，页面要能看出来） */
    private List<String> touchedSerials(Long issueLineId) {
        Set<String> result = new LinkedHashSet<>();
        for (MaterialReturnLine line : returnLineMapper.selectList(Wrappers.<MaterialReturnLine>lambdaQuery()
                .eq(MaterialReturnLine::getIssueLineId, issueLineId))) {
            result.addAll(SerialNos.parse(line.getSerialNos()));
        }
        for (MaterialScrapLine line : scrapLineMapper.selectList(Wrappers.<MaterialScrapLine>lambdaQuery()
                .eq(MaterialScrapLine::getIssueLineId, issueLineId))) {
            result.addAll(SerialNos.parse(line.getSerialNos()));
        }
        return new ArrayList<>(result);
    }
}
