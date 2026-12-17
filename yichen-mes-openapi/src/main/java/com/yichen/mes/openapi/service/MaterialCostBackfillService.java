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

    /** 领料单：按 (物料, 批次) 聚合 OUT 金额后覆盖写 */
    private int backfillIssue(String docNo, List<ErpCostDto> rows, Result result) {
        MaterialIssue issue = issueMapper.selectOne(Wrappers.<MaterialIssue>lambdaQuery()
                .eq(MaterialIssue::getDocNo, docNo).last("LIMIT 1"));
        if (issue == null) {
            return 0;
        }
        Map<String, BigDecimal> amountByKey = new LinkedHashMap<>();
        for (ErpCostDto row : rows) {
            if (!"OUT".equals(row.getDirection())) {
                continue;
            }
            amountByKey.merge(key(row.getMaterialId(), row.getBatchNo()),
                    row.getCostAmount() == null ? BigDecimal.ZERO : row.getCostAmount(), BigDecimal::add);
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
            if (amount == null || !used.add(key)) {
                // 同键多行：金额只给第一行（ERP 流水无法再细分），其余跳过并在日志点名
                continue;
            }
            if (line.getIssuedCostAmount() != null && line.getIssuedCostAmount().signum() > 0
                    && line.getIssuedCostAmount().compareTo(amount) == 0) {
                result.setSkipped(result.getSkipped() + 1);
                continue;
            }
            issueLineMapper.setIssuedCost(line.getId(), amount);
            priced++;
        }
        return priced;
    }

    /** 退料单：按 issueLineId 累加 IN 金额；该行已有金额则跳过（避免重复累加） */
    private int backfillReturn(String docNo, List<ErpCostDto> rows, Result result) {
        MaterialReturn header = returnMapper.selectOne(Wrappers.<MaterialReturn>lambdaQuery()
                .eq(MaterialReturn::getDocNo, docNo).last("LIMIT 1"));
        if (header == null) {
            return 0;
        }
        Map<String, BigDecimal> amountByKey = new LinkedHashMap<>();
        for (ErpCostDto row : rows) {
            if (!"IN".equals(row.getDirection())) {
                continue;
            }
            amountByKey.merge(key(row.getMaterialId(), row.getBatchNo()),
                    row.getCostAmount() == null ? BigDecimal.ZERO : row.getCostAmount(), BigDecimal::add);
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
            String key = key(line.getMaterialId(), line.getBatchNo());
            BigDecimal amount = amountByKey.get(key);
            if (amount == null || !used.add(key) || line.getIssueLineId() == null) {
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
        }
        return priced;
    }

    private boolean isReturnDoc(String docNo) {
        return docNo != null && docNo.startsWith("RT");
    }

    private String key(Long materialId, String batchNo) {
        return materialId + "|" + (StringUtils.hasText(batchNo) ? batchNo : DEFAULT_BATCH);
    }
}
