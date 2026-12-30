package com.yichen.mes.openapi.reconcile;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.dto.ErpTransactionDto;
import com.yichen.mes.openapi.mapper.ErpReconcileQueryMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MES ↔ ERP 出入库对账（M106，设计见 {@code docs/erp-stock-reconcile-design.md}）。
 *
 * <p>三段串联：单据 → Outbox 事件 → ERP 流水（带凭证号）。每张单只报一个差异码，按严重度取第一个命中项。
 *
 * <p><b>只读</b>：修复走既有路径（Outbox 重投 / ERP 补账 / 人工改单）。对账页一旦能写库，
 * 校验目标就变成了输入（见 AGENTS 坑 73 的同一教训）。
 *
 * <p><b>ERP 不可达是「降级」不是「差异」</b>：事件层（有没有事件、事件送达没有）不依赖 ERP，
 * 照常给结论；流水层与凭证层一律置 {@link ErpReconcileRow#ERP_UNREACHABLE}。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ErpReconcileService {

    /** 单次扫描上限：超了让用户缩范围，而不是分页后每页各算一份汇总（汇总会漂，坑 64） */
    private static final int MAX_DOCS = 2000;

    /** 数量比较容差：单据与流水都是 4 位小数，容差取 1 厘 */
    private static final BigDecimal QTY_TOLERANCE = new BigDecimal("0.0001");

    private static final String STATUS_SENT = "SENT";

    /**
     * M122 第五态：撤销本地单据（本地红冲）后的事件归档态。
     *
     * <p>这类单据<strong>从未在 ERP 记账过</strong>，比对它等于拿「不存在的业务」对「不存在的流水」，
     * 只会得到一排 ERP_TX_MISSING。正确口径是「单据已作废，不参与比对」——
     * 所以事件全为 IGNORED 时直接判 OK，并在 eventStatus 上如实显示 IGNORED，
     * 不能让用户从看板上以为「事件送达了但 ERP 丢了流水」。
     */
    private static final String STATUS_IGNORED = "IGNORED";
    private static final String STATUS_MISSING = "MISSING";

    private final ErpReconcileQueryMapper queryMapper;
    private final ErpTransactionQueryPort erpPort;

    public ErpReconcileResult reconcile(LocalDate from, LocalDate to, String docType, boolean diffOnly) {
        validate(from, to);

        List<ReconcileDocRow> docs = new ArrayList<>();
        String type = docType == null ? "" : docType.trim().toUpperCase();
        if (type.isEmpty() || ReconcileDocRow.TYPE_ISSUE.equals(type)) {
            docs.addAll(queryMapper.selectIssues(from, to));
        }
        if (type.isEmpty() || ReconcileDocRow.TYPE_RETURN.equals(type)) {
            docs.addAll(queryMapper.selectReturns(from, to));
        }
        if (type.isEmpty() || ReconcileDocRow.TYPE_COMPLETE.equals(type)) {
            docs.addAll(queryMapper.selectCompletions(from, to));
        }
        if (docs.size() > MAX_DOCS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "本次区间共 " + docs.size() + " 张单据，超过单次对账上限 " + MAX_DOCS + "，请缩小日期范围");
        }

        ErpReconcileResult result = new ErpReconcileResult();
        result.setFrom(from);
        result.setTo(to);
        result.setLegacyEvents(queryMapper.countLegacyEvents(from, to));
        result.getSummary().setIssueCount(countType(docs, ReconcileDocRow.TYPE_ISSUE));
        result.getSummary().setReturnCount(countType(docs, ReconcileDocRow.TYPE_RETURN));
        result.getSummary().setCompleteCount(countType(docs, ReconcileDocRow.TYPE_COMPLETE));

        if (docs.isEmpty()) {
            result.setRows(List.of());
            result.setErpReachable(true);
            return result;
        }

        // ---- 事件层：一次取全批事件，按单号分组 ----
        Set<String> docNos = new LinkedHashSet<>();
        for (ReconcileDocRow doc : docs) {
            if (StringUtils.hasText(doc.getDocNo())) {
                docNos.add(doc.getDocNo());
            }
        }
        // doc_no 全为空时不能拼 IN ()（PG 语法错误），直接当「没有事件」
        List<ReconcileEventRow> events = docNos.isEmpty() ? List.of() : queryMapper.selectEvents(docNos);
        Map<String, List<ReconcileEventRow>> eventsByDoc = new LinkedHashMap<>();
        for (ReconcileEventRow event : events) {
            eventsByDoc.computeIfAbsent(event.getDocNo(), k -> new ArrayList<>()).add(event);
        }
        result.setScannedDocs(docs.size());
        result.setScannedEvents(events.size());

        // ---- 只把「事件都已送达」的单号送去 ERP 查流水，减少无效请求 ----
        Set<String> sentDocNos = new LinkedHashSet<>();
        for (String docNo : docNos) {
            List<ReconcileEventRow> own = eventsByDoc.get(docNo);
            if (own != null && !own.isEmpty() && own.stream().allMatch(e -> STATUS_SENT.equals(e.getSendStatus()))) {
                sentDocNos.add(docNo);
            }
        }

        boolean reachable = erpPort.enabled() && !sentDocNos.isEmpty();
        Map<String, List<ErpTransactionDto>> erpByDoc = new LinkedHashMap<>();
        if (!sentDocNos.isEmpty()) {
            if (!erpPort.enabled()) {
                reachable = false;
            } else {
                try {
                    for (ErpTransactionDto tx : erpPort.fetchTransactions(List.copyOf(sentDocNos))) {
                        erpByDoc.computeIfAbsent(tx.getBizNo(), k -> new ArrayList<>()).add(tx);
                    }
                    reachable = true;
                } catch (ErpCallException e) {
                    // ERP 挂了不是账错了：降级为「只判事件层」，页面黄条提示
                    log.warn("对账查询 ERP 流水失败，降级为事件层结论：{}", e.getMessage());
                    reachable = false;
                }
            }
        }
        result.setErpReachable(reachable);

        List<ErpReconcileRow> rows = new ArrayList<>(docs.size());
        for (ReconcileDocRow doc : docs) {
            rows.add(judge(doc, eventsByDoc.get(doc.getDocNo()), erpByDoc.get(doc.getDocNo()), reachable));
        }
        for (ErpReconcileRow row : rows) {
            if (ErpReconcileRow.OK.equals(row.getDiffCode())) {
                result.getSummary().setOkCount(result.getSummary().getOkCount() + 1);
            } else {
                result.getSummary().setDiffCount(result.getSummary().getDiffCount() + 1);
                result.getSummary().getByCode().merge(row.getDiffCode(), 1, Integer::sum);
            }
        }
        result.setRows(diffOnly
                ? rows.stream().filter(r -> !ErpReconcileRow.OK.equals(r.getDiffCode())).toList()
                : rows);
        return result;
    }

    /** 单张单的判定：事件层 → 流水层 → 凭证层，按优先级取第一个命中项 */
    private ErpReconcileRow judge(ReconcileDocRow doc, List<ReconcileEventRow> events,
                                  List<ErpTransactionDto> erpTx, boolean reachable) {
        ErpReconcileRow row = new ErpReconcileRow();
        row.setDocNo(doc.getDocNo());
        row.setDocType(doc.getDocType());
        row.setDocDate(doc.getDocDate());
        row.setWorkOrderDocNo(doc.getWorkOrderDocNo());
        row.setMesQty(doc.getMesQty());
        row.setMesAmount(doc.getMesAmount());
        row.setDocStatus(doc.getDocStatus());

        // ---- 事件层：已撤销本地单据的单据不参与比对（M122）----
        if (events != null && !events.isEmpty()
                && events.stream().allMatch(e -> STATUS_IGNORED.equals(e.getSendStatus()))) {
            row.setEventStatus(STATUS_IGNORED);
            row.setDiffCode(ErpReconcileRow.OK);
            row.setDiffNote("单据已撤销本地作废（ERP 从未记账），不参与比对");
            return row;
        }
        if (events == null || events.isEmpty()) {
            row.setEventStatus(STATUS_MISSING);
            return fail(row, ErpReconcileRow.EVENT_MISSING, "单据已过账，但库里没有对应的 Outbox 事件");
        }
        String worst = worstEventStatus(events);
        row.setEventStatus(worst);
        if (!STATUS_SENT.equals(worst)) {
            ReconcileEventRow bad = events.stream()
                    .filter(e -> !STATUS_SENT.equals(e.getSendStatus()))
                    .findFirst().orElse(events.get(0));
            String note = "事件未送达（" + bad.getSendStatus() + "，topic=" + bad.getTopic()
                    + (bad.getRetryCount() == null ? "" : "，重试 " + bad.getRetryCount() + " 次") + "）";
            if (StringUtils.hasText(bad.getLastError())) {
                note += "：" + bad.getLastError();
            }
            return fail(row, ErpReconcileRow.EVENT_PENDING, note);
        }

        // ---- 流水层 ----
        if (!reachable) {
            return fail(row, ErpReconcileRow.ERP_UNREACHABLE, "ERP 暂不可达，流水与凭证层未核");
        }
        if (erpTx == null || erpTx.isEmpty()) {
            return fail(row, ErpReconcileRow.ERP_TX_MISSING, "事件已送达，但 ERP 查不到该单号的库存流水");
        }

        BigDecimal erpQty = BigDecimal.ZERO;
        BigDecimal erpAmount = BigDecimal.ZERO;
        Set<String> voucherNos = new LinkedHashSet<>();
        boolean anyWithoutVoucher = false;
        for (ErpTransactionDto tx : erpTx) {
            erpQty = erpQty.add(tx.getQuantity() == null ? BigDecimal.ZERO : tx.getQuantity());
            erpAmount = erpAmount.add(tx.getCostAmount() == null ? BigDecimal.ZERO : tx.getCostAmount());
            if (StringUtils.hasText(tx.getVoucherNo())) {
                voucherNos.add(tx.getVoucherNo());
            } else {
                anyWithoutVoucher = true;
            }
        }
        row.setErpQty(erpQty);
        row.setErpAmount(erpAmount);
        row.setVoucherNos(new ArrayList<>(voucherNos));
        row.setErpLines(erpTx);

        BigDecimal expected = expectedNetQty(doc);
        if (expected.subtract(erpQty).abs().compareTo(QTY_TOLERANCE) > 0) {
            return fail(row, ErpReconcileRow.QTY_MISMATCH,
                    "MES 期望净量 " + plain(expected) + " / ERP 净量 " + plain(erpQty));
        }
        if (doc.getMesAmount() != null && doc.getMesAmount().signum() > 0 && erpAmount.signum() == 0) {
            return fail(row, ErpReconcileRow.AMOUNT_MISSING,
                    "MES 已回写成本 " + plain(doc.getMesAmount()) + "，ERP 流水金额为 0");
        }
        if (anyWithoutVoucher) {
            return fail(row, ErpReconcileRow.VOUCHER_MISSING, "ERP 有流水但未记账（无 POSTED 凭证）");
        }
        row.setDiffCode(ErpReconcileRow.OK);
        return row;
    }

    /**
     * 单据的「期望净量」，口径见设计 §4.3。
     *
     * <p>领料单整单红冲（REVERSED）时期望 0：红冲走的是同一 doc_no 的 MATERIAL_RETURNED 事件，
     * ERP 侧出库行与回冲行相加为 0。按 issue_qty 比会把每张红冲单都报成数量不符。
     */
    private BigDecimal expectedNetQty(ReconcileDocRow doc) {
        BigDecimal qty = doc.getMesQty() == null ? BigDecimal.ZERO : doc.getMesQty();
        if (ReconcileDocRow.TYPE_ISSUE.equals(doc.getDocType())) {
            if ("REVERSED".equals(doc.getDocStatus())) {
                return BigDecimal.ZERO;
            }
            return qty.negate();
        }
        // 退料与完工在 ERP 都是入库（正数）
        return qty;
    }

    /** 多条事件取「最差」状态：任一条未 SENT 就说明这批数据没完整到 ERP */
    private String worstEventStatus(List<ReconcileEventRow> events) {
        for (String status : List.of("DEAD", "FAILED", "NEW")) {
            if (events.stream().anyMatch(e -> status.equals(e.getSendStatus()))) {
                return status;
            }
        }
        return STATUS_SENT;
    }

    private ErpReconcileRow fail(ErpReconcileRow row, String code, String note) {
        row.setDiffCode(code);
        row.setDiffNote(note);
        return row;
    }

    private int countType(List<ReconcileDocRow> docs, String type) {
        return (int) docs.stream().filter(d -> type.equals(d.getDocType())).count();
    }

    private void validate(LocalDate from, LocalDate to) {
        if (from == null || to == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择对账日期区间");
        }
        if (from.isAfter(to)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开始日期不能晚于结束日期");
        }
        if (to.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "截止日期不能晚于今天");
        }
    }

    private String plain(BigDecimal value) {
        return value == null ? "0" : value.stripTrailingZeros().toPlainString();
    }
}
