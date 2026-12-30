package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.MaterialReturn;
import com.yichen.mes.execution.entity.MaterialReturnLine;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.mapper.MaterialReturnLineMapper;
import com.yichen.mes.execution.mapper.MaterialReturnMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;

/**
 * 领料成本回写（M21-B）：把 ERP 出库/退料入库回传的金额落到领料行。
 *
 * 为什么不放在 openapi 模块：金额落在 `wo_material_issue_line`，反查规则（按单号+行号定位行）
 * 也属于 execution 的领域知识，openapi 只负责「拿到钱」和「交出去」。
 *
 * 语义差异是刻意的：
 *   - 已发成本 **覆盖写**（一行只出库一次，重投回放同值，累加会翻倍）；
 *   - 已退成本 **累加**（同一原领料行可分次退，各自按原价回冲）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MaterialCostRecorder {

    private final MaterialIssueMapper issueMapper;
    private final MaterialIssueLineMapper issueLineMapper;
    private final MaterialReturnMapper returnMapper;
    private final MaterialReturnLineMapper returnLineMapper;

    /** wo_material_issue_line.batch_no 的列宽 */
    private static final int BATCH_NO_MAX = 64;

    /** 单段备注的上限：remark 是 varchar(500)，留出原有内容的余量 */
    private static final int REMARK_NOTE_MAX = 300;

    /** 记已发成本：覆盖写，amount 为空按 0 处理 */
    public void recordIssuedCost(Long issueLineId, BigDecimal amount) {
        if (issueLineId == null) {
            log.warn("记录已发成本缺少领料行 id，已跳过：amount={}", amount);
            return;
        }
        issueLineMapper.setIssuedCost(issueLineId, amount == null ? BigDecimal.ZERO : amount);
    }

    /**
     * 批次按 ERP 实际出库校准回写（M111）。
     *
     * <p>MES 领料时自造的批次（如 {@code MAT-001-20261216-9001}）在 ERP 里往往没有对应的批次桶，
     * 出库被 30001 拒后降级为 FIFO 跨批，ERP 会返回真实动到的批次串——这里把它写回领料行，
     * 并在 {@code remark} 留痕「原批次 → ERP 批次」，供仓库事后对齐实物与 M112 的批次主数据同步。
     *
     * <p>两个长度防线都是必需的：{@code batch_no} 是 varchar(64)，{@code remark} 是 varchar(500)，
     * 跨批出库可能涉及十几个批次，直接拼会超长 → update 报错 → 整个事件重试到 DEAD。
     */
    public void recordIssuedBatch(Long issueLineId, String erpBatchNos, String mesBatchNo) {
        if (issueLineId == null || !StringUtils.hasText(erpBatchNos)) {
            return;
        }
        String batches = erpBatchNos.trim();
        issueLineMapper.setBatch(issueLineId, truncate(batches, BATCH_NO_MAX));
        issueLineMapper.appendRemark(issueLineId,
                truncate("[M111] 批次按 ERP 校准：" + mesBatchNo + " → " + batches, REMARK_NOTE_MAX));
    }

    /**
     * M124：成本没回写成时留痕（行数不一致、ERP 未回行明细）。
     *
     * <p>为什么不直接抛：库存与凭证已经在 ERP 落账，回执少一段明细不该把事件重试到 DEAD。
     * 留痕让缺口台账「原因」列能说清是「ERP 没给行成本」而不是「事件没成功」。</p>
     */
    public void markCostPending(Long issueLineId, String note) {
        if (issueLineId == null || !StringUtils.hasText(note)) {
            return;
        }
        issueLineMapper.appendRemark(issueLineId, truncate("[M124] " + note, REMARK_NOTE_MAX));
    }

    private String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 累加已退成本：amount 为空或 ≤0 时跳过（退料金额正常为正） */    public void addReturnedCost(Long issueLineId, BigDecimal amount) {
        if (issueLineId == null || amount == null || amount.signum() <= 0) {
            log.warn("记录已退成本参数无效，已跳过：issueLineId={}, amount={}", issueLineId, amount);
            return;
        }
        issueLineMapper.addReturnedCost(issueLineId, amount);
    }

    /**
     * 老载荷（M21-B 之前入队的事件）没有 issueLineId：按「领料单号 + 行号」反查。
     * 查不到返回 null，由调用方决定跳过（成本可事后回填，不能因此让库存投递失败）。
     */
    public Long resolveIssueLineId(String issueDocNo, Integer lineNo) {
        if (!StringUtils.hasText(issueDocNo) || lineNo == null) {
            return null;
        }
        MaterialIssue issue = issueMapper.selectOne(Wrappers.<MaterialIssue>lambdaQuery()
                .eq(MaterialIssue::getDocNo, issueDocNo)
                .last("LIMIT 1"));
        if (issue == null) {
            return null;
        }
        MaterialIssueLine line = issueLineMapper.selectOne(Wrappers.<MaterialIssueLine>lambdaQuery()
                .eq(MaterialIssueLine::getIssueId, issue.getId())
                .eq(MaterialIssueLine::getLineNo, lineNo)
                .last("LIMIT 1"));
        return line == null ? null : line.getId();
    }

    /** 退料单号 + 退料行号 → 原领料行 id（老载荷兜底） */
    public Long resolveIssueLineIdFromReturn(String returnDocNo, Integer returnLineNo) {
        if (!StringUtils.hasText(returnDocNo) || returnLineNo == null) {
            return null;
        }
        MaterialReturn header = returnMapper.selectOne(Wrappers.<MaterialReturn>lambdaQuery()
                .eq(MaterialReturn::getDocNo, returnDocNo)
                .last("LIMIT 1"));
        if (header == null) {
            return null;
        }
        MaterialReturnLine line = returnLineMapper.selectOne(Wrappers.<MaterialReturnLine>lambdaQuery()
                .eq(MaterialReturnLine::getReturnId, header.getId())
                .eq(MaterialReturnLine::getLineNo, returnLineNo)
                .last("LIMIT 1"));
        return line == null ? null : line.getIssueLineId();
    }
}
