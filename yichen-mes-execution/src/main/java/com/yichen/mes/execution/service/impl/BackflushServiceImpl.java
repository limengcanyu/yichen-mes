package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.base.dto.BomLineView;
import com.yichen.mes.base.entity.Bom;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.base.support.BomQty;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.entity.BackflushRecord;
import com.yichen.mes.execution.entity.ExceptionEvent;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.entity.WorkReport;
import com.yichen.mes.execution.mapper.BackflushRecordMapper;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.mapper.OperationTaskMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.mapper.WorkReportMapper;
import com.yichen.mes.execution.service.BackflushGapCalculator;
import com.yichen.mes.execution.service.BackflushService;
import com.yichen.mes.execution.service.ExceptionEventService;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.support.SerialIssueSupport;
import com.yichen.mes.execution.trace.BatchAllocation;
import com.yichen.mes.execution.trace.ErpBatchScope;
import com.yichen.mes.execution.trace.ErpBatchScopePort;
import com.yichen.mes.execution.trace.MaterialConsumePort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 倒冲实现：末工序报工提交后按产出扣料，扣减复用领料单链路（M7-B），本类只负责算量、选批、留痕。
 * <p>
 * 设计取舍：
 * - 不阻塞报工：失败/缺料只落 {@code wo_backflush} + 异常事件，报工与工单状态不受影响；
 * - 需求口径复用 {@link BomQty}，与领料建议、齐套校验同一公式；
 * - 累计封顶：已倒冲量从「BACKFLUSH 且 ISSUED 的领料行」实时求，避免重复扣料。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BackflushServiceImpl extends ServiceImpl<BackflushRecordMapper, BackflushRecord>
        implements BackflushService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private static final String DONE = "DONE";
    private static final String PARTIAL = "PARTIAL";
    private static final String FAILED = "FAILED";
    private static final String BACKFLUSH = "BACKFLUSH";
    private static final String ISSUED = "ISSUED";
    private static final String ACTIVE = "ACTIVE";
    /** 允许补领的工单状态：已下达、生产中、暂停（暂停多半就是缺料，补完恢复） */
    private static final Set<String> SUPPLEMENTABLE = Set.of("RELEASED", "IN_PROGRESS", "ON_HOLD");

    private final WorkReportMapper reportMapper;
    private final OperationTaskMapper taskMapper;
    private final WorkOrderMapper workOrderMapper;
    private final MaterialIssueMapper issueMapper;
    private final MaterialIssueLineMapper issueLineMapper;
    private final BomService bomService;
    private final WorkOrderService workOrderService;
    private final MaterialIssueService materialIssueService;
    private final MaterialConsumePort consumePort;
    private final ExceptionEventService exceptionEventService;
    private final BackflushGapCalculator gapCalculator;
    private final SerialIssueSupport serialIssueSupport;

    /**
     * M123：ERP 批次范围端口（trace 实现）。
     *
     * <p>倒冲不经过选批弹窗，旧逻辑直接按本地 FEFO 挑批——本地自造批次被挑中后，
     * ERP 那边根本没有这个桶，只能靠 M111 降级或变成死信。现在挑批前先问 ERP。
     * 懒解析原因同 {@code MaterialIssueServiceImpl}：实现方要落批次台账，构造期直连会成环。
     */
    private final ObjectProvider<ErpBatchScopePort> erpBatchScopePort;

    @Override
    public BackflushRecord run(Long reportId) {
        BackflushRecord existing = findByReport(reportId);
        if (existing != null && !FAILED.equals(existing.getStatus())) {
            return existing;
        }
        WorkReport report = reportId == null ? null : reportMapper.selectById(reportId);
        if (report == null || report.getQualifiedQty() == null
                || report.getQualifiedQty().compareTo(BigDecimal.ZERO) <= 0) {
            log.debug("倒冲跳过：报工 {} 不存在或合格数为 0", reportId);
            return existing;
        }
        OperationTask task = taskMapper.selectById(report.getOperationTaskId());
        WorkOrder order = task == null ? null : workOrderMapper.selectById(task.getWorkOrderId());
        if (task == null || order == null) {
            log.debug("倒冲跳过：报工 {} 的工序任务或工单不存在", reportId);
            return existing;
        }
        // 组件挂在哪道工序就在哪道工序扣；operation_seq 为空表示末工序投入（一期口径）
        int maxSeq = workOrderService.tasks(order.getId()).stream()
                .mapToInt(OperationTask::getSeq).max().orElse(task.getSeq());
        boolean lastOperation = task.getSeq() == maxSeq;

        Bom bom = resolveBom(order);
        if (bom == null) {
            log.debug("倒冲跳过：产品 {} 没有生效 BOM", order.getProductMaterialId());
            return existing;
        }
        if (!ACTIVE.equals(bom.getStatus())) {
            return fail(existing, order, task, report, "BACKFLUSH_FAILED",
                    "BOM " + bom.getCode() + " 已归档，不能倒冲");
        }
        List<BomLineView> backflushLines = bomService.detail(bom.getId()).getLines().stream()
                .filter(l -> ACTIVE.equals(l.getStatus()) && Boolean.TRUE.equals(l.getBackflush()))
                .filter(l -> matchesOperation(l.getOperationSeq(), task.getSeq(), lastOperation))
                .toList();
        if (backflushLines.isEmpty()) {
            // 正常路径：中间工序没有挂组件，或 BOM 没开倒冲——不建单也不落流水
            log.debug("倒冲跳过：工序 {}（末工序={}）在 BOM {} 上没有需要倒冲的组件",
                    task.getSeq(), lastOperation, bom.getCode());
            return existing;
        }

        // M67 D3：序列号物料必须人工挑号，倒冲无法替人决定「这台用了哪一件」——明确拒掉，不是缺料
        for (BomLineView line : backflushLines) {
            if (serialIssueSupport.isSerialManaged(line.getComponentMaterialId())) {
                return fail(existing, order, task, report, "BACKFLUSH_SERIAL_NOT_SUPPORTED",
                        "物料「" + label(line) + "」按序列号管理，不支持倒冲，请手工发料并选号");
            }
        }

        // M123：先问 ERP「这批组件在这个仓有哪些真桶」——倒冲没有人工选批环节，
        // 不问就只能拿本地自造批次硬推（真机 MB202612170002 的成因）
        ErpBatchScope scope = resolveErpBatchScope(backflushLines);

        Map<Long, BigDecimal> alreadyIssued = gapCalculator.netBackflushIssued(order.getId());
        List<MaterialIssueLineRequest> lines = new ArrayList<>();
        List<String> shortages = new ArrayList<>();
        for (BomLineView line : backflushLines) {
            BigDecimal totalDemand = BomQty.demand(line.getQtyPer(), line.getLossRate(),
                    order.getPlanQty(), bom.getBaseQty());
            BigDecimal roundDemand = BomQty.demand(line.getQtyPer(), line.getLossRate(),
                    report.getQualifiedQty(), bom.getBaseQty());
            BigDecimal cap = totalDemand.subtract(
                    alreadyIssued.getOrDefault(line.getComponentMaterialId(), BigDecimal.ZERO));
            if (cap.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal need = roundDemand.min(cap);
            if (need.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            // M123：ERP 可用量不够就整行不扣、直接报缺料。
            // 不让「先扣 14 再建单、由 assertErpBatchScope 抛 30002」发生：那条路会把整张倒冲单
            // 回滚成 BACKFLUSH_FAILED（"倒冲失败：…"），车间看到的是技术错误而不是「缺 6 件料」。
            if (erpInsufficient(scope, line.getComponentMaterialId(), need)) {
                String detail = erpShortageDetail(scope, line.getComponentMaterialId(), need, BigDecimal.ZERO);
                shortages.add(label(line) + " 需 " + plain(need) + detail);
                continue;
            }
            List<BatchAllocation> allocations = consumePort.allocate(line.getComponentMaterialId(), need, scope);
            BigDecimal allocated = allocations.stream()
                    .map(BatchAllocation::getQty).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (allocated.compareTo(need) < 0) {
                // M123：缺料文案要能让人一眼分清「ERP 真没货」还是「本地记着但 ERP 没桶」，
                // 否则车间补料补错方向（真机就是本地 80、ERP 14，补错等于继续错）
                String shortageDetail = erpShortageDetail(scope, line.getComponentMaterialId(), need, allocated);
                shortages.add(label(line) + " 需 " + plain(need) + " 实扣 " + plain(allocated)
                        + "（差 " + plain(need.subtract(allocated)) + "）" + shortageDetail);
            }
            boolean first = true;
            for (BatchAllocation allocation : allocations) {
                MaterialIssueLineRequest req = new MaterialIssueLineRequest();
                req.setMaterialId(line.getComponentMaterialId());
                req.setMaterialCode(line.getMaterialCode());
                // 需求只在本物料第一行登记一次，供领料单的累计超领校验使用
                req.setRequiredQty(first ? need : null);
                first = false;
                req.setIssueQty(allocation.getQty());
                req.setBatchId(allocation.getBatchId());
                req.setOperationTaskId(task.getId());
                lines.add(req);
            }
        }

        String shortageMsg = String.join("；", shortages);
        if (lines.isEmpty()) {
            return fail(existing, order, task, report, "BACKFLUSH_SHORTAGE",
                    "倒冲缺料：" + (shortageMsg.isEmpty() ? "没有可扣批次" : shortageMsg));
        }

        MaterialIssueDetail issued;
        try {
            MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
            request.setWorkOrderId(order.getId());
            request.setSourceTaskId(task.getId());
            request.setRemark("倒冲：报工 " + report.getDocNo() + "，合格 " + plain(report.getQualifiedQty()));
            request.setLines(lines);
            issued = materialIssueService.issueBackflush(request);
        } catch (Exception e) {
            log.warn("倒冲建单失败 reportId={}", reportId, e);
            return fail(existing, order, task, report, "BACKFLUSH_FAILED",
                    "倒冲失败：" + e.getMessage());
        }

        BackflushRecord record = saveRecord(existing, order, task, report, issued.getHeader().getId(),
                shortages.isEmpty() ? DONE : PARTIAL, shortageMsg);
        if (!shortages.isEmpty()) {
            openEvent(order.getId(), task.getId(), "BACKFLUSH_SHORTAGE",
                    "倒冲缺料：" + shortageMsg + "，工单 " + order.getDocNo());
        }
        return record;
    }

    /**
     * 差异补领：按「BOM 总需求 − 净投料」的差额再扣一次（M18 起净投料扣减退料量，
     * 因此退过料的 DONE 流水也会重新出现缺口，可以补回来）。
     * 与 {@link #run} 的区别是这里不按单次报工量算，只认「总需求 - 已倒冲」的差额，
     * 因此多张报工反复补领也不会突破 BOM 总需求。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public BackflushRecord supplement(Long id) {
        BackflushRecord record = id == null ? null : getById(id);
        if (record == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "倒冲流水不存在");
        }
        WorkReport report = record.getReportId() == null ? null : reportMapper.selectById(record.getReportId());
        OperationTask task = record.getTaskId() == null ? null : taskMapper.selectById(record.getTaskId());
        WorkOrder order = record.getWorkOrderId() == null ? null : workOrderMapper.selectById(record.getWorkOrderId());
        if (report == null || task == null || order == null) {
            throw new BusinessException(ErrorCode.BACKFLUSH_NO_GAP,
                    "倒冲流水 " + record.getDocNo() + " 关联的报工/工单已不存在，无法补领");
        }
        // 已完工/关闭/取消的工单不能再追加投料：否则已入库成品的成本会被事后改写
        if (!SUPPLEMENTABLE.contains(order.getStatus())) {
            throw new BusinessException(ErrorCode.WORK_ORDER_STATUS_ERROR, supplementRejectMessage(order));
        }
        Bom bom = resolveBom(order);
        if (bom == null) {
            throw new BusinessException(ErrorCode.BACKFLUSH_FAILED,
                    "工单 " + order.getDocNo() + " 的产品已没有生效 BOM，无法补领");
        }
        if (!ACTIVE.equals(bom.getStatus())) {
            throw new BusinessException(ErrorCode.BACKFLUSH_FAILED,
                    "BOM " + bom.getCode() + " 已归档，不能补领");
        }

        for (BomLineView line : bomService.detail(bom.getId()).getLines()) {
            if (ACTIVE.equals(line.getStatus()) && Boolean.TRUE.equals(line.getBackflush())
                    && serialIssueSupport.isSerialManaged(line.getComponentMaterialId())) {
                throw new BusinessException(ErrorCode.BACKFLUSH_SERIAL_NOT_SUPPORTED,
                        "物料「" + label(line) + "」按序列号管理，不支持倒冲补领，请手工发料并选号");
            }
        }

        // M123：补领同样只从 ERP 真桶里挑批（理由同倒冲主链路）
        ErpBatchScope scope = resolveErpBatchScope(bomService.detail(bom.getId()).getLines());

        Map<Long, BigDecimal> alreadyIssued = gapCalculator.netBackflushIssued(order.getId());
        List<MaterialIssueLineRequest> lines = new ArrayList<>();
        List<String> remaining = new ArrayList<>();
        BigDecimal planned = BigDecimal.ZERO;
        for (BomLineView line : bomService.detail(bom.getId()).getLines().stream()
                .filter(l -> ACTIVE.equals(l.getStatus()) && Boolean.TRUE.equals(l.getBackflush()))
                .toList()) {
            BigDecimal totalDemand = BomQty.demand(line.getQtyPer(), line.getLossRate(),
                    order.getPlanQty(), bom.getBaseQty());
            BigDecimal gap = totalDemand.subtract(
                    alreadyIssued.getOrDefault(line.getComponentMaterialId(), BigDecimal.ZERO));
            if (gap.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            planned = planned.add(gap);
            List<BatchAllocation> allocations = consumePort.allocate(line.getComponentMaterialId(), gap, scope);
            BigDecimal allocated = allocations.stream()
                    .map(BatchAllocation::getQty).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (allocated.compareTo(gap) < 0) {
                remaining.add(label(line) + " 仍缺 " + plain(gap.subtract(allocated))
                        + erpShortageDetail(scope, line.getComponentMaterialId(), gap, allocated));
            }
            boolean first = true;
            for (BatchAllocation allocation : allocations) {
                MaterialIssueLineRequest req = new MaterialIssueLineRequest();
                req.setMaterialId(line.getComponentMaterialId());
                req.setMaterialCode(line.getMaterialCode());
                req.setRequiredQty(first ? gap : null);
                first = false;
                req.setIssueQty(allocation.getQty());
                req.setBatchId(allocation.getBatchId());
                req.setOperationTaskId(task.getId());
                lines.add(req);
            }
        }

        // 没有缺口：已 DONE 的流水按「无可补缺口」拒绝；否则说明缺口已被别的单据顶上，收口成 DONE
        if (planned.compareTo(BigDecimal.ZERO) == 0) {
            if (DONE.equals(record.getStatus())) {
                throw new BusinessException(ErrorCode.BACKFLUSH_NO_GAP,
                        "倒冲流水 " + record.getDocNo() + " 已全额扣料，没有可补的缺口");
            }
            record.setStatus(DONE);
            record.setMessage(truncate("倒冲需求已全部扣减，无需补领"));
            updateById(record);
            return record;
        }
        if (lines.isEmpty()) {
            throw new BusinessException(ErrorCode.MATERIAL_SHORTAGE,
                    "补领失败：" + (remaining.isEmpty() ? "没有可扣批次" : String.join("；", remaining)));
        }

        MaterialIssueDetail issued;
        try {
            MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
            request.setWorkOrderId(order.getId());
            request.setSourceTaskId(task.getId());
            request.setRemark("倒冲差异补领：" + record.getDocNo());
            request.setLines(lines);
            issued = materialIssueService.issueBackflush(request);
        } catch (Exception e) {
            log.warn("倒冲补领建单失败 id={}", id, e);
            throw new BusinessException(ErrorCode.BACKFLUSH_FAILED, "补领失败：" + e.getMessage());
        }

        BigDecimal supplemented = lines.stream().map(MaterialIssueLineRequest::getIssueQty)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal before = record.getSupplementedQty() == null ? BigDecimal.ZERO : record.getSupplementedQty();
        record.setIssueId(issued.getHeader().getId());
        record.setSupplementedQty(before.add(supplemented));
        record.setLastSupplementTime(LocalDateTime.now());
        if (remaining.isEmpty()) {
            record.setStatus(DONE);
            record.setMessage(truncate("补领已补齐缺口，累计补领 " + plain(record.getSupplementedQty())));
        } else {
            record.setStatus(PARTIAL);
            record.setMessage(truncate("补领后仍缺料：" + String.join("；", remaining)));
            // 已经补到一部分就别再刷事件，避免每次点补领都堆一条缺料
            if (supplemented.compareTo(BigDecimal.ZERO) == 0) {
                openEvent(order.getId(), task.getId(), "BACKFLUSH_SHORTAGE",
                        "倒冲补领后仍缺料：" + String.join("；", remaining) + "，工单 " + order.getDocNo());
            }
        }
        updateById(record);
        return record;
    }

    @Override
    public List<BackflushRecord> listByWorkOrder(Long workOrderId) {
        List<BackflushRecord> records = list(Wrappers.<BackflushRecord>lambdaQuery()
                .eq(BackflushRecord::getWorkOrderId, workOrderId)
                .orderByDesc(BackflushRecord::getId));
        // 回填生成的领料单号，页面不用再点一次
        Set<Long> issueIds = records.stream().map(BackflushRecord::getIssueId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        if (!issueIds.isEmpty()) {
            Map<Long, String> docNos = issueMapper.selectBatchIds(issueIds).stream()
                    .collect(Collectors.toMap(MaterialIssue::getId, MaterialIssue::getDocNo));
            records.forEach(r -> r.setIssueDocNo(docNos.get(r.getIssueId())));
            // 已扣 / 已退 / 净耗：净额同时是倒冲封顶口径（M18），退料会释放额度
            Map<Long, MaterialIssueLine> sums = new HashMap<>();
            for (MaterialIssueLine line : issueLineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                    .in(MaterialIssueLine::getIssueId, issueIds))) {
                MaterialIssueLine agg = sums.computeIfAbsent(line.getIssueId(), key -> {
                    MaterialIssueLine blank = new MaterialIssueLine();
                    blank.setIssueQty(BigDecimal.ZERO);
                    blank.setReturnedQty(BigDecimal.ZERO);
                    return blank;
                });
                agg.setIssueQty(agg.getIssueQty().add(
                        line.getIssueQty() == null ? BigDecimal.ZERO : line.getIssueQty()));
                agg.setReturnedQty(agg.getReturnedQty().add(
                        line.getReturnedQty() == null ? BigDecimal.ZERO : line.getReturnedQty()));
            }
            records.forEach(r -> {
                MaterialIssueLine agg = sums.get(r.getIssueId());
                if (agg != null) {
                    r.setIssuedQty(agg.getIssueQty());
                    r.setReturnedQty(agg.getReturnedQty());
                    r.setNetQty(agg.getIssueQty().subtract(agg.getReturnedQty()));
                }
            });
        }
        return records;
    }

    // ---------------------------------------------------------------- 内部

    private BackflushRecord findByReport(Long reportId) {
        if (reportId == null) {
            return null;
        }
        return getOne(Wrappers.<BackflushRecord>lambdaQuery()
                .eq(BackflushRecord::getReportId, reportId), false);
    }

    /** 已倒冲量（净额）与 BOM 解析统一由 {@link BackflushGapCalculator} 提供，见 M18 设计文档 */
    private Map<Long, BigDecimal> issuedBackflushQty(Long workOrderId) {
        return gapCalculator.netBackflushIssued(workOrderId);
    }

    private Bom resolveBom(WorkOrder order) {
        return gapCalculator.resolveBom(order);
    }

    private BackflushRecord saveRecord(BackflushRecord existing, WorkOrder order, OperationTask task,
                                       WorkReport report, Long issueId, String status, String message) {
        BackflushRecord record = existing == null ? new BackflushRecord() : existing;
        if (record.getDocNo() == null) {
            record.setDocNo(nextDocNo());
        }
        record.setWorkOrderId(order.getId());
        record.setWorkOrderDocNo(order.getDocNo());
        record.setTaskId(task.getId());
        record.setReportId(report.getId());
        record.setIssueId(issueId);
        record.setStatus(status);
        record.setMessage(StringUtils.hasText(message) ? truncate(message) : null);
        if (existing == null) {
            save(record);
        } else {
            updateById(record);
        }
        return record;
    }

    /** 失败也要留痕：流水 FAILED + 异常事件，报工本身不受影响 */
    /**
     * 组件是否在本道工序投入：挂工序的看序号是否相等；不挂的归末工序（一期口径，保证存量 BOM 行为不变）。
     */
    private static boolean matchesOperation(Integer operationSeq, int taskSeq, boolean lastOperation) {
        if (operationSeq == null) {
            return lastOperation;
        }
        return operationSeq == taskSeq;
    }

    private BackflushRecord fail(BackflushRecord existing, WorkOrder order, OperationTask task,
                                 WorkReport report, String type, String message) {
        BackflushRecord record = saveRecord(existing, order, task, report, null, FAILED, message);
        openEvent(order.getId(), task.getId(), type, message + "，工单 " + order.getDocNo());
        return record;
    }

    private void openEvent(Long workOrderId, Long taskId, String type, String description) {
        ExceptionEvent event = new ExceptionEvent();
        event.setWorkOrderId(workOrderId);
        event.setOperationTaskId(taskId);
        event.setType(type);
        event.setDescription(truncate(description));
        exceptionEventService.open(event);
    }

    private static String supplementRejectMessage(WorkOrder order) {
        String doc = order.getDocNo();
        return switch (order.getStatus()) {
            case "COMPLETED" -> "工单 " + doc + " 已完工，不能再补领倒冲（未清缺口请按退料/差异处理）";
            case "CLOSED" -> "工单 " + doc + " 已关闭，不能再补领倒冲";
            case "CANCELED" -> "工单 " + doc + " 已取消，不能再补领倒冲";
            default -> "工单 " + doc + " 当前状态 " + order.getStatus() + "，还不能补领倒冲（需先下达）";
        };
    }

    private String label(BomLineView line) {
        return StringUtils.hasText(line.getMaterialCode())
                ? line.getMaterialCode() : String.valueOf(line.getComponentMaterialId());
    }

    private String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private String truncate(String value) {
        return value != null && value.length() > 480 ? value.substring(0, 480) : value;
    }

    /** 单号：BF + yyyyMMdd + 4 位当日序号 */
    private String nextDocNo() {
        String head = "BF" + LocalDate.now().format(DATE);
        long count = count(Wrappers.<BackflushRecord>lambdaQuery()
                .likeRight(BackflushRecord::getDocNo, head));
        return head + String.format("%04d", count + 1);
    }

    /**
     * M123：一次问清整单组件的 ERP 批次范围。
     *
     * <p>没有实现（execution 单模块测试）或查询失败 → {@code UNKNOWN}，回到本地 FEFO 放行，
     * 但由 {@code MaterialIssueServiceImpl} 把「未校验」写进备注并在 payload 上不带批号，
     * 避免拿本地批号硬推成死信。
     */
    private ErpBatchScope resolveErpBatchScope(List<BomLineView> lines) {
        ErpBatchScopePort port = erpBatchScopePort == null ? null : erpBatchScopePort.getIfAvailable();
        if (port == null) {
            return ErpBatchScope.unknown("ERP 集成未启用");
        }
        List<Long> materialIds = lines.stream().map(BomLineView::getComponentMaterialId)
                .filter(Objects::nonNull).distinct().toList();
        if (materialIds.isEmpty()) {
            return ErpBatchScope.unknown("没有组件物料可查");
        }
        try {
            ErpBatchScope scope = port.resolve(materialIds, null);
            return scope == null ? ErpBatchScope.unknown("ERP 批次范围为空") : scope;
        } catch (Exception e) {
            log.warn("倒冲前查询 ERP 批次范围异常，按未校验放行：{}", e.getMessage());
            return ErpBatchScope.unknown(e.getMessage());
        }
    }

    /**
     * 缺料文案的补充说明：把「ERP 有没有货」和「本地台账记了多少」分开说。
     *
     * <p>三条对应三种根因：ERP 真没货（该补采购/入库）、ERP 有货但本地没镜像（该先选批镜像）、
     * 本地记着但 ERP 没桶（自造批次，撤销/停用才是解法）。
     */
    private String erpShortageDetail(ErpBatchScope scope, Long materialId, BigDecimal need, BigDecimal allocated) {
        if (scope == null) {
            return "";
        }
        if (!scope.isQueried()) {
            return "（ERP 批次未校验" + (StringUtils.hasText(scope.getReason()) ? "：" + scope.getReason() : "")
                    + "，按本地台账分配）";
        }
        if (scope.noBucketOf(materialId)) {
            return "（ERP 该物料不按批管理，缺料是 ERP 真没货）";
        }
        BigDecimal available = scope.availableOf(materialId);
        return "（ERP 可用 " + plain(available) + "，本次需 " + plain(need) + "）";
    }

    /** ERP 查过了、该物料按批管理、且真桶可用量合计不够本次需求 */
    private boolean erpInsufficient(ErpBatchScope scope, Long materialId, BigDecimal need) {
        if (scope == null || !scope.isQueried() || scope.noBucketOf(materialId)) {
            return false;
        }
        return scope.availableOf(materialId).compareTo(need) < 0;
    }
}
