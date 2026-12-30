package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialReturnDetail;
import com.yichen.mes.execution.dto.MaterialReturnRequest;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.MaterialReturn;
import com.yichen.mes.execution.entity.MaterialReturnLine;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.ReturnReasons;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.mapper.MaterialReturnLineMapper;
import com.yichen.mes.execution.mapper.MaterialReturnMapper;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.execution.service.MaterialReturnService;
import com.yichen.mes.execution.subcontract.SubcontractPending;
import com.yichen.mes.execution.subcontract.SubcontractReturnablePort;
import com.yichen.mes.execution.support.SerialIssueSupport;
import com.yichen.mes.execution.support.SerialNos;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 部分退料实现：按领料行退数量，回补原批次并推 ERP 入库。
 * <p>
 * 与整单红冲（{@code MaterialIssueServiceImpl#reverse}）互斥：只要存在退料记录，红冲一律 30035，
 * 避免同一批料既按行退又整单退，库存被回补两次。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MaterialReturnServiceImpl extends ServiceImpl<MaterialReturnMapper, MaterialReturn>
        implements MaterialReturnService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private static final String ISSUED = "ISSUED";
    private static final String PARTIAL_RETURNED = "PARTIAL_RETURNED";
    private static final String FULLY_RETURNED = "RETURNED";
    private static final String TOPIC_MATERIAL_RETURNED = "MATERIAL_RETURNED";

    private final MaterialIssueMapper issueMapper;
    private final MaterialIssueLineMapper issueLineMapper;
    private final MaterialReturnLineMapper returnLineMapper;
    private final OutboxEventMapper outboxMapper;
    private final MaterialConsumePort consumePort;
    private final ObjectMapper objectMapper;
    private final SerialIssueSupport serialIssueSupport;
    private final ObjectProvider<SubcontractReturnablePort> returnablePortProvider;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public MaterialReturnDetail post(Long issueId, MaterialReturnRequest request) {
        MaterialIssue issue = issueId == null ? null : issueMapper.selectById(issueId);
        if (issue == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "领料单不存在");
        }
        if (!ISSUED.equals(issue.getStatus())) {
            throw new BusinessException(ErrorCode.MATERIAL_RETURN_CONFLICT,
                    "领料单 " + issue.getDocNo() + " 当前状态 " + issue.getStatus() + "，只有已发料才能退料");
        }
        if (request.getLines() == null || request.getLines().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "至少需要一行退料明细");
        }

        // 先整体校验（数量、归属、可退量、按号），任何一行不合法都不落任何副作用
        List<MaterialIssueLine> issueLines = new ArrayList<>();
        List<String> lineSerialNos = new ArrayList<>();
        Set<String> usedSerials = new LinkedHashSet<>();
        for (MaterialReturnRequest.Line line : request.getLines()) {
            MaterialIssueLine issueLine = line.getIssueLineId() == null
                    ? null : issueLineMapper.selectById(line.getIssueLineId());
            if (issueLine == null || !issueId.equals(issueLine.getIssueId())) {
                throw new BusinessException(ErrorCode.MATERIAL_RETURN_EXCEEDED,
                        "退料行 " + line.getIssueLineId() + " 不属于领料单 " + issue.getDocNo());
            }
            if (!ISSUED.equals(issueLine.getStatus()) && !PARTIAL_RETURNED.equals(issueLine.getStatus())
                    && !FULLY_RETURNED.equals(issueLine.getStatus())) {
                throw new BusinessException(ErrorCode.MATERIAL_RETURN_EXCEEDED,
                        "领料行 " + issueLine.getLineNo() + " 未发放，不能退料");
            }
            // M67：序列号物料「退几个号就是退几件」，数量与号数不一致直接拒（不让系统猜）
            String serialNos = serialIssueSupport.resolveForWriteOff(issueLine, line.getSerialNos(),
                    usedSerials, "退料");
            if (serialNos != null) {
                List<String> parsed = SerialNos.parse(serialNos);
                serialIssueSupport.assertCountMatch(parsed, line.getQty(), label(issueLine));
                line.setQty(BigDecimal.valueOf(parsed.size()));
            }
            BigDecimal qty = line.getQty();
            if (qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "退料数量必须大于 0");
            }
            BigDecimal returned = issueLine.getReturnedQty() == null ? BigDecimal.ZERO : issueLine.getReturnedQty();
            BigDecimal scrapped = issueLine.getScrappedQty() == null ? BigDecimal.ZERO : issueLine.getScrappedQty();
            // 可退量 = 已发 − 已退 − 已报废：报废的料已经没了，不能再退（M20 与报废共用同一个池）
            BigDecimal available = issueLine.getIssueQty().subtract(returned).subtract(scrapped);
            if (qty.compareTo(available) > 0) {
                throw new BusinessException(ErrorCode.MATERIAL_RETURN_EXCEEDED,
                        "物料 " + label(issueLine) + " 可退 " + plain(available) + "，本次退 " + plain(qty));
            }
            // M19：原因与数量同批校验，任何一行不合法都不落副作用
            if (StringUtils.hasText(line.getReason()) && !ReturnReasons.isKnown(line.getReason())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "物料 " + label(issueLine) + " 的退料原因 " + line.getReason()
                                + " 不在可选范围（" + ReturnReasons.allowedText() + "）");
            }
            issueLines.add(issueLine);
            lineSerialNos.add(serialNos);
        }

        // 委外场景：可退量在同步阶段就问 ERP，不能等 outbox 处理才发现超退
        assertSubcontractReturnable(issue, issueLines, request.getLines());

        MaterialReturn header = new MaterialReturn();
        header.setDocNo(nextDocNo());
        header.setWorkOrderId(issue.getWorkOrderId());
        header.setWorkOrderDocNo(issue.getWorkOrderDocNo());
        header.setIssueId(issue.getId());
        header.setIssueDocNo(issue.getDocNo());
        header.setReturnTime(LocalDateTime.now());
        header.setReturnedBy(SecurityUtils.currentUserId());
        header.setStatus(FULLY_RETURNED);
        header.setRemark(request.getRemark());
        save(header);

        List<MaterialReturnLine> saved = new ArrayList<>();
        int lineNo = 1;
        for (int i = 0; i < request.getLines().size(); i++) {
            MaterialReturnRequest.Line req = request.getLines().get(i);
            MaterialIssueLine issueLine = issueLines.get(i);
            MaterialReturnLine line = new MaterialReturnLine();
            line.setReturnId(header.getId());
            line.setDocNo(header.getDocNo());
            line.setLineNo(lineNo++);
            line.setIssueLineId(issueLine.getId());
            line.setMaterialId(issueLine.getMaterialId());
            line.setMaterialCode(issueLine.getMaterialCode());
            line.setBatchId(issueLine.getBatchId());
            line.setSerialNos(lineSerialNos.get(i));
            line.setQty(req.getQty());
            line.setReturnReason(StringUtils.hasText(req.getReason()) ? req.getReason() : ReturnReasons.OTHER);
            line.setRemark(req.getRemark());
            // M67：序列号物料本地没有批次桶（D3），不调回补；号随 outbox 回 ERP 入库
            if (issueLine.getBatchId() != null && line.getSerialNos() == null) {
                String batchNo = consumePort.restoreForIssue(issueLine.getBatchId(), issueLine.getMaterialId(),
                        req.getQty(), issue.getWorkOrderId(), issueLine.getOperationTaskId(),
                        "部分退料 " + header.getDocNo());
                line.setBatchNo(batchNo);
            }
            returnLineMapper.insert(line);
            saved.add(line);

            BigDecimal returned = (issueLine.getReturnedQty() == null ? BigDecimal.ZERO : issueLine.getReturnedQty())
                    .add(req.getQty());
            issueLine.setReturnedQty(returned);
            issueLine.setStatus(returned.compareTo(issueLine.getIssueQty()) >= 0
                    ? FULLY_RETURNED : PARTIAL_RETURNED);
            issueLineMapper.updateById(issueLine);
        }

        writeOutbox(issue, header, saved);
        return detail(header.getId());
    }

    /**
     * M121 真机：委外领料单退料原来只在 outbox 处理里校验可退量，异步失败时本地退料单已经落地、
     * 批次已经回补，用户看到「退料成功」而 ERP 那边一分没动（SCT 单没生成、账没动）。
     * 所以在 post 的事务里先按 ERP 回读的 returnableQty 挡一次；handler 侧仍保留校验做并发兜底。
     *
     * <p>降级口径与发料前置一致：集成未启用 / ERP 查不到这张单 → 跳过（交由 ERP 接口权威校验），
     * 真正调用失败则抛错让用户重试，绝不放行。</p>
     */
    private void assertSubcontractReturnable(MaterialIssue issue, List<MaterialIssueLine> issueLines,
                                             List<MaterialReturnRequest.Line> lines) {
        if (!StringUtils.hasText(issue.getSubcontractNo())) {
            return;
        }
        SubcontractReturnablePort port = returnablePortProvider.getIfAvailable();
        if (port == null) {
            return;
        }
        SubcontractPending returnable = port.returnableOf(issue.getSubcontractNo());
        if (returnable == null || returnable.isEmpty()) {
            log.warn("ERP 委外单 {} 没有可退量数据，委托 ERP 退料接口兜底校验", issue.getSubcontractNo());
            return;
        }
        Map<Long, BigDecimal> want = new LinkedHashMap<>();
        Map<Long, String> labels = new LinkedHashMap<>();
        Map<Long, String> codes = new LinkedHashMap<>();
        for (int i = 0; i < issueLines.size(); i++) {
            MaterialIssueLine issueLine = issueLines.get(i);
            BigDecimal qty = lines.get(i).getQty();
            if (issueLine.getMaterialId() == null || qty == null) {
                continue;
            }
            want.merge(issueLine.getMaterialId(), qty, BigDecimal::add);
            labels.putIfAbsent(issueLine.getMaterialId(), label(issueLine));
            if (StringUtils.hasText(issueLine.getMaterialCode())) {
                codes.putIfAbsent(issueLine.getMaterialId(), issueLine.getMaterialCode());
            }
        }
        for (Map.Entry<Long, BigDecimal> entry : want.entrySet()) {
            BigDecimal available = returnable.byId().get(entry.getKey());
            if (available == null) {
                available = returnable.byCode().get(codes.get(entry.getKey()));
            }
            if (available == null) {
                available = BigDecimal.ZERO;
            }
            if (entry.getValue().compareTo(available) > 0) {
                throw new BusinessException(ErrorCode.MATERIAL_RETURN_EXCEEDED,
                        "物料 " + labels.get(entry.getKey()) + " 本次退 " + plain(entry.getValue())
                                + "，ERP 委外单还可退 " + plain(available)
                                + "（已收货消耗的部分不能再退）");
            }
        }
    }

    @Override
    public IPage<MaterialReturn> page(long pageNum, long pageSize, String keyword) {
        return page(new Page<>(pageNum, pageSize), Wrappers.<MaterialReturn>lambdaQuery()
                .and(StringUtils.hasText(keyword), w -> w
                        .like(MaterialReturn::getDocNo, keyword)
                        .or().like(MaterialReturn::getIssueDocNo, keyword)
                        .or().like(MaterialReturn::getWorkOrderDocNo, keyword))
                .orderByDesc(MaterialReturn::getId));
    }

    @Override
    public MaterialReturnDetail detail(Long id) {
        MaterialReturn header = getById(id);
        if (header == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "退料单不存在");
        }
        List<MaterialReturnLine> lines = returnLineMapper.selectList(Wrappers.<MaterialReturnLine>lambdaQuery()
                .eq(MaterialReturnLine::getReturnId, id).orderByAsc(MaterialReturnLine::getLineNo));
        // M19：原因中文名不落库，读取时统一补（表里只存码，label 只有 ReturnReasons 一处映射）
        lines.forEach(line -> line.setReturnReasonLabel(ReturnReasons.label(line.getReturnReason())));
        return new MaterialReturnDetail(header, lines);
    }

    @Override
    public List<MaterialReturn> listByIssue(Long issueId) {
        return list(Wrappers.<MaterialReturn>lambdaQuery()
                .eq(MaterialReturn::getIssueId, issueId)
                .orderByDesc(MaterialReturn::getId));
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 推 ERP 入库：载荷与领料出库同构，issueDocNo 填**退料单号**，
     * 处理器幂等键为 MR:&lt;退料单号&gt;:&lt;行号&gt;:RET，与整单红冲天然不冲突。
     */
    private void writeOutbox(MaterialIssue issue, MaterialReturn header, List<MaterialReturnLine> lines) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("issueDocNo", header.getDocNo());
            // 退料入账单号是 RT 单，但成本要按被退领料单的原发料价回冲
            payload.put("sourceIssueDocNo", header.getIssueDocNo());
            payload.put("workOrderDocNo", header.getWorkOrderDocNo());
            // M121：场景要带出去——委外发料退回来的是「退回供应商」，必须走 ERP 委外退货单回冲 1408，
            // 落到普通反向入库会让 1408 永远挂着这批料（与发料按 scene 分流对称）
            payload.put("scene", issue.getIssueScene() == null ? MaterialIssue.SCENE_NORMAL : issue.getIssueScene());
            payload.put("subcontractNo", issue.getSubcontractNo());
            List<Map<String, Object>> linePayloads = new ArrayList<>();
            for (MaterialReturnLine line : lines) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("lineNo", line.getLineNo());
                item.put("materialId", line.getMaterialId());
                // M121：委外退货在 ERP 侧按「物料编码」校验组件行，跨系统只有编码同源（id 两套，见 M120）
                item.put("materialCode", line.getMaterialCode());
                item.put("quantity", line.getQty());
                item.put("batchNo", line.getBatchNo());
                // M67：序列号退料必须带号，ERP 逐件入库校验
                item.put("serialNos", line.getSerialNos());
                // M21-B：退料要归到**原领料行**（成本回冲的对象），不是退料行
                item.put("issueLineId", line.getIssueLineId());
                linePayloads.add(item);
            }
            payload.put("lines", linePayloads);

            OutboxEvent event = new OutboxEvent();
            event.setTopic(TOPIC_MATERIAL_RETURNED);
            // M106：退料单号落 doc_no（ERP 侧 externalNo 传的也是退料单号，不是原领料单号）
            event.setDocNo(header.getDocNo());
            event.setPayload(objectMapper.writeValueAsString(payload));
            event.setSendStatus("NEW");
            event.setRetryCount(0);
            outboxMapper.insert(event);
        } catch (Exception e) {
            log.error("退料 Outbox 序列化失败, returnDocNo={}", header.getDocNo(), e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "Outbox 事件写入失败");
        }
    }

    private String label(MaterialIssueLine line) {
        return StringUtils.hasText(line.getMaterialCode())
                ? line.getMaterialCode() : String.valueOf(line.getMaterialId());
    }

    private String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    /** 单号：RT + yyyyMMdd + 4 位当日序号 */
    private String nextDocNo() {
        String head = "RT" + LocalDate.now().format(DATE);
        long count = count(Wrappers.<MaterialReturn>lambdaQuery()
                .likeRight(MaterialReturn::getDocNo, head));
        return head + String.format("%04d", count + 1);
    }
}
