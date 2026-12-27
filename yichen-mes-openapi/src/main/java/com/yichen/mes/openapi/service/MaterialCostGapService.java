package com.yichen.mes.openapi.service;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.openapi.dto.CostGapBackfillResult;
import com.yichen.mes.openapi.dto.CostGapPage;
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
        result.setSkippedLines(priced.getSkipped());
        result.setFallbackLines(priced.getFallback());
        result.setMissingDocs(priced.getMissing() == null ? new ArrayList<>() : priced.getMissing());
        result.setGapLinesAfter(currentGapLines());
        log.info("成本缺口一键补齐：请求 {} 张，priced={}（其中批次兜底 {}），skipped={}，missing={}，剩余缺口 {} 行{}",
                wanted.size(), priced.getPriced(), priced.getFallback(), priced.getSkipped(),
                priced.getMissing() == null ? 0 : priced.getMissing().size(),
                result.getGapLinesAfter(), result.isTruncated() ? "（单号已截断到 50）" : "");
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
        if (!docNos.isEmpty()) {
            for (GapEventRow e : gapMapper.selectIssueEvents(docNos)) {
                String state = toState(e.getSendStatus());
                stateByDoc.merge(e.getDocNo(), state, MaterialCostGapService::worse);
            }
        }
        for (CostGapRow row : rows) {
            row.setEventState(stateByDoc.getOrDefault(row.getIssueDocNo(), STATE_NONE));
        }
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

    /** 取更需要处理的那一个 */
    private static String worse(String a, String b) {
        return rank(a) >= rank(b) ? a : b;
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
