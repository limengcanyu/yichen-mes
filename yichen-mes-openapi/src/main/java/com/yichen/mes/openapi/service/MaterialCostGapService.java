package com.yichen.mes.openapi.service;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.OutboxRepushRequest;
import com.yichen.mes.execution.dto.OutboxRepushResult;
import com.yichen.mes.execution.service.OutboxOpsService;
import com.yichen.mes.openapi.dto.CostGapBackfillResult;
import com.yichen.mes.openapi.dto.CostGapPage;
import com.yichen.mes.openapi.dto.CostGapRepushResult;
import com.yichen.mes.openapi.dto.CostGapRow;
import com.yichen.mes.openapi.dto.GapEventRow;
import com.yichen.mes.openapi.mapper.MaterialCostGapQueryMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import static com.yichen.mes.openapi.outbox.OutboxDispatcher.TOPIC_MATERIAL_ISSUED;

/**
 * 领料成本缺口台账与一键补齐（M107）。设计见 docs/material-cost-gap-design.md。
 *
 * <p>「缺成本」是派生事实（金额为 0 且有实发量），不落表也不缓存——这样它永远与源数据一致。
 * 事件状态只在展示时补一次，用来分辨「没推成功」和「推成功但没回写」。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MaterialCostGapService {

    /** 与 MaterialCostBackfillService 的上限一致 */
    private static final int MAX_DOCS = 50;
    private static final int MAX_PAGE_SIZE = 200;

    private static final String STATE_SENT = "SENT";
    private static final String STATE_PENDING = "PENDING";
    private static final String STATE_DEAD = "DEAD";
    private static final String STATE_NONE = "NONE";

    private final MaterialCostGapQueryMapper gapMapper;
    private final MaterialCostBackfillService backfillService;
    private final OutboxOpsService outboxOpsService;

    public CostGapPage page(long pageNum, long pageSize, String docNo,
                           String workOrderDocNo, String materialCode) {
        long num = Math.max(1, pageNum);
        long size = Math.min(Math.max(1, pageSize), MAX_PAGE_SIZE);
        String d = trimToNull(docNo);
        String w = trimToNull(workOrderDocNo);
        String m = trimToNull(materialCode);

        CostGapPage page = new CostGapPage();
        page.setPageNum(num);
        page.setPageSize(size);
        CostGapPage.Summary summary = gapMapper.selectGapSummary(d, w, m);
        page.setSummary(summary == null ? new CostGapPage.Summary() : summary);
        page.setTotal(page.getSummary().getGapLines());
        if (page.getTotal() == 0) {
            return page;
        }

        int limit = (int) size;
        int offset = (int) ((num - 1) * size);
        List<CostGapRow> rows = gapMapper.selectGapRows(d, w, m, limit, offset);
        fillEventStates(rows);
        page.setRecords(rows);
        return page;
    }

    /**
     * 一键补齐：不给单号就补台账里的全部单号（上限 50，超了截断并告知）。
     * 补齐后立刻回查缺口行数——这是唯一的收敛证明。
     */
    public CostGapBackfillResult backfill(List<String> docNos) {
        CostGapBackfillResult result = new CostGapBackfillResult();
        List<String> wanted;
        if (docNos == null || docNos.stream().noneMatch(StringUtils::hasText)) {
            List<String> fromLedger = gapMapper.selectGapDocNos(MAX_DOCS + 1);
            if (fromLedger.size() > MAX_DOCS) {
                result.setTruncated(true);
                wanted = new ArrayList<>(fromLedger.subList(0, MAX_DOCS));
            } else {
                wanted = fromLedger;
            }
        } else {
            wanted = docNos.stream().filter(StringUtils::hasText)
                    .map(String::trim).distinct().toList();
            if (wanted.size() > MAX_DOCS) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "单号最多 " + MAX_DOCS + " 个，本次 " + wanted.size() + " 个");
            }
        }
        result.setRequestedDocs(wanted.size());
        if (wanted.isEmpty()) {
            result.setGapLinesAfter(currentGapLines());
            return result;
        }

        MaterialCostBackfillService.Result priced = backfillService.backfill(wanted);
        result.setPricedLines(priced.getPriced());
        // M109：priced 现在是「领料补齐 + 退料纠正」之和，两个分量单列，前端文案才说得清
        result.setReturnCorrectedLines(priced.getReturnCorrected());
        result.setIssuePricedLines(priced.getPriced() - priced.getReturnCorrected());
        result.setSkippedLines(priced.getSkipped());
        result.setFallbackLines(priced.getFallback());
        result.setMissingDocs(priced.getMissing() == null ? new ArrayList<>() : priced.getMissing());
        result.setGapLinesAfter(currentGapLines());
        log.info("成本缺口一键补齐：请求 {} 张，priced={}（领料 {} + 退料纠正 {}，其中批次兜底 {}），skipped={}，missing={}，剩余缺口 {} 行{}",
                wanted.size(), priced.getPriced(), result.getIssuePricedLines(), priced.getReturnCorrected(),
                priced.getFallback(), priced.getSkipped(),
                priced.getMissing() == null ? 0 : priced.getMissing().size(),
                result.getGapLinesAfter(), result.isTruncated() ? "（单号已截断到 50）" : "");
        return result;
    }

    /**
     * 一键重推 DEAD 事件（M108）。设计见 docs/cost-gap-repush-design.md。
     *
     * <p>不新造重投机制：挑出可重投的事件 id，交给 {@link OutboxOpsService#retryBatch} 把
     * FAILED/DEAD 重置为 NEW，再同步触发一轮投递，最后回查缺口行数。
     * 重推安全的前提是 ERP 写接口按「单号 + 行号」幂等（重投用落库 payload，请求指纹不变）。
     */
    public CostGapRepushResult repush(List<String> docNos) {
        CostGapRepushResult result = new CostGapRepushResult();
        List<String> wanted;
        if (docNos == null || docNos.stream().noneMatch(StringUtils::hasText)) {
            List<String> fromLedger = gapMapper.selectDeadGapDocNos(MAX_DOCS + 1);
            if (fromLedger.size() > MAX_DOCS) {
                result.setTruncated(true);
                wanted = new ArrayList<>(fromLedger.subList(0, MAX_DOCS));
            } else {
                wanted = fromLedger;
            }
        } else {
            wanted = docNos.stream().filter(StringUtils::hasText)
                    .map(String::trim).distinct().toList();
            if (wanted.size() > MAX_DOCS) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "单号最多 " + MAX_DOCS + " 个，本次 " + wanted.size() + " 个");
            }
        }
        result.setRequestedDocs(wanted.size());
        if (wanted.isEmpty()) {
            result.setGapLinesAfter(currentGapLines());
            return result;
        }

        // 「一条事件都没有」必须单独报出来：这些单重推也无从下手，只能人工处理
        java.util.Set<String> withAnyEvent = new java.util.HashSet<>(gapMapper.selectDocNosWithAnyEvent(wanted));
        result.setDocsWithoutEvent(wanted.stream().filter(d -> !withAnyEvent.contains(d)).toList());

        // M110：重推收敛到通用实现（重置 + 同步投递一轮 + 回查现状），这里只做「缺口语义」的映射。
        // includeFailed=true 与 M108 的 selectRetryableEventIds（取 FAILED/DEAD）等价，不能只推 DEAD，
        // 否则「上次失败还在退避」的事件会从重推范围里消失。
        OutboxRepushRequest repushRequest = new OutboxRepushRequest();
        repushRequest.setTopic(TOPIC_MATERIAL_ISSUED);
        repushRequest.setDocNos(wanted);
        repushRequest.setIncludeFailed(true);
        repushRequest.setLimit(MAX_DOCS);
        OutboxRepushResult repush = outboxOpsService.repush(repushRequest);
        result.setEventsReset(repush.getReset());
        result.setEventsSkipped(repush.getSkipped());
        // -1 = 没装配投递器（切片测试）：对外仍按 0 报，语义是「本轮没投出去」
        result.setDispatched(Math.max(repush.getDispatched(), 0));
        result.setGapLinesAfter(currentGapLines());
        log.info("成本缺口重推 DEAD：请求 {} 张，重置 {} 条（跳过 {}），本轮投递成功 {} 条，无事件单号 {}，剩余缺口 {} 行{}",
                wanted.size(), result.getEventsReset(), result.getEventsSkipped(), result.getDispatched(),
                result.getDocsWithoutEvent().size(), result.getGapLinesAfter(),
                result.isTruncated() ? "（单号已截断到 50）" : "");
        return result;
    }

    private long currentGapLines() {
        CostGapPage.Summary s = gapMapper.selectGapSummary(null, null, null);
        return s == null ? 0 : s.getGapLines();
    }
    /** 批量补事件状态：同一单号多事件取「最差」，DEAD > PENDING(NEW/FAILED) > SENT（设计 §5） */
    private void fillEventStates(List<CostGapRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        LinkedHashSet<String> docNos = new LinkedHashSet<>();
        for (CostGapRow row : rows) {
            if (StringUtils.hasText(row.getIssueDocNo())) {
                docNos.add(row.getIssueDocNo());
            }
        }
        Map<String, String> stateByDoc = new HashMap<>();
        // 错误原因跟随「最差那条事件」一起取：重推后仍失败时，用户靠它判断该补库存还是改主数据
        Map<String, String> errorByDoc = new HashMap<>();
        if (!docNos.isEmpty()) {
            for (GapEventRow e : gapMapper.selectIssueEvents(docNos)) {
                String state = toState(e.getSendStatus());
                String prev = stateByDoc.get(e.getDocNo());
                // 平手保留先出现的那条（与原来 merge(worse) 的语义一致）
                if (prev == null || rank(state) > rank(prev)) {
                    stateByDoc.put(e.getDocNo(), state);
                    errorByDoc.put(e.getDocNo(), e.getLastError());
                }
            }
        }
        for (CostGapRow row : rows) {
            row.setEventState(stateByDoc.getOrDefault(row.getIssueDocNo(), STATE_NONE));
            row.setEventError(errorByDoc.get(row.getIssueDocNo()));
            row.setGapReason(reasonOf(row));
        }
    }

    /**
     * 缺口原因（M124）：把「事件没成功」和「事件成功但成本没回写」分开。
     *
     * <p>两者处置完全不同——前者重推（{@code cost-gaps/repush}），后者回填（{@code cost-gaps/backfill}）。
     * 混成一条「缺成本」会让用户对着「ERP 没收到」的单点「回填」，点了也没用。
     * 第三类 {@code LEGACY_NO_LINE_COST} 是 M121 前退货回执没有行成本的既成事实，只展示不提供动作。</p>
     */
    private static String reasonOf(CostGapRow row) {
        if (!STATE_SENT.equals(row.getEventState())) {
            return "EVENT_FAILED";
        }
        if (!"RETURN".equals(row.getGapType())) {
            return "COST_MISSING";
        }
        // 退货类：事件成功且发料成本已知，缺口只可能来自「退货回执当时没有行成本」（M121 之前）
        return "LEGACY_NO_LINE_COST";
    }

    private static String toState(String sendStatus) {
        if (sendStatus == null) {
            return STATE_PENDING;
        }
        return switch (sendStatus) {
            case "SENT" -> STATE_SENT;
            case "DEAD" -> STATE_DEAD;
            default -> STATE_PENDING; // NEW / FAILED / 重试中
        };
    }

    private static int rank(String state) {
        return switch (state) {
            case STATE_DEAD -> 3;
            case STATE_PENDING -> 2;
            case STATE_SENT -> 1;
            default -> 0;
        };
    }

    private static String trimToNull(String s) {
        return StringUtils.hasText(s) ? s.trim() : null;
    }
}
