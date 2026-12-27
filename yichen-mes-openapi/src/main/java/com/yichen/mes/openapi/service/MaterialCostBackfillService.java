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
import com.yichen.mes.openapi.dto.ErpCostDto;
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

/**
 * 领料成本历史回填（M21-B）：M21-B 之前发料/退料的单据没有金额，
 * 用 ERP 的成本回读接口按单号补齐。
 *
 * 规则：
 *   - 领料单（MB/MR）：ERP `OUT` 流水按 (物料, 批次) 聚合 → **覆盖**写 `issued_cost_amount`；
 *   - 退料单（RT）：ERP `IN` 流水按原领料行（`wo_material_return_line.issue_line_id`）→ **累加** `returned_cost_amount`；
 *   - 查不到流水的单号进 `missing`（多半是从未推送成功），不写 0、不报错。
 *
 * 覆盖 + 累加混用是刻意的：重跑回填对领料单幂等（同值覆盖），对退料单会重复累加——
 * 所以退料单回填前先看该行已有金额，**已大于 0 就跳过**（宁可漏补也不刷错）。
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

    @Data
    public static class Result {
        private int requested;
        private int priced;
        private int skipped;
        /** 按「物料级 DEFAULT 单价 × 本行数量」兜底补上的行数（MES 有批次、ERP 记 DEFAULT） */
        private int fallback;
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

        List<ErpCostDto> costs = client.fetchCosts(wanted);
        Map<String, List<ErpCostDto>> byBizNo = new HashMap<>();
        for (ErpCostDto c : costs) {
            byBizNo.computeIfAbsent(c.getBizNo(), k -> new ArrayList<>()).add(c);
        }

        for (String docNo : wanted) {
            List<ErpCostDto> rows = byBizNo.get(docNo);
            if (rows == null || rows.isEmpty()) {
                result.getMissing().add(docNo);
                continue;
            }
            if (isReturnDoc(docNo)) {
                result.setPriced(result.getPriced() + backfillReturn(docNo, rows, result));
            } else {
                result.setPriced(result.getPriced() + backfillIssue(docNo, rows, result));
            }
        }
        return result;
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

    /** 退料单：按 issueLineId 累加 IN 金额；该行已有金额则跳过（避免重复累加）。批次对不上时同款兜底。 */
    private int backfillReturn(String docNo, List<ErpCostDto> rows, Result result) {
        MaterialReturn header = returnMapper.selectOne(Wrappers.<MaterialReturn>lambdaQuery()
                .eq(MaterialReturn::getDocNo, docNo).last("LIMIT 1"));
        if (header == null) {
            return 0;
        }
        Map<String, BigDecimal> amountByKey = new LinkedHashMap<>();
        Map<Long, BigDecimal> defaultAmount = new LinkedHashMap<>();
        Map<Long, BigDecimal> defaultQty = new LinkedHashMap<>();
        for (ErpCostDto row : rows) {
            if (!"IN".equals(row.getDirection())) {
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
        List<MaterialReturnLine> lines = returnLineMapper.selectList(Wrappers.<MaterialReturnLine>lambdaQuery()
                .eq(MaterialReturnLine::getReturnId, header.getId())
                .orderByAsc(MaterialReturnLine::getLineNo));
        int priced = 0;
        LinkedHashSet<String> used = new LinkedHashSet<>();
        for (MaterialReturnLine line : lines) {
            if (line.getIssueLineId() == null) {
                continue;
            }
            String key = key(line.getMaterialId(), line.getBatchNo());
            BigDecimal amount = amountByKey.get(key);
            boolean fallback = false;
            if (amount == null) {
                amount = unitCostTimesQty(defaultAmount, defaultQty, line.getMaterialId(), line.getQty());
                fallback = amount != null;
            } else if (!used.add(key)) {
                continue;
            }
            if (amount == null || amount.signum() == 0) {
                continue;
            }
            MaterialIssueLine issueLine = issueLineMapper.selectById(line.getIssueLineId());
            if (issueLine == null) {
                continue;
            }
            if (issueLine.getReturnedCostAmount() != null && issueLine.getReturnedCostAmount().signum() > 0) {
                result.setSkipped(result.getSkipped() + 1);
                continue;
            }
            issueLineMapper.addReturnedCost(line.getIssueLineId(), amount);
            priced++;
            if (fallback) {
                result.setFallback(result.getFallback() + 1);
            }
        }
        return priced;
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
