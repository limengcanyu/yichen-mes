package com.yichen.mes.openapi.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.MaterialReturn;
import com.yichen.mes.execution.entity.MaterialReturnLine;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.mapper.MaterialReturnLineMapper;
import com.yichen.mes.execution.mapper.MaterialReturnMapper;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.dto.CostGapRow;
import com.yichen.mes.openapi.dto.ErpCostDto;
import com.yichen.mes.openapi.mapper.MaterialCostGapQueryMapper;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

/**
 * 成本历史回填：领料侧按 ERP 流水取成本（M21-B），退料侧按「原领料单价 × 累计退量」重算（M109）。
 *
 * <p>两侧口径不同、必须不同的原因见 docs/return-cost-gap-design.md §4：
 * <ul>
 *   <li>领料：ERP {@code OUT} 流水按 (物料, 批次) 聚合 → <b>覆盖</b>写 {@code issued_cost_amount}；
 *       批次对不上时退化为「物料级加权单价 × 本行数量」（M107 §11 真机兜底）；</li>
 *   <li>退料：<b>覆盖</b>写 {@code returned_cost_amount = 原领料单价 × 累计退量}，
 *       纯本地算、不取 ERP 金额——累加语义 + 「已写就跳过」会把分次退的第二张吞掉（M109 真机 RT…003/004 少 3.2），
 *       而 ERP 的 {@code IN} 聚合会把 {@code COST_ADJ}（数量 0）算进退货成本（真机 81.2820 vs 30）。</li>
 * </ul>
 *
 * <p>退料的应回写值由 {@code MaterialCostGapQueryMapper.selectReturnMissRows} 用与台账判据
 * <b>同一个 SQL 表达式</b>算出，Java 侧不重算——判据与写值同源，才不会「写完还判缺」。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MaterialCostBackfillService {

    private static final String DEFAULT_BATCH = "DEFAULT";
    private static final int MAX_DOC_NOS = 50;

    private final ErpOpenApiClient client;
    private final MaterialIssueMapper issueMapper;
    private final MaterialIssueLineMapper issueLineMapper;
    private final MaterialReturnMapper returnMapper;
    private final MaterialReturnLineMapper returnLineMapper;
    private final MaterialCostGapQueryMapper gapMapper;

    @Data
    public static class Result {
        private int requested;
        private int priced;
        private int skipped;
        /** 按「物料级 DEFAULT 单价 × 本行数量」兜底补上的行数（MES 有批次、ERP 记 DEFAULT） */
        private int fallback;
        /** 被纠正的退料成本行数（M109）：写偏的改对、没写的补上 */
        private int returnCorrected;
        private List<String> missing = new ArrayList<>();
    }

    public Result backfill(List<String> docNos) {
        List<String> wanted = docNos == null ? List.of() : docNos.stream()
                .filter(StringUtils::hasText).map(String::trim).distinct().toList();
        Result result = new Result();
        result.setRequested(wanted.size());
        if (wanted.isEmpty()) {
            return result;
        }
        if (wanted.size() > MAX_DOC_NOS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "单号最多 " + MAX_DOC_NOS + " 个，本次 " + wanted.size() + " 个");
        }

        // 领料单号直接补；RT 单号解析成它的原领料单号（退料成本由原领料行推导，不再需要 RT 单号本身）
        List<String> issueDocs = new ArrayList<>();
        LinkedHashSet<String> resyncDocs = new LinkedHashSet<>();
        for (String docNo : wanted) {
            if (isReturnDoc(docNo)) {
                String issueDocNo = resolveIssueDocNo(docNo);
                if (issueDocNo == null) {
                    result.getMissing().add(docNo);
                } else {
                    resyncDocs.add(issueDocNo);
                }
            } else {
                issueDocs.add(docNo);
                resyncDocs.add(docNo);
            }
        }

        if (!issueDocs.isEmpty()) {
            Set<String> claimedIssueDocs = new HashSet<>();
            List<ErpCostDto> costs = client.fetchCosts(issueDocs);
            Map<String, List<ErpCostDto>> byBizNo = new HashMap<>();
            for (ErpCostDto c : costs) {
                byBizNo.computeIfAbsent(c.getBizNo(), k -> new ArrayList<>()).add(c);
            }
            for (String docNo : issueDocs) {
                // M124：委外发料不走库存流水取成本——ERP 流水的 bizNo 是发料单号（SCL），
                // 不是 MES 领料单号（MR），照流水查必然落空（真机 5 条委外行一直显示「缺成本」就是这个原因）。
                // 改按委外单号取发料单，再用 external_no 与 MES 单号精确匹配。
                MaterialIssue issue = issueMapper.selectOne(Wrappers.<MaterialIssue>lambdaQuery()
                        .eq(MaterialIssue::getDocNo, docNo).last("LIMIT 1"));
                if (issue != null && MaterialIssue.SCENE_SUBCONTRACT.equals(issue.getIssueScene())) {
                    int subPriced = backfillSubcontract(issue, result, claimedIssueDocs);
                    if (subPriced > 0) {
                        result.setPriced(result.getPriced() + subPriced);
                    } else {
                        result.getMissing().add(docNo);
                    }
                    continue;
                }
                List<ErpCostDto> rows = byBizNo.get(docNo);
                if (rows == null || rows.isEmpty()) {
                    result.getMissing().add(docNo);
                    continue;
                }
                result.setPriced(result.getPriced() + backfillIssue(docNo, rows, result));
            }
        }

        // 纠退料必须放在补领料之后：刚补上 issued_cost_amount 的行，其退料偏差要在同一轮一起纠掉
        if (!resyncDocs.isEmpty()) {
            int corrected = resyncReturnCosts(new ArrayList<>(resyncDocs));
            result.setReturnCorrected(corrected);
            result.setPriced(result.getPriced() + corrected);
        }
        return result;
    }

    /**
     * 委外发料成本回填（M124）。
     *
     * <p>取数口径：调 ERP {@code GET /purchase/subcontracts/{bizNo}/issues} 拿该委外单全部发料单，
     * 再用 {@code externalNo == MES 领料单号} 精确匹配。M124 之前的老发料单没有 {@code externalNo}，
     * 只能计入 missing——<b>不按物料 + 数量 + 日期猜</b>，同一个委外单名下多张单时猜必然错配。</p>
     *
     * <p>行级对齐用下标：ERP 按请求顺序编 {@code lineNo} 1..N，与 MES 提交顺序一致；
     * 行数不等时整单放弃（写错行比不写更糟）。</p>
     */
    private int backfillSubcontract(MaterialIssue issue, Result result, Set<String> claimed) {
        if (!StringUtils.hasText(issue.getSubcontractNo())) {
            log.warn("[M124] 委外领料单 {} 缺少委外单号，无法回填", issue.getDocNo());
            return 0;
        }
        List<com.yichen.mes.openapi.dto.ErpSubcontractIssueView> erpIssues =
                client.fetchSubcontractIssues(issue.getSubcontractNo());
        List<MaterialIssueLine> lines = issueLineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                .eq(MaterialIssueLine::getIssueId, issue.getId())
                .orderByAsc(MaterialIssueLine::getLineNo));
        com.yichen.mes.openapi.dto.ErpSubcontractIssueView matched = null;
        for (com.yichen.mes.openapi.dto.ErpSubcontractIssueView view : erpIssues) {
            if (issue.getDocNo().equals(view.getExternalNo())) {
                matched = view;
                break;
            }
        }
        if (matched == null) {
            // M124 之前落库的发料单 external_no 全为空（真机 15 张全是空），只认 externalNo
            // 等于「历史缺口永远补不上」。退一步按「行指纹」在同一委外单范围内找：行数一致 +
            // 每行数量一致 + 两边都有物料编码时编码一致。**唯一命中才写**，0 个或多个候选一律放弃
            // ——同一委外单里出现两张同指纹的 MES 单时，猜哪张都会把金额挂错。
            matched = matchByFingerprint(issue, lines, erpIssues, claimed);
            if (matched != null) {
                log.info("[M124] 委外领料单 {} 无 external_no，按行指纹唯一命中 ERP 发料单 {}",
                        issue.getDocNo(), matched.getDocNo());
            }
        }
        if (matched == null || matched.getLines() == null || matched.getLines().isEmpty()) {
            log.warn("[M124] 委外领料单 {} 在 ERP 委外单 {} 名下没有可唯一对应的发料单（共 {} 张），无法回填",
                    issue.getDocNo(), issue.getSubcontractNo(), erpIssues.size());
            return 0;
        }
        if (claimed != null) {
            claimed.add(matched.getDocNo());
        }
        if (lines.size() != matched.getLines().size()) {
            log.warn("[M124] 委外领料单 {} 行数不一致（MES {} / ERP {}），整单不回写",
                    issue.getDocNo(), lines.size(), matched.getLines().size());
            return 0;
        }
        int priced = 0;
        for (int i = 0; i < lines.size(); i++) {
            MaterialIssueLine line = lines.get(i);
            BigDecimal amount = matched.getLines().get(i).getCostAmount();
            if (amount == null || amount.signum() == 0) {
                continue;
            }
            if (line.getIssuedCostAmount() != null && line.getIssuedCostAmount().signum() > 0) {
                // 已回写的不覆盖：人工修正过的值不该被回填冲掉（覆盖写只用于「从 0 补上」）
                if (line.getIssuedCostAmount().compareTo(amount) == 0) {
                    result.setSkipped(result.getSkipped() + 1);
                }
                continue;
            }
            issueLineMapper.setIssuedCost(line.getId(), amount);
            priced++;
        }
        log.info("[M124] 委外领料单 {} ← ERP {} 回填成本：{}/{} 行",
                issue.getDocNo(), matched.getDocNo(), priced, lines.size());
        return priced;
    }

    /**
     * 无 {@code externalNo} 时的回退匹配：在同一委外单的发料单里按「行指纹」找唯一候选。
     *
     * <p>指纹 = 行数相同 + 按顺序每行数量相同 + 两边都有物料编码时逐行编码相同。
     * 物料 id 不参与比较：MES 与 ERP 的 materialId 是两套编号（同一个物料两边 id 不同），
     * 拿 id 比必然全不匹配。已被本轮认领过的 ERP 单、以及已经带 externalNo（属于别的 MES 单）
     * 的发料单都不参与，避免一张 ERP 单被两张 MES 单各写一次。</p>
     */
    private com.yichen.mes.openapi.dto.ErpSubcontractIssueView matchByFingerprint(
            MaterialIssue issue, List<MaterialIssueLine> lines,
            List<com.yichen.mes.openapi.dto.ErpSubcontractIssueView> erpIssues, Set<String> claimed) {
        if (lines.isEmpty()) {
            return null;
        }
        List<com.yichen.mes.openapi.dto.ErpSubcontractIssueView> candidates = new ArrayList<>();
        for (com.yichen.mes.openapi.dto.ErpSubcontractIssueView view : erpIssues) {
            if (view.getLines() == null || view.getLines().isEmpty()) {
                continue;
            }
            if (StringUtils.hasText(view.getExternalNo())) {
                continue;
            }
            if (claimed != null && claimed.contains(view.getDocNo())) {
                continue;
            }
            if (!sameFingerprint(lines, view.getLines())) {
                continue;
            }
            candidates.add(view);
        }
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        if (candidates.size() > 1) {
            log.warn("[M124] 委外领料单 {} 在 ERP 委外单 {} 名下有 {} 张同指纹发料单（{}），无法唯一对应，整单不回写",
                    issue.getDocNo(), issue.getSubcontractNo(), candidates.size(),
                    candidates.stream().map(com.yichen.mes.openapi.dto.ErpSubcontractIssueView::getDocNo).toList());
        }
        return null;
    }

    private boolean sameFingerprint(List<MaterialIssueLine> lines,
                                    List<com.yichen.mes.openapi.dto.ErpSubcontractIssueView.Line> erpLines) {
        if (lines.size() != erpLines.size()) {
            return false;
        }
        for (int i = 0; i < lines.size(); i++) {
            MaterialIssueLine line = lines.get(i);
            com.yichen.mes.openapi.dto.ErpSubcontractIssueView.Line erpLine = erpLines.get(i);
            if (line.getIssueQty() == null || erpLine.getQuantity() == null
                    || line.getIssueQty().compareTo(erpLine.getQuantity()) != 0) {
                return false;
            }
            if (StringUtils.hasText(line.getMaterialCode()) && StringUtils.hasText(erpLine.getMaterialCode())
                    && !line.getMaterialCode().equals(erpLine.getMaterialCode())) {
                return false;
            }
        }
        return true;
    }

    /**
     * 领料单：按 (物料, 批次) 聚合 OUT 金额后覆盖写。
     *
     * <p>批次对不上时（真机 37/45 条 MES_OUT 流水落的是 {@code DEFAULT}，而 MES 行带真实批次）
     * 退化为「物料级加权单价 × 本行实发数量」——否则一键补齐在真机上静默无操作（M107 真机验收发现）。
     */
    private int backfillIssue(String docNo, List<ErpCostDto> rows, Result result) {
        MaterialIssue issue = issueMapper.selectOne(Wrappers.<MaterialIssue>lambdaQuery()
                .eq(MaterialIssue::getDocNo, docNo).last("LIMIT 1"));
        if (issue == null) {
            return 0;
        }
        Map<String, BigDecimal> amountByKey = new LinkedHashMap<>();
        Map<Long, BigDecimal> defaultAmount = new LinkedHashMap<>();
        Map<Long, BigDecimal> defaultQty = new LinkedHashMap<>();
        for (ErpCostDto row : rows) {
            if (!"OUT".equals(row.getDirection())) {
                continue;
            }
            if (isAdjustmentRow(row)) {
                // 数量 0 的调整流水（COST_ADJ 等）只改金额不改数量，不是这次业务的成本（M109 §5）
                continue;
            }
            BigDecimal amount = row.getCostAmount() == null ? BigDecimal.ZERO : row.getCostAmount();
            amountByKey.merge(key(row.getMaterialId(), row.getBatchNo()), amount, BigDecimal::add);
            if (isDefaultBatch(row.getBatchNo())) {
                defaultAmount.merge(row.getMaterialId(), amount, BigDecimal::add);
                defaultQty.merge(row.getMaterialId(),
                        row.getQuantity() == null ? BigDecimal.ZERO : row.getQuantity(), BigDecimal::add);
            }
        }
        if (amountByKey.isEmpty()) {
            return 0;
        }
        List<MaterialIssueLine> lines = issueLineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                .eq(MaterialIssueLine::getIssueId, issue.getId())
                .orderByAsc(MaterialIssueLine::getLineNo));
        int priced = 0;
        LinkedHashSet<String> used = new LinkedHashSet<>();
        for (MaterialIssueLine line : lines) {
            String key = key(line.getMaterialId(), line.getBatchNo());
            BigDecimal amount = amountByKey.get(key);
            boolean fallback = false;
            if (amount == null) {
                // 批次对不上：按物料级单价 × 本行数量估算，多行可各自分摊（不再受 used 限制）
                amount = unitCostTimesQty(defaultAmount, defaultQty, line.getMaterialId(), line.getIssueQty());
                fallback = amount != null;
            } else if (!used.add(key)) {
                // 同键多行：金额只给第一行（ERP 流水无法再细分），其余跳过并在日志点名
                continue;
            }
            if (amount == null || amount.signum() == 0) {
                continue;
            }
            if (line.getIssuedCostAmount() != null && line.getIssuedCostAmount().signum() > 0
                    && line.getIssuedCostAmount().compareTo(amount) == 0) {
                result.setSkipped(result.getSkipped() + 1);
                continue;
            }
            issueLineMapper.setIssuedCost(line.getId(), amount);
            priced++;
            if (fallback) {
                result.setFallback(result.getFallback() + 1);
            }
        }
        return priced;
    }

    /**
     * 退料成本纠偏（M109）：对这批领料单里「退料成本 ≠ 应回写」的行覆盖写。
     *
     * <p>应回写值由 SQL 算出（与台账判据同源），这里只做写入，<b>不重算</b>——
     * Java 侧再算一遍除法就有机会与 PG 的 {@code ROUND(...)} 差一位，写完仍判偏差。
     */
    private int resyncReturnCosts(List<String> issueDocNos) {
        List<CostGapRow> rows = gapMapper.selectReturnMissRows(issueDocNos);
        int corrected = 0;
        for (CostGapRow row : rows) {
            BigDecimal expected = row.getExpectedReturnedCost();
            if (expected == null || expected.signum() <= 0) {
                // 0 金额不往下游写（AGENTS 坑 45）；expected 为 0 只可能来自极小金额四舍五入
                continue;
            }
            issueLineMapper.setReturnedCost(row.getLineId(), expected);
            corrected++;
        }
        return corrected;
    }

    /** RT 单号 → 原领料单号；找不到（退料行没挂原领料行）返回 null，由调用方落 missing */
    private String resolveIssueDocNo(String returnDocNo) {
        MaterialReturn header = returnMapper.selectOne(Wrappers.<MaterialReturn>lambdaQuery()
                .eq(MaterialReturn::getDocNo, returnDocNo).last("LIMIT 1"));
        if (header == null) {
            return null;
        }
        List<MaterialReturnLine> lines = returnLineMapper.selectList(Wrappers.<MaterialReturnLine>lambdaQuery()
                .eq(MaterialReturnLine::getReturnId, header.getId())
                .orderByAsc(MaterialReturnLine::getLineNo));
        for (MaterialReturnLine line : lines) {
            if (line.getIssueLineId() == null) {
                continue;
            }
            MaterialIssueLine issueLine = issueLineMapper.selectById(line.getIssueLineId());
            if (issueLine == null || issueLine.getIssueId() == null) {
                continue;
            }
            MaterialIssue issue = issueMapper.selectById(issueLine.getIssueId());
            if (issue != null && StringUtils.hasText(issue.getDocNo())) {
                return issue.getDocNo();
            }
        }
        return null;
    }

    /** 调整流水：数量为 0（或空），只带金额。这类行不能参与「本次收发成本」的聚合 */
    private boolean isAdjustmentRow(ErpCostDto row) {
        return row.getQuantity() == null || row.getQuantity().signum() <= 0;
    }

    /**
     * 物料级单价 × 数量。单价用「金额 ÷ 数量」现算（保留 6 位中间精度），结果保留 4 位。
     * 任一为空或数量为 0 都返回 null（无法估算，宁可漏补也不写错）。
     */
    private BigDecimal unitCostTimesQty(Map<Long, BigDecimal> defaultAmount,
                                        Map<Long, BigDecimal> defaultQty,
                                        Long materialId, BigDecimal qty) {
        BigDecimal amount = defaultAmount.get(materialId);
        BigDecimal totalQty = defaultQty.get(materialId);
        if (amount == null || totalQty == null || totalQty.signum() == 0 || qty == null || qty.signum() == 0) {
            return null;
        }
        BigDecimal unitCost = amount.divide(totalQty, 6, RoundingMode.HALF_UP);
        return unitCost.multiply(qty).setScale(4, RoundingMode.HALF_UP);
    }

    private boolean isDefaultBatch(String batchNo) {
        return !StringUtils.hasText(batchNo) || DEFAULT_BATCH.equals(batchNo);
    }

    private boolean isReturnDoc(String docNo) {
        return docNo != null && docNo.startsWith("RT");
    }

    private String key(Long materialId, String batchNo) {
        return materialId + "|" + (StringUtils.hasText(batchNo) ? batchNo : DEFAULT_BATCH);
    }
}
