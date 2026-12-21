package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.RequirementLine;
import com.yichen.mes.execution.dto.RequirementResult;
import com.yichen.mes.execution.entity.PurchaseRequisitionPush;
import com.yichen.mes.execution.mapper.PurchaseRequisitionPushMapper;
import com.yichen.mes.execution.procurement.PurchaseRequisitionPort;
import com.yichen.mes.execution.procurement.RequisitionProgress;
import com.yichen.mes.execution.procurement.RequisitionProgressPort;
import com.yichen.mes.execution.procurement.RequisitionPushCommand;
import com.yichen.mes.execution.procurement.RequisitionPushLine;
import com.yichen.mes.execution.procurement.RequisitionPushResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 净需求 → ERP 采购申请（请购单）的推送编排。对标 SAP MD04 → PR。
 *
 * <p>三步：按同一口径取净需求（与页面数字同源）→ 建本地批次记录（doc_no 即 ERP 幂等键）→
 * 调端口推送并回写结果。失败留痕可重试；当天已成功推过**完全相同的明细快照**时直接复用批次，
 * 避免重复点击在 ERP 里堆出多张悬挂请购单（M11-D）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PurchaseRequisitionPushService {

    private static final DateTimeFormatter DOC_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * ERP 侧「还在途」的请购单状态：与 ERP 在途统计口径一致（SUBMITTED / APPROVED），
     * 加上已转单的 CONVERTED（此时需求已经变成采购订单，仍算已被满足）。
     */
    private static final java.util.Set<String> ALIVE_ERP_STATUSES =
            java.util.Set.of("SUBMITTED", "APPROVED", "CONVERTED");
    private static final int REMARK_MAX = 400;

    private final RequirementPlanService requirementPlanService;
    private final PurchaseRequisitionPushMapper pushMapper;
    private final PurchaseRequisitionPort port;
    private final RequisitionProgressPort progressPort;
    private final ObjectMapper objectMapper;

    /**
     * 生成请购单：只推净需求 > 0 且库存已知的行。
     *
     * @param pushNo 可空；传入已有批次号表示重试（失败批次可重推，成功批次直接回原结果）
     */
    public PushOutcome push(List<String> statuses, LocalDateTime from, LocalDateTime to,
                            boolean onlyShortage, String pushNo, String remark) {
        RequirementResult plan = requirementPlanService.plan(statuses, from, to, onlyShortage);
        List<RequirementLine> pushable = plan.getLines().stream()
                .filter(line -> !Boolean.TRUE.equals(line.getUnknown()))
                // 在途查不到时宁可少推：推出去就是重复采购
                .filter(line -> !Boolean.TRUE.equals(line.getInTransitUnknown()))
                .filter(line -> line.getNetQty() != null && line.getNetQty().compareTo(BigDecimal.ZERO) > 0)
                .toList();
        if (pushable.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "当前筛选下没有净需求，无需生成请购单");
        }

        // 快照只由明细决定（不含 remark），可直接当「要买的东西是否一样」的指纹
        String payloadJson = serialize(pushable, remark);

        PurchaseRequisitionPush record = StringUtils.hasText(pushNo)
                ? findByDocNo(pushNo.trim())
                : null;
        if (record != null && PurchaseRequisitionPush.SUCCESS.equals(record.getStatus())) {
            // 成功批次不重推：ERP 侧已有单据，重推只会得到同一张单
            return new PushOutcome(toOutcome(record, true), record.getPayloadJson());
        }
        if (record == null) {
            PurchaseRequisitionPush reusable = firstAliveInErp(findSameSnapshotToday(payloadJson));
            if (reusable != null) {
                log.info("同一明细快照当天已推送且 ERP 侧仍在途，复用批次 {} → ERP {}",
                        reusable.getDocNo(), reusable.getErpBizNo());
                return new PushOutcome(toOutcome(reusable, true), reusable.getPayloadJson());
            }
        }

        RequisitionPushCommand command = buildCommand(pushable, remark, record == null ? null : record.getDocNo());
        if (record == null) {
            record = new PurchaseRequisitionPush();
            record.setDocNo(command.getDocNo());
            record.setStatus(PurchaseRequisitionPush.PENDING);
            record.setRequestedBy(currentUserId());
            record.setLineCount(command.getLines().size());
            record.setTotalAmount(total(command.getLines()));
            record.setRemark(remark);
            pushMapper.insert(record);
        } else {
            // 失败批次重试：重置状态与错误信息，保留原批次号（= ERP 幂等键）
            record.setStatus(PurchaseRequisitionPush.PENDING);
            record.setErrorMsg(null);
            record.setLineCount(command.getLines().size());
            record.setTotalAmount(total(command.getLines()));
            pushMapper.updateById(record);
            pushMapper.update(null, Wrappers.<PurchaseRequisitionPush>lambdaUpdate()
                    .eq(PurchaseRequisitionPush::getId, record.getId())
                    .set(PurchaseRequisitionPush::getErrorMsg, null));
        }
        record.setExternalNo(command.getExternalNo());
        record.setPayloadJson(payloadJson);
        pushMapper.updateById(record);

        RequisitionPushResult result;
        try {
            result = port.push(command);
        } catch (RuntimeException e) {
            String message = abbreviate(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            record.setStatus(PurchaseRequisitionPush.FAILED);
            record.setErrorMsg(message);
            pushMapper.updateById(record);
            log.warn("推送采购申请失败, docNo={}, err={}", record.getDocNo(), message);
            throw e instanceof BusinessException be ? be
                    : new BusinessException(ErrorCode.ERP_UNAVAILABLE, "推送 ERP 失败：" + message);
        }

        record.setStatus(PurchaseRequisitionPush.SUCCESS);
        record.setErpBizNo(result == null ? null : result.getBizNo());
        record.setErpStatus(result == null ? null : result.getStatus());
        record.setLineCount(result == null || result.getLineCount() == null
                ? command.getLines().size() : result.getLineCount());
        record.setTotalAmount(result == null || result.getTotalAmount() == null
                ? total(command.getLines()) : result.getTotalAmount());
        pushMapper.updateById(record);

        return new PushOutcome(toOutcome(record,
                result != null && Boolean.TRUE.equals(result.getIdempotent())), record.getPayloadJson());
    }

    /** 最近推送记录（倒序，页面「最近的推送」用） */
    public List<PurchaseRequisitionPush> recent(int limit) {
        int size = limit <= 0 ? 10 : Math.min(limit, 50);
        return pushMapper.selectList(Wrappers.<PurchaseRequisitionPush>lambdaQuery()
                .orderByDesc(PurchaseRequisitionPush::getCreatedTime)
                .orderByDesc(PurchaseRequisitionPush::getId)
                .last("LIMIT " + size));
    }

    /**
     * 最近推送 + ERP 执行进度（M12-A）：一次批量查回「审批/转单/入库」。
     *
     * <p>按需查不落库（状态以 ERP 为权威）；查询失败只给 progressError，列表照常返回。
     */
    public List<PurchaseRequisitionPush> recent(int limit, boolean withErp) {
        List<PurchaseRequisitionPush> records = recent(limit);
        if (!withErp || records.isEmpty()) {
            return records;
        }
        List<String> docNos = records.stream()
                .map(PurchaseRequisitionPush::getErpBizNo)
                .filter(StringUtils::hasText)
                .distinct()
                .toList();
        if (docNos.isEmpty()) {
            return records;
        }
        Map<String, RequisitionProgress> progress;
        try {
            progress = progressPort.fetch(docNos);
        } catch (RuntimeException e) {
            String message = abbreviate(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            log.warn("查询 ERP 采购进度失败，页面降级显示状态未知, err={}", message);
            records.stream()
                    .filter(record -> StringUtils.hasText(record.getErpBizNo()))
                    .forEach(record -> record.setProgressError(message));
            return records;
        }
        for (PurchaseRequisitionPush record : records) {
            if (!StringUtils.hasText(record.getErpBizNo())) {
                continue;
            }
            RequisitionProgress value = progress.get(record.getErpBizNo());
            if (value == null) {
                record.setProgressError("ERP 未返回该单状态");
            } else {
                record.setProgress(value);
            }
        }
        return records;
    }

    /**
     * 当天已成功的同明细批次（按新到旧）。
     *
     * <p>M31 起不再「查到一条就复用」：批次 SUCCESS 只说明**推送**成功，ERP 侧那张单可能已经被驳回。
     * 是否还能复用由 {@link #firstAliveInErp} 回查 ERP 决定。</p>
     */
    private List<PurchaseRequisitionPush> findSameSnapshotToday(String payloadJson) {
        if (payloadJson == null) {
            return List.of();
        }
        return pushMapper.selectList(Wrappers.<PurchaseRequisitionPush>lambdaQuery()
                .eq(PurchaseRequisitionPush::getStatus, PurchaseRequisitionPush.SUCCESS)
                .eq(PurchaseRequisitionPush::getPayloadJson, payloadJson)
                .ge(PurchaseRequisitionPush::getCreatedTime, LocalDate.now().atStartOfDay())
                .orderByDesc(PurchaseRequisitionPush::getId)
                .last("LIMIT 10"));
    }

    /**
     * 复用前的存活校验（M31 C9/C10）：只有 ERP 侧仍在途（SUBMITTED / APPROVED / CONVERTED）的批次才能复用。
     *
     * <p>ERP 在途统计不认 REJECTED / CLOSED，这类批次复用了等于「提示成功但什么都没买」——
     * 用户点一次生成请购单，看到「复用批次 X」，实际那张单早已被驳回。
     * 回查失败也一律不复用：错复用是静默丢采购需求，多建一张单至少还能作废。</p>
     */
    private PurchaseRequisitionPush firstAliveInErp(List<PurchaseRequisitionPush> candidates) {
        if (candidates.isEmpty()) {
            return null;
        }
        List<String> erpDocNos = candidates.stream()
                .map(PurchaseRequisitionPush::getErpBizNo)
                .filter(StringUtils::hasText)
                .distinct()
                .toList();
        Map<String, RequisitionProgress> progress;
        try {
            progress = erpDocNos.isEmpty() ? Map.of() : progressPort.fetch(erpDocNos);
        } catch (RuntimeException e) {
            log.warn("同快照复用被跳过：回查 ERP 请购单状态失败（{}），保守新建批次", e.getMessage());
            return null;
        }
        for (PurchaseRequisitionPush candidate : candidates) {
            if (!StringUtils.hasText(candidate.getErpBizNo())) {
                // 没有 ERP 单号（推送未返回单号）：按原逻辑复用，避免无谓地堆单
                return candidate;
            }
            RequisitionProgress value = progress.get(candidate.getErpBizNo());
            if (value == null || !ALIVE_ERP_STATUSES.contains(value.status())) {
                log.info("同快照复用被跳过：ERP 请购单 {} 当前状态 {}，将新建批次",
                        candidate.getErpBizNo(), value == null ? "未知" : value.status());
                continue;
            }
            return candidate;
        }
        return null;
    }

    private PurchaseRequisitionPush findByDocNo(String docNo) {
        return pushMapper.selectOne(Wrappers.<PurchaseRequisitionPush>lambdaQuery()
                .eq(PurchaseRequisitionPush::getDocNo, docNo)
                .last("LIMIT 1"));
    }

    private RequisitionPushCommand buildCommand(List<RequirementLine> lines, String remark, String fixedDocNo) {
        RequisitionPushCommand command = new RequisitionPushCommand();
        String docNo = StringUtils.hasText(fixedDocNo) ? fixedDocNo : nextDocNo();
        command.setDocNo(docNo);
        command.setIdempotencyKey("MES-" + docNo);
        command.setExternalNo(docNo);
        command.setRequestDate(LocalDate.now());
        command.setRemark(buildRemark(remark, lines));
        List<RequisitionPushLine> pushLines = new ArrayList<>();
        for (RequirementLine line : lines) {
            RequisitionPushLine pushLine = new RequisitionPushLine();
            pushLine.setMaterialId(line.getMaterialId());
            pushLine.setQuantity(line.getNetQty());
            pushLine.setPrice(line.getPurchasePrice());
            pushLine.setRemark(line.getMaterialCode());
            pushLines.add(pushLine);
        }
        command.setLines(pushLines);
        return command;
    }

    private String buildRemark(String remark, List<RequirementLine> lines) {
        StringBuilder sb = new StringBuilder("MES 净需求自动推送（");
        sb.append(lines.size()).append(" 行）");
        if (StringUtils.hasText(remark)) {
            sb.append("：").append(remark.trim());
        }
        String value = sb.toString();
        return value.length() > REMARK_MAX ? value.substring(0, REMARK_MAX) : value;
    }

    private BigDecimal total(List<RequisitionPushLine> lines) {
        BigDecimal total = BigDecimal.ZERO;
        for (RequisitionPushLine line : lines) {
            if (line.getQuantity() != null && line.getPrice() != null) {
                total = total.add(line.getQuantity().multiply(line.getPrice()));
            }
        }
        return total;
    }

    private String serialize(List<RequirementLine> lines, String remark) {
        List<RequirementLine> snapshot = lines.stream()
                .map(line -> {
                    RequirementLine copy = new RequirementLine();
                    copy.setMaterialId(line.getMaterialId());
                    copy.setMaterialCode(line.getMaterialCode());
                    copy.setDemandQty(line.getDemandQty());
                    copy.setIssuedQty(line.getIssuedQty());
                    copy.setOnHandQty(line.getOnHandQty());
                    copy.setNetQty(line.getNetQty());
                    copy.setPurchasePrice(line.getPurchasePrice());
                    return copy;
                })
                .toList();
        try {
            return objectMapper.writeValueAsString(snapshot);
        } catch (Exception e) {
            log.warn("推送快照序列化失败，跳过快照落库", e);
            return null;
        }
    }

    private RequisitionPushResult toOutcome(PurchaseRequisitionPush record, boolean idempotent) {
        RequisitionPushResult result = new RequisitionPushResult();
        result.setBizNo(record.getErpBizNo());
        result.setExternalNo(record.getExternalNo());
        result.setStatus(record.getErpStatus() == null ? record.getStatus() : record.getErpStatus());
        result.setLineCount(record.getLineCount());
        result.setTotalAmount(record.getTotalAmount());
        result.setIdempotent(idempotent);
        return result;
    }

    /** 批次号：RP + yyyyMMdd + 3 位当日序号（并发重号由唯一索引兜底） */
    private String nextDocNo() {
        String head = "RP" + LocalDate.now().format(DOC_DATE) + "-";
        long count = pushMapper.selectCount(Wrappers.<PurchaseRequisitionPush>lambdaQuery()
                .likeRight(PurchaseRequisitionPush::getDocNo, head));
        return head + String.format("%03d", count + 1);
    }

    private Long currentUserId() {
        try {
            Object principal = SecurityContextHolder.getContext().getAuthentication() == null
                    ? null : SecurityContextHolder.getContext().getAuthentication().getPrincipal();
            if (principal instanceof Long value) {
                return value;
            }
            if (principal instanceof String text && StringUtils.hasText(text)) {
                return Long.valueOf(text);
            }
        } catch (Exception ignored) {
            // 拿不到就当匿名发起
        }
        return null;
    }

    private String abbreviate(String text) {
        String value = text == null ? "" : text.trim();
        return value.length() > 500 ? value.substring(0, 500) : value;
    }

    /** 推送结果 + 快照（前端展示用） */
    public record PushOutcome(RequisitionPushResult result, String payloadJson) {
    }
}
