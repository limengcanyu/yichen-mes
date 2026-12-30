package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.common.BaseEntity;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueReverseResult;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.MaterialReturnLine;
import com.yichen.mes.execution.entity.MaterialScrapLine;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.mapper.MaterialReturnLineMapper;
import com.yichen.mes.execution.mapper.MaterialReturnMapper;
import com.yichen.mes.execution.mapper.MaterialScrapLineMapper;
import com.yichen.mes.execution.mapper.OperationTaskMapper;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.support.SerialIssueSupport;
import com.yichen.mes.execution.support.SerialNos;
import com.yichen.mes.execution.subcontract.SubcontractPending;
import com.yichen.mes.execution.subcontract.SubcontractPendingPort;
import com.yichen.mes.execution.trace.ErpBatchScope;
import com.yichen.mes.execution.trace.ErpBatchScopePort;
import com.yichen.mes.execution.trace.MaterialConsumePort;
import com.yichen.mes.framework.security.SecurityUtils;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 领料发料单服务实现。
 * 事务约定：发料确认 = 状态迁移 + 扣批次（写谱系边）+ 写 Outbox，全部同一本地事务，任一行失败整单回滚。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MaterialIssueServiceImpl extends ServiceImpl<MaterialIssueMapper, MaterialIssue>
        implements MaterialIssueService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private static final String DRAFT = "DRAFT";
    private static final String ISSUED = "ISSUED";
    private static final String CANCELED = "CANCELED";
    private static final String TOPIC_MATERIAL_ISSUED = "MATERIAL_ISSUED";
    private static final String TOPIC_MATERIAL_RETURNED = "MATERIAL_RETURNED";
    private static final String REVERSED = "REVERSED";
    private static final String MANUAL = "MANUAL";
    private static final String BACKFLUSH = "BACKFLUSH";

    private final MaterialIssueLineMapper lineMapper;
    private final WorkOrderMapper workOrderMapper;
    private final OperationTaskMapper operationTaskMapper;
    private final MaterialConsumePort consumePort;

    /** M119：委外待发量端口（openapi 模块实现；execution 单模块测试时没有实现，按「跳过校验」处理） */
    private final ObjectProvider<SubcontractPendingPort> subcontractPendingPort;

    /**
     * M123：ERP 批次范围端口（trace 模块实现，内部会落库镜像批次）。
     *
     * <p>用 {@code ObjectProvider} 懒解析：实现方要落批次台账，而批次台账与领料单在同一事务链上，
     * 构造期直接注入会形成「领料 → 批次 → 领料」的隐式环。
     */
    private final ObjectProvider<ErpBatchScopePort> erpBatchScopePort;
    private final OutboxEventMapper outboxMapper;
    private final MaterialReturnMapper returnMapper;
    private final MaterialReturnLineMapper returnLineMapper;
    private final MaterialScrapLineMapper scrapLineMapper;
    private final ObjectMapper objectMapper;
    private final SerialIssueSupport serialIssueSupport;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public MaterialIssueDetail create(MaterialIssueCreateRequest request) {
        WorkOrder order = mustWorkOrder(request.getWorkOrderId());
        String issueType = StringUtils.hasText(request.getIssueType()) ? request.getIssueType() : MANUAL;
        // 倒冲守卫必须在 validateLines 之前：序列号物料在行校验里会先报「必须逐件指定序列号（30043）」，
        // 而倒冲根本没有「填号」这个入口，用户按 30043 的提示去填号只会撞上另一条错。先判「这条路走不通」。
        assertNoSerialOnBackflush(issueType, request.getLines());
        String scene = resolveScene(request.getIssueScene(), order.getId());
        assertSubcontractScene(scene, request.getSubcontractNo(), request.getLines(), order.getId());
        List<MaterialIssueLineRequest> lines = validateLines(request.getLines());

        MaterialIssue header = new MaterialIssue();
        header.setIssueType(issueType);
        header.setIssueScene(scene);
        header.setSubcontractNo(MaterialIssue.SCENE_SUBCONTRACT.equals(scene)
                ? request.getSubcontractNo() : null);
        header.setSourceTaskId(request.getSourceTaskId());
        header.setDocNo(nextDocNo(issueType));
        header.setWorkOrderId(order.getId());
        header.setWorkOrderDocNo(order.getDocNo());
        header.setStatus(DRAFT);
        header.setRemark(request.getRemark());
        save(header);

        saveLines(header, lines);
        return detail(header.getId());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public MaterialIssueDetail update(Long id, MaterialIssueCreateRequest request) {
        MaterialIssue header = mustGet(id);
        assertDraft(header);
        String scene = resolveScene(request.getIssueScene(), header.getWorkOrderId());
        assertSubcontractScene(scene, request.getSubcontractNo(), request.getLines(), header.getWorkOrderId());
        List<MaterialIssueLineRequest> lines = validateLines(request.getLines());

        header.setRemark(request.getRemark());
        header.setIssueScene(scene);
        // updateById 跳 null（AGENTS 坑 16）：普通领料要把原委外单号显式清掉，不能只「不设置」
        updateById(header);
        if (!MaterialIssue.SCENE_SUBCONTRACT.equals(scene)) {
            update(Wrappers.<MaterialIssue>lambdaUpdate()
                    .eq(MaterialIssue::getId, id)
                    .set(MaterialIssue::getSubcontractNo, null));
        } else {
            update(Wrappers.<MaterialIssue>lambdaUpdate()
                    .eq(MaterialIssue::getId, id)
                    .set(MaterialIssue::getSubcontractNo, request.getSubcontractNo()));
        }

        lineMapper.delete(Wrappers.<MaterialIssueLine>lambdaQuery()
                .eq(MaterialIssueLine::getIssueId, id));
        saveLines(header, lines);
        return detail(id);
    }

    @Override
    public MaterialIssueDetail detail(Long id) {
        MaterialIssue header = mustGet(id);
        List<MaterialIssueLine> lines = lineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                .eq(MaterialIssueLine::getIssueId, id).orderByAsc(MaterialIssueLine::getLineNo));
        // 追踪方式决定前端「选号还是选批次」，「还能退哪些号」决定退料弹窗的勾选项：
        // 两者都是展示字段，必须随行下发（坑 58：展示字段每个出口都要回填）
        Map<Long, Set<String>> retired = retiredSerialNos(
                lines.stream().map(MaterialIssueLine::getId).toList());
        for (MaterialIssueLine line : lines) {
            line.setTracking(serialIssueSupport.trackingOf(line.getMaterialId()));
            List<String> issued = SerialNos.parse(line.getSerialNos());
            if (!issued.isEmpty()) {
                Set<String> gone = retired.getOrDefault(line.getId(), Set.of());
                line.setReturnableSerialNos(issued.stream().filter(no -> !gone.contains(no)).toList());
            }
        }
        return new MaterialIssueDetail(header, lines);
    }

    @Override
    public IPage<MaterialIssue> page(long pageNum, long pageSize, String status, String keyword,
                                     String issueType) {
        return page(new Page<>(pageNum, pageSize), Wrappers.<MaterialIssue>lambdaQuery()
                .eq(StringUtils.hasText(status), MaterialIssue::getStatus, status)
                .eq(StringUtils.hasText(issueType), MaterialIssue::getIssueType, issueType)
                .and(StringUtils.hasText(keyword), w -> w
                        .like(MaterialIssue::getDocNo, keyword)
                        .or().like(MaterialIssue::getWorkOrderDocNo, keyword))
                .orderByDesc(MaterialIssue::getId));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void issue(Long id) {
        MaterialIssue header = mustGet(id);
        assertDraft(header);
        List<MaterialIssueLine> lines = lineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                .eq(MaterialIssueLine::getIssueId, id).orderByAsc(MaterialIssueLine::getLineNo));
        if (lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "领料单没有明细行，无法发料");
        }
        if (MaterialIssue.SCENE_SUBCONTRACT.equals(header.getIssueScene())
                && !StringUtils.hasText(header.getSubcontractNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外发料单没有 ERP 委外单号，无法发料");
        }
        // 先校验累计需求，再扣批次：失败时不产生任何副作用
        assertCumulative(header, lines);
        // M119：委外发料先拿 ERP 待发量同步校验——本地扣批次是不可回滚的，ERP 异步拒绝会留下两边不一致
        assertSubcontractPending(header, lines);
        // M123：写事件之前问一次 ERP「这些批次到底存不存在」——本地自造批次硬推必然 30001，
        // 与其让它变成死信再撤销，不如在这里就拦下（手工领料）或改成不带批号（ERP 不按批管理的物料）
        Set<Long> suppressBatchNoLineIds = assertErpBatchScope(header, lines);

        for (MaterialIssueLine line : lines) {
            // M67：序列号物料不占本地批次账（D3）——号在 ERP 是 qty=1 的桶，本地 tr_batch 里没有这些桶
            if (line.getBatchId() != null && !StringUtils.hasText(line.getSerialNos())) {
                String batchNo = consumePort.consumeForIssue(line.getBatchId(), line.getMaterialId(),
                        line.getIssueQty(), header.getWorkOrderId(), line.getOperationTaskId());
                line.setBatchNo(batchNo);
            }
            line.setStatus(ISSUED);
            lineMapper.updateById(line);
        }

        header.setStatus(ISSUED);
        header.setIssueTime(LocalDateTime.now());
        header.setIssuedBy(SecurityUtils.currentUserId());
        updateById(header);

        writeOutbox(header, lines, TOPIC_MATERIAL_ISSUED, suppressBatchNoLineIds);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancel(Long id) {
        MaterialIssue header = mustGet(id);
        assertDraft(header);
        header.setStatus(CANCELED);
        updateById(header);
        lineMapper.update(null, Wrappers.<MaterialIssueLine>lambdaUpdate()
                .eq(MaterialIssueLine::getIssueId, id)
                .set(MaterialIssueLine::getStatus, CANCELED));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public MaterialIssueReverseResult reverse(Long id) {
        MaterialIssue header = mustGet(id);
        // M122：ERP 从未记账的单不能「通知它退货」（等于退回一笔它没收到过的料）
        boolean erpSynced = erpIssuedSynced(header.getDocNo());
        return doReverse(header, erpSynced, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public MaterialIssueReverseResult reverseLocal(Long id, String reason) {
        return doReverse(mustGet(id), false, reason);
    }

    /**
     * 红冲主体：{@code erpSynced} 决定要不要推 {@code MATERIAL_RETURNED}。
     *
     * <p>不推事件的两种情形：① 原发料从未过账（{@code MATERIAL_ISSUED} 最新一条不是 SENT）；
     * ② 死信台账主动撤销（{@code reverseLocal}，理由写进 remark）。
     * 其余一律按 M21 起的老行为推反向入库，委外场景由 handler 分流到 ERP 委外退货接口。
     */
    private MaterialIssueReverseResult doReverse(MaterialIssue header, boolean erpSynced, String localReason) {
        if (!ISSUED.equals(header.getStatus())) {
            throw new BusinessException(ErrorCode.MATERIAL_ISSUE_STATUS_ERROR,
                    "领料单 " + header.getDocNo() + " 当前状态 " + header.getStatus() + "，只有已发料才能红冲");
        }
        // 与部分退料互斥：已有退料记录再整单红冲会把同一批料回补两次
        long returns = returnMapper.selectCount(Wrappers.<com.yichen.mes.execution.entity.MaterialReturn>lambdaQuery()
                .eq(com.yichen.mes.execution.entity.MaterialReturn::getIssueId, header.getId()));
        if (returns > 0) {
            throw new BusinessException(ErrorCode.MATERIAL_RETURN_CONFLICT,
                    "领料单 " + header.getDocNo() + " 已有 " + returns + " 笔退料记录，不能整单红冲；"
                            + "剩余已领未用请继续按行退料");
        }
        List<MaterialIssueLine> lines = lineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                .eq(MaterialIssueLine::getIssueId, header.getId()).orderByAsc(MaterialIssueLine::getLineNo));
        if (lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "领料单没有明细行，无法红冲");
        }

        for (MaterialIssueLine line : lines) {
            if (line.getBatchId() != null && !StringUtils.hasText(line.getSerialNos())) {
                String batchNo = consumePort.restoreForIssue(line.getBatchId(), line.getMaterialId(),
                        line.getIssueQty(), header.getWorkOrderId(), line.getOperationTaskId(),
                        "领料红冲 " + header.getDocNo());
                line.setBatchNo(batchNo);
            }
            line.setStatus(REVERSED);
            lineMapper.updateById(line);
        }

        header.setStatus(REVERSED);
        header.setReverseTime(LocalDateTime.now());
        header.setReversedBy(SecurityUtils.currentUserId());
        if (StringUtils.hasText(localReason)) {
            String merged = StringUtils.hasText(header.getRemark())
                    ? header.getRemark() + " | 撤销：" + localReason
                    : "撤销：" + localReason;
            header.setRemark(merged.length() > 500 ? merged.substring(0, 500) : merged);
        }
        updateById(header);

        if (erpSynced) {
            writeOutbox(header, lines, TOPIC_MATERIAL_RETURNED);
        } else {
            // 这里刻意不写 outbox：写了就会推一笔 ERP 没收到过的反向入库
            log.info("领料单 {} 红冲为本地撤销（ERP 未记账，未推送反向入库）{}", header.getDocNo(),
                    StringUtils.hasText(localReason) ? "，原因：" + localReason : "");
        }
        String reason = erpSynced
                ? "原发料已过账，已按老口径推送反向入库/委外退货"
                : "原发料未过账（ERP 从未记账），只做本地红冲";
        return new MaterialIssueReverseResult(header.getId(), header.getDocNo(), true, erpSynced, reason);
    }

    /**
     * ERP 是否真的接过这张单的发料（M122 判据）：取 {@code sys_outbox} 中
     * {@code doc_no + topic=MATERIAL_ISSUED} 的最新一条，只有 {@code SENT} 算过账。
     *
     * <p>查不到也按「未过账」处理：宁可只撤本地（ERP 少一笔业务，可人工补），
     * 也不要在 ERP 凭空多出一笔入库（账更难修）。
     */
    private boolean erpIssuedSynced(String docNo) {
        if (!StringUtils.hasText(docNo)) {
            return false;
        }
        com.yichen.mes.execution.entity.OutboxEvent issued = outboxMapper.selectOne(
                Wrappers.<com.yichen.mes.execution.entity.OutboxEvent>lambdaQuery()
                        .eq(com.yichen.mes.execution.entity.OutboxEvent::getDocNo, docNo)
                        .eq(com.yichen.mes.execution.entity.OutboxEvent::getTopic, TOPIC_MATERIAL_ISSUED)
                        .orderByDesc(com.yichen.mes.execution.entity.OutboxEvent::getId)
                        .last("LIMIT 1"));
        return issued != null && "SENT".equals(issued.getSendStatus());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public MaterialIssueDetail issueBackflush(MaterialIssueCreateRequest request) {
        // 类内自调用：create/issue 上的 @Transactional 不生效，但外层事务已开启，语义等价于同一事务
        request.setIssueType(BACKFLUSH);
        MaterialIssueDetail created = create(request);
        issue(created.getHeader().getId());
        return detail(created.getHeader().getId());
    }

    // ---------------------------------------------------------------- 内部

    /** 领料行 id → 已退+已废的号集合（同一张单里的退料与报废共用一个池） */
    private Map<Long, Set<String>> retiredSerialNos(List<Long> issueLineIds) {
        Map<Long, Set<String>> retired = new HashMap<>();
        if (issueLineIds.isEmpty()) {
            return retired;
        }
        // 退料/报废行挂的是领料行 id（issue_line_id），不是领料单 id
        for (MaterialReturnLine line : returnLineMapper.selectList(Wrappers.<MaterialReturnLine>lambdaQuery()
                .in(MaterialReturnLine::getIssueLineId, issueLineIds))) {
            if (line.getIssueLineId() != null) {
                retired.computeIfAbsent(line.getIssueLineId(), k -> new HashSet<>())
                        .addAll(SerialNos.parse(line.getSerialNos()));
            }
        }
        for (MaterialScrapLine line : scrapLineMapper.selectList(Wrappers.<MaterialScrapLine>lambdaQuery()
                .in(MaterialScrapLine::getIssueLineId, issueLineIds))) {
            if (line.getIssueLineId() != null) {
                retired.computeIfAbsent(line.getIssueLineId(), k -> new HashSet<>())
                        .addAll(SerialNos.parse(line.getSerialNos()));
            }
        }
        return retired;
    }

    private void assertDraft(MaterialIssue header) {
        if (!DRAFT.equals(header.getStatus())) {
            throw new BusinessException(ErrorCode.MATERIAL_ISSUE_STATUS_ERROR,
                    "领料单 " + header.getDocNo() + " 当前状态 " + header.getStatus() + "，不可操作");
        }
    }

    private WorkOrder mustWorkOrder(Long workOrderId) {
        if (workOrderId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "必须归属工单");
        }
        WorkOrder order = workOrderMapper.selectById(workOrderId);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (CANCELED.equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.WORK_ORDER_STATUS_ERROR, "工单已取消，不可领料");
        }
        return order;
    }

    private List<MaterialIssueLineRequest> validateLines(List<MaterialIssueLineRequest> lines) {
        if (lines == null || lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "至少需要一行领料明细");
        }
        Map<Long, BigDecimal> requiredByMaterial = new HashMap<>();
        Map<Long, BigDecimal> issueByMaterial = new HashMap<>();
        for (MaterialIssueLineRequest line : lines) {
            if (line.getMaterialId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "领料行必须指定物料");
            }
            // M67：序列号物料的数量由号数决定（DT D1），非序列号物料才认前端填的数量
            String serialNos = serialIssueSupport.normalizeForIssue(line.getMaterialId(),
                    line.getMaterialCode(), line.getSerialNos());
            line.setSerialNos(serialNos);
            if (serialNos != null) {
                if (line.getBatchId() != null) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR,
                            "物料 " + materialCodeOf(line) + " 按序列号管理，不能同时指定本地批次"
                                    + "（号的在库量以 ERP 为准，本地批次账对序列号物料不成立）");
                }
                List<String> parsed = SerialNos.parse(serialNos);
                if (line.getIssueQty() != null && line.getIssueQty().compareTo(BigDecimal.valueOf(parsed.size())) != 0) {
                    throw new BusinessException(ErrorCode.SERIAL_QTY_MISMATCH,
                            "物料 " + materialCodeOf(line) + " 按序列号管理：给了 " + parsed.size() + " 个号，"
                                    + "数量却是 " + line.getIssueQty().stripTrailingZeros().toPlainString());
                }
                line.setIssueQty(BigDecimal.valueOf(parsed.size()));
            } else if (line.getIssueQty() == null || line.getIssueQty().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "实发数量必须大于 0");
            }
            if (line.getRequiredQty() != null
                    && line.getRequiredQty().compareTo(BigDecimal.ZERO) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "需求数量不可为负");
            }
            requiredByMaterial.merge(line.getMaterialId(),
                    line.getRequiredQty() == null ? BigDecimal.ZERO : line.getRequiredQty(), BigDecimal::add);
            issueByMaterial.merge(line.getMaterialId(), line.getIssueQty(), BigDecimal::add);
        }
        // 单内同物料合计实发不得超合计需求（只对登记了需求的物料生效）
        for (Map.Entry<Long, BigDecimal> entry : requiredByMaterial.entrySet()) {
            BigDecimal required = entry.getValue();
            if (required.compareTo(BigDecimal.ZERO) > 0
                    && issueByMaterial.get(entry.getKey()).compareTo(required) > 0) {
                throw new BusinessException(ErrorCode.MATERIAL_ISSUE_OVER_REQUIRED,
                        "物料 " + entry.getKey() + " 实发合计超出需求合计");
            }
        }
        return lines;
    }

    /**
     * 累计校验：同一工单同一物料的累计发放量 ≤ 累计登记需求量（不含已取消单据）。
     * 没有登记需求的物料不参与校验（BOM 落地后由 BOM 提供需求基线）。
     */
    private void assertCumulative(MaterialIssue header, List<MaterialIssueLine> currentLines) {
        List<MaterialIssue> docs = list(Wrappers.<MaterialIssue>lambdaQuery()
                .eq(MaterialIssue::getWorkOrderId, header.getWorkOrderId())
                .ne(MaterialIssue::getStatus, CANCELED));
        Set<Long> docIds = docs.stream().map(BaseEntity::getId).collect(Collectors.toSet());
        if (docIds.isEmpty()) {
            return;
        }
        Set<Long> issuedDocIds = docs.stream()
                .filter(d -> ISSUED.equals(d.getStatus()))
                .map(BaseEntity::getId).collect(Collectors.toSet());

        List<MaterialIssueLine> allLines = lineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                .in(MaterialIssueLine::getIssueId, docIds));

        Map<Long, BigDecimal> required = new HashMap<>();
        Map<Long, BigDecimal> issued = new HashMap<>();
        for (MaterialIssueLine line : allLines) {
            if (line.getRequiredQty() != null) {
                required.merge(line.getMaterialId(), line.getRequiredQty(), BigDecimal::add);
            }
            // 净额口径（M18）：退掉的量要释放额度，否则「退了料领不回来」直接撞 30026
            if (issuedDocIds.contains(line.getIssueId())) {
                BigDecimal net = (line.getIssueQty() == null ? BigDecimal.ZERO : line.getIssueQty())
                        .subtract(line.getReturnedQty() == null ? BigDecimal.ZERO : line.getReturnedQty());
                issued.merge(line.getMaterialId(), net, BigDecimal::add);
            }
        }
        // 本单即将发放的量
        for (MaterialIssueLine line : currentLines) {
            issued.merge(line.getMaterialId(), line.getIssueQty(), BigDecimal::add);
        }

        for (MaterialIssueLine line : currentLines) {
            BigDecimal requiredQty = required.get(line.getMaterialId());
            if (requiredQty == null || requiredQty.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal issuedQty = issued.get(line.getMaterialId());
            if (issuedQty.compareTo(requiredQty) > 0) {
                throw new BusinessException(ErrorCode.MATERIAL_ISSUE_OVER_REQUIRED,
                        "物料 " + materialLabel(line) + " 累计发料 " + issuedQty.stripTrailingZeros().toPlainString()
                                + " 超出需求 " + requiredQty.stripTrailingZeros().toPlainString());
            }
        }
    }

    /** M67 D3：序列号物料的挑号是人的决定，倒冲无法自动完成，进单前就拒掉（30047） */
    private void assertNoSerialOnBackflush(String issueType, List<MaterialIssueLineRequest> lines) {
        if (!BACKFLUSH.equals(issueType) || lines == null) {
            return;
        }
        for (MaterialIssueLineRequest line : lines) {
            // 判的是「这个物料要不要逐件给号」，不是「请求里有没有带号」：倒冲自己构造请求，永远不会带号
            if (line.getMaterialId() != null && serialIssueSupport.isSerialManaged(line.getMaterialId())) {
                throw new BusinessException(ErrorCode.BACKFLUSH_SERIAL_NOT_SUPPORTED,
                        "物料「" + materialCodeOf(line) + "」按序列号管理，不支持倒冲，请手工发料并选号");
            }
        }
    }

    private String materialCodeOf(MaterialIssueLineRequest line) {
        return StringUtils.hasText(line.getMaterialCode())
                ? line.getMaterialCode() : String.valueOf(line.getMaterialId());
    }

    private String materialLabel(MaterialIssueLine line) {
        return StringUtils.hasText(line.getMaterialCode())
                ? line.getMaterialCode() : String.valueOf(line.getMaterialId());
    }

    private void saveLines(MaterialIssue header, List<MaterialIssueLineRequest> requests) {
        int no = 1;
        for (MaterialIssueLineRequest req : requests) {
            MaterialIssueLine line = new MaterialIssueLine();
            line.setIssueId(header.getId());
            line.setDocNo(header.getDocNo());
            line.setLineNo(no++);
            line.setMaterialId(req.getMaterialId());
            line.setMaterialCode(req.getMaterialCode());
            line.setRequiredQty(req.getRequiredQty());
            line.setIssueQty(req.getIssueQty());
            line.setBatchId(req.getBatchId());
            line.setSerialNos(req.getSerialNos());
            line.setOperationTaskId(req.getOperationTaskId());
            line.setRemark(req.getRemark());
            line.setStatus(DRAFT);
            lineMapper.insert(line);
        }
    }

    /** M119：缺省 NORMAL，只接受两个合法值；非法值直接拒，避免写成脏场景 */
    private String resolveScene(String rawScene, Long workOrderId) {
        if (!StringUtils.hasText(rawScene)) {
            return MaterialIssue.SCENE_NORMAL;
        }
        String scene = rawScene.trim().toUpperCase();
        if (!MaterialIssue.SCENE_NORMAL.equals(scene) && !MaterialIssue.SCENE_SUBCONTRACT.equals(scene)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "发料场景只能是 NORMAL 或 SUBCONTRACT");
        }
        return scene;
    }

    /**
     * M119 委外发料的准入：必须有 ERP 委外单号，且每行都挂「本工单的委外工序任务」。
     *
     * <p>发料量上限不在这里算——需求量由下发时建好的 ERP 委外单组件行（qtyPerUnit × 数量）权威给出，
     * MES 再算一遍只会与 ERP 口径漂移（设计文档 D3）。超量由 ERP 返 10001，消息原样透传给用户。</p>
     */
    private void assertSubcontractScene(String scene, String subcontractNo,
                                       List<MaterialIssueLineRequest> lines, Long workOrderId) {
        if (!MaterialIssue.SCENE_SUBCONTRACT.equals(scene)) {
            return;
        }
        if (!StringUtils.hasText(subcontractNo)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外发料必须指定 ERP 委外单号");
        }
        if (lines == null || lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外发料没有明细行");
        }
        Set<Long> taskIds = new LinkedHashSet<>();
        for (MaterialIssueLineRequest line : lines) {
            if (line.getOperationTaskId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "委外发料的每一行都要挂工序任务（发给哪道委外工序）");
            }
            taskIds.add(line.getOperationTaskId());
        }
        Map<Long, OperationTask> tasks = operationTaskMapper.selectBatchIds(taskIds).stream()
                .collect(Collectors.toMap(OperationTask::getId, t -> t));
        for (Long taskId : taskIds) {
            OperationTask task = tasks.get(taskId);
            if (task == null || !Objects.equals(task.getWorkOrderId(), workOrderId)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "工序任务不属于本工单：" + taskId);
            }
            if (!Boolean.TRUE.equals(task.getIsOutsourced())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + task.getSeq() + " 道工序不是委外工序，不能走委外发料");
            }
        }
    }

    /**
     * 委外发料的数量上限校验：按物料汇总本次发料量，逐项比对 ERP 委外单的组件待发量。
     *
     * <p>端口拿不到（未装配实现）、ERP 未启用或单查不到时一律跳过——委外发料本来就要 ERP 可写，
     * 由 ERP 发料接口的权威校验兜底；只有「查得到却读失败」才由端口抛异常让用户重试。</p>
     */
    private void assertSubcontractPending(MaterialIssue header, List<MaterialIssueLine> lines) {
        if (!MaterialIssue.SCENE_SUBCONTRACT.equals(header.getIssueScene())) {
            return;
        }
        SubcontractPendingPort port = subcontractPendingPort.getIfAvailable();
        if (port == null) {
            log.warn("未装配 SubcontractPendingPort，委外发料跳过待发量前置校验：{}", header.getDocNo());
            return;
        }
        SubcontractPending pending = port.pendingOf(header.getSubcontractNo());
        if (pending == null || pending.isEmpty()) {
            log.warn("ERP 委外单 {} 没有可用的组件待发量，委托 ERP 发料接口兜底校验", header.getSubcontractNo());
            return;
        }
        Map<Long, BigDecimal> want = new LinkedHashMap<>();
        Map<Long, String> labels = new LinkedHashMap<>();
        Map<Long, String> codes = new LinkedHashMap<>();
        for (MaterialIssueLine line : lines) {
            if (line.getMaterialId() == null || line.getIssueQty() == null) {
                continue;
            }
            want.merge(line.getMaterialId(), line.getIssueQty(), BigDecimal::add);
            // 行上的 materialCode 可空（页面只传 materialId），先落兜底标签，避免提示里出现「物料 null」
            labels.putIfAbsent(line.getMaterialId(), materialLabel(line));
            if (StringUtils.hasText(line.getMaterialCode())) {
                codes.putIfAbsent(line.getMaterialId(), line.getMaterialCode());
            }
        }
        for (Map.Entry<Long, BigDecimal> entry : want.entrySet()) {
            // M121：先按 ERP 物料 ID 查，查不到再按物料编码查——页面按 BOM 带出来的是 MES 的 materialId，
            // 只按 ID 匹配会让「明明有 6 件可发」的单子报「ERP 还可发 0」（M119 真机造数绕过了页面，才没暴露）
            BigDecimal available = pending.byId().get(entry.getKey());
            if (available == null) {
                available = pending.byCode().get(codes.get(entry.getKey()));
            }
            if (available == null) {
                available = BigDecimal.ZERO;
            }
            if (entry.getValue().compareTo(available) > 0) {
                String code = labels.get(entry.getKey());
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "委外发料超出应发数量（物料 " + code + " 本次 " + entry.getValue().stripTrailingZeros().toPlainString()
                                + "，ERP 还可发 " + available.stripTrailingZeros().toPlainString() + "）");
            }
        }
    }

    /**
     * M123：写事件前问一次 ERP「这些批次到底有没有桶」，返回「不可带批号」的行 id 集合。
     *
     * <p>三种处理，对应三种事实：
     * <ol>
     *   <li><b>ERP 有桶且本地批号在集合里</b> → 正常带批号；</li>
     *   <li><b>该物料 ERP 零个桶</b>（不按批管理）→ 本地照常记账记谱系，但 payload 不带批号，
     *       让 ERP 走 {@code DEFAULT} 桶 FIFO——带一个它不认的批号必被 30001 拒；</li>
     *   <li><b>该物料有桶、但本地批号不在其中</b> → 直接拒绝。这不是可以顺手改写的场景：
     *       手工领料该让人重新选批，倒冲出现这种行说明分配逻辑坏了，两者都不该把假批号推给 ERP。</li>
     * </ol>
     *
     * <p>ERP 不可达 / 集成未启用 → 放行（返回空集合），但把「这批料没校验过」写进单据备注留痕。
     * 查询类校验默认「查不到就放行」，否则 ERP 一次抖动车间就开不出领料单。
     */
    private Set<Long> assertErpBatchScope(MaterialIssue header, List<MaterialIssueLine> lines) {
        ErpBatchScopePort port = erpBatchScopePort == null ? null : erpBatchScopePort.getIfAvailable();
        if (port == null) {
            return Set.of();
        }
        List<Long> materialIds = lines.stream().map(MaterialIssueLine::getMaterialId)
                .filter(Objects::nonNull).distinct().toList();
        if (materialIds.isEmpty()) {
            return Set.of();
        }
        ErpBatchScope scope;
        try {
            scope = port.resolve(materialIds, null);
        } catch (Exception e) {
            // 端口约定不抛；真的抛了也不能让领料发不出去
            log.warn("领料单 {} 查询 ERP 批次范围异常，按未校验放行：{}", header.getDocNo(), e.getMessage());
            return Set.of();
        }
        if (scope == null) {
            return Set.of();
        }
        if (!scope.isQueried()) {
            String reason = scope.getReason();
            boolean notEnabled = reason != null && reason.contains("未启用");
            if (!notEnabled) {
                // 真不可达（超时/签名错/ERP 500）：按 D4 走「最不可能失败的路」——
                // 批次一律不写进 payload，让 ERP 自己按 FIFO 分配；本地批号只留谱系
                String note = truncateRemark("[M123] ERP 批次未校验："
                        + (StringUtils.hasText(reason) ? reason : "未知原因"));
                header.setRemark(StringUtils.hasText(header.getRemark())
                        ? truncateRemark(header.getRemark() + " | " + note) : note);
                updateById(header);
                return lines.stream().map(MaterialIssueLine::getId).collect(Collectors.toSet());
            }
            // 集成未启用（单机部署 / 测试上下文）：维持 M112 之前的老行为，照带本地批号
            return Set.of();
        }

        Set<Long> suppress = new HashSet<>();
        Map<Long, BigDecimal> needByMaterial = new LinkedHashMap<>();
        for (MaterialIssueLine line : lines) {
            needByMaterial.merge(line.getMaterialId(), line.getIssueQty(), BigDecimal::add);
        }
        for (Map.Entry<Long, BigDecimal> entry : needByMaterial.entrySet()) {
            Long materialId = entry.getKey();
            if (scope.noBucketOf(materialId)) {
                continue;
            }
            BigDecimal available = scope.availableOf(materialId);
            if (available.compareTo(entry.getValue()) < 0) {
                throw new BusinessException(ErrorCode.INSUFFICIENT_MATERIAL,
                        "物料 " + materialLabel(lines, materialId) + " ERP 可用 " + plain(available)
                                + "，本次需 " + plain(entry.getValue())
                                + "（本地台账另有未在 ERP 建桶的批次，不能用于出库）");
            }
        }
        for (MaterialIssueLine line : lines) {
            // 判据必须落在物料上，不能落在 line.getBatchNo() 上：倒冲建单时 batchNo 在
            // issue() 的扣批次循环里才回填，此处读到的还是 null——
            // 老写法先判 null 再 continue，于是「ERP 不按批管理」的物料一个都没被抑制，
            // payload 照样带着 ERP 不认的批号推出去（N2 用例抓到的就是这个）
            if (scope.noBucketOf(line.getMaterialId())) {
                suppress.add(line.getId());
                log.info("领料单 {} 行 {}：物料 {} 在 ERP 不按批管理，payload 不带批号（本地批号 {} 只用于本地谱系）",
                        header.getDocNo(), line.getLineNo(), line.getMaterialCode(), line.getBatchNo());
                continue;
            }
            if (!StringUtils.hasText(line.getBatchNo())) {
                continue;
            }
            if (!scope.containsBatchNo(line.getMaterialId(), line.getBatchNo())) {
                throw new BusinessException(ErrorCode.BATCH_ERP_BUCKET_MISSING,
                        "物料 " + line.getMaterialCode() + " 的批次 " + line.getBatchNo()
                                + " 在 ERP 无此批号桶（ERP 现有：" + bucketNos(scope, line.getMaterialId())
                                + "），请改选 ERP 批次");
            }
        }
        return suppress;
    }

    private static String bucketNos(ErpBatchScope scope, Long materialId) {
        List<ErpBatchScope.ErpBatchBucket> buckets = scope.bucketsOf(materialId);
        if (buckets == null || buckets.isEmpty()) {
            return "无";
        }
        return buckets.stream().map(ErpBatchScope.ErpBatchBucket::getBatchNo)
                .collect(Collectors.joining("，"));
    }

    private static String materialLabel(List<MaterialIssueLine> lines, Long materialId) {
        return lines.stream().filter(l -> Objects.equals(l.getMaterialId(), materialId))
                .map(MaterialIssueLine::getMaterialCode).filter(Objects::nonNull)
                .findFirst().orElse(String.valueOf(materialId));
    }

    private static String plain(BigDecimal value) {
        return value == null ? "0" : value.stripTrailingZeros().toPlainString();
    }

    private static String truncateRemark(String remark) {
        return remark != null && remark.length() > 500 ? remark.substring(0, 500) : remark;
    }

    private void writeOutbox(MaterialIssue header, List<MaterialIssueLine> lines, String topic) {
        writeOutbox(header, lines, topic, Set.of());
    }

    /**
     * @param suppressBatchNoLineIds 这些行的批次<b>不写进 payload</b>（M123：ERP 不按批管理的物料，
         *                             本地必须记账记谱系，但推给 ERP 时不能带一个它不认的批号）
     */
    private void writeOutbox(MaterialIssue header, List<MaterialIssueLine> lines, String topic,
                             Set<Long> suppressBatchNoLineIds) {
        try {
            // LinkedHashMap：batchNo 可空，Map.of 不接受 null
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("issueDocNo", header.getDocNo());
            // 退料/红冲按原发料成本回冲 ERP：红冲时被冲的就是这张单
            payload.put("sourceIssueDocNo", header.getDocNo());
            payload.put("workOrderDocNo", header.getWorkOrderDocNo());
            // M119：场景决定 ERP 走哪条出库链路——NORMAL 逐行 /inventory/outbound，
            // SUBCONTRACT 整单 /purchase/subcontracts/{bizNo}/issues。老载荷无 scene 视为 NORMAL
            payload.put("scene", header.getIssueScene() == null ? MaterialIssue.SCENE_NORMAL : header.getIssueScene());
            payload.put("subcontractNo", header.getSubcontractNo());
            List<Map<String, Object>> linePayloads = new ArrayList<>();
            for (MaterialIssueLine line : lines) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("lineNo", line.getLineNo());
                item.put("materialId", line.getMaterialId());
                // M121：委外退货在 ERP 按物料编码校验组件行（跨系统只有编码同源）
                item.put("materialCode", line.getMaterialCode());
                item.put("quantity", line.getIssueQty());
                // M123：ERP 不按批管理的物料不带批号，让 ERP 走 DEFAULT 桶 FIFO；带了必被 30001 拒
                item.put("batchNo", suppressBatchNoLineIds.contains(line.getId()) ? null : line.getBatchNo());
                // M67：序列号物料必须带号（ERP 出库逐件校验），批次物料为空
                item.put("serialNos", line.getSerialNos());
                // M21-B：带上领料行主键，ERP 回传成本后 handler 直接按 id 回写
                item.put("issueLineId", line.getId());
                linePayloads.add(item);
            }
            payload.put("lines", linePayloads);

            OutboxEvent event = new OutboxEvent();
            event.setTopic(topic);
            // M106：领料单号落 doc_no。整单红冲也走这里（topic=MATERIAL_RETURNED），
            // doc_no 仍是原领料单号——对账据此把「出库 + 回冲」两条事件归到同一张单
            event.setDocNo(header.getDocNo());
            event.setPayload(objectMapper.writeValueAsString(payload));
            event.setSendStatus("NEW");
            event.setRetryCount(0);
            outboxMapper.insert(event);
        } catch (Exception e) {
            log.error("Outbox 事件序列化失败, issueDocNo={}", header.getDocNo(), e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "Outbox 事件写入失败");
        }
    }

    /** 单号：MR（手工）/ MB（倒冲）+ yyyyMMdd + 4 位当日序号（并发重号由 (tenant_id, doc_no) 唯一索引兜底） */
    private String nextDocNo(String issueType) {
        String head = (BACKFLUSH.equals(issueType) ? "MB" : "MR") + LocalDate.now().format(DATE);
        long count = count(Wrappers.<MaterialIssue>lambdaQuery()
                .likeRight(MaterialIssue::getDocNo, head));
        return head + String.format("%04d", count + 1);
    }

    private MaterialIssue mustGet(Long id) {
        MaterialIssue header = getById(id);
        if (header == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "领料单不存在");
        }
        return header;
    }
}
