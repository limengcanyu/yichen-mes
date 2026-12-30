package com.yichen.mes.openapi.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.service.MaterialCostRecorder;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpSubcontractIssueRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractIssueResponse;
import com.yichen.mes.openapi.dto.MaterialIssuedPayload;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import com.yichen.mes.openapi.service.FinishedCostRevaluator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * MATERIAL_ISSUED → ERP 领料出库。
 *
 * 按行推送（ERP 写接口一次只能一个物料），幂等键 MR:单号:行号。
 * 部分成功时整条事件仍标 FAILED 重试，已成功的行会被 ERP 幂等拦下，最终一致。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MaterialIssueHandler {

    private final ObjectMapper objectMapper;
    private final ErpOpenApiClient client;
    private final ErpIntegrationProperties properties;
    private final MaterialCostRecorder costRecorder;
    private final FinishedCostRevaluator costRevaluator;

    /**
     * @return 投递结果说明，用于日志追溯
     * @throws ErpCallException 失败时抛出，retryable 决定是否重试
     */
    public String handle(OutboxEvent event) {
        MaterialIssuedPayload payload = parse(event.getPayload());
        if (!StringUtils.hasText(payload.getIssueDocNo())) {
            throw new ErpCallException(-1, "Outbox 载荷缺少 issueDocNo", false);
        }
        if (payload.getLines() == null || payload.getLines().isEmpty()) {
            throw new ErpCallException(-1, "领料单 " + payload.getIssueDocNo() + " 没有明细行", false);
        }
        // M119 分流：委外发料走 ERP 委外发料接口（只写 SUBCON_OUT、只记一次 1405），
        // 不能落到下面的逐行 /inventory/outbound —— 两条路都走等于双扣库存、双记成本
        if (MaterialIssue.SCENE_SUBCONTRACT.equals(payload.getScene())) {
            return handleSubcontract(payload);
        }
        Long warehouseId = properties.getDefaultIssueWarehouseId();
        if (warehouseId == null) {
            throw new ErpCallException(-1, "未配置 yichen.mes.erp.default-issue-warehouse-id，无法出库", false);
        }

        List<String> bizNos = new ArrayList<>();
        int idempotentHits = 0;
        int fallbackRows = 0;
        for (MaterialIssuedPayload.Line line : payload.getLines()) {
            if (line.getMaterialId() == null || line.getLineNo() == null) {
                throw new ErpCallException(-1, "领料单 " + payload.getIssueDocNo() + " 存在缺少物料或行号的明细", false);
            }
            BigDecimal quantity = line.getQuantity() == null ? BigDecimal.ZERO : line.getQuantity();
            if (quantity.compareTo(BigDecimal.ZERO) <= 0) {
                throw new ErpCallException(-1, "领料单 " + payload.getIssueDocNo() + " 行 " + line.getLineNo()
                        + " 数量必须大于 0", false);
            }

            StockWriteResponse response;
            try {
                response = client.outbound(buildRequest(payload, line, warehouseId, line.getBatchNo()));
            } catch (ErpCallException e) {
                if (!shouldFallback(line, e)) {
                    throw e;
                }
                fallbackRows++;
                response = outboundWithBatchFallback(payload, line, warehouseId, e);
                // 回写 ERP 实际批次（失败只记日志：库存已经出库，不能因此让事件重试到 DEAD）
                recordBatch(payload.getIssueDocNo(), line, response);
            }
            bizNos.add(response.getBizNo());
            if (response.isIdempotent()) {
                idempotentHits++;
            }
            // M21-B：把 ERP 过账金额落到领料行。成本回写失败不能拖垮库存投递——
            // 库存已经出库了，这里抛异常会让事件重试到 DEAD，金额还能用回填接口补
            recordCost(payload.getIssueDocNo(), line, response);
        }
        log.info("领料单 {} 出库成功：{} 行，bizNos={}，幂等命中 {} 行{}",
                payload.getIssueDocNo(), payload.getLines().size(), bizNos, idempotentHits,
                fallbackRows > 0 ? "，批次降级 " + fallbackRows + " 行" : "");
        // M22-B：成本补齐后，若该工单的成品是按默认价暂估入库的，顺手纠正一次。
        // 内部已 try/catch 且只在「已完工 + 未归集 + 净额完整」时才真正发请求
        if (payload.getWorkOrderDocNo() != null) {
            costRevaluator.tryAutoRevalue(payload.getWorkOrderDocNo());
        }
        return "bizNos=" + bizNos
                + (idempotentHits > 0 ? "（幂等命中 " + idempotentHits + " 行）" : "")
                + (fallbackRows > 0 ? "，批次降级 " + fallbackRows + " 行（MES 自造批次在 ERP 无可用量，"
                        + "已按 FIFO 跨批出库并回写 ERP 实际批次）" : "");
    }

    /**
     * M119 委外发料：整单一次提交给 ERP，幂等键 {@code MSI:领料单号}。
     *
     * <p>成本回写：M119 时 ERP 只回整单合计，MES 无法按行落账（硬摊有尾差），于是留了「等收货再回写」——
     * 但 M120 只做了收货，这条没落地，委外发料的 {@code issued_cost_amount} 一直是 0，
     * 表现为「退了 2 件有成本、发了 6 件没成本」。M124 起 ERP 回执带 {@code lines[]}（行成本本就存在库里），
     * 这里按请求顺序逐行落账；行数对不齐时整批不回写、只留痕，交给回填接口按单号补。</p>
     */
    private String handleSubcontract(MaterialIssuedPayload payload) {
        if (!StringUtils.hasText(payload.getSubcontractNo())) {
            throw new ErpCallException(-1, "委外发料单 " + payload.getIssueDocNo() + " 缺少 ERP 委外单号", false);
        }
        List<ErpSubcontractIssueRequest.Line> lines = new ArrayList<>();
        for (MaterialIssuedPayload.Line line : payload.getLines()) {
            if (line.getMaterialId() == null) {
                throw new ErpCallException(-1, "委外发料单 " + payload.getIssueDocNo() + " 存在缺少物料的明细", false);
            }
            BigDecimal quantity = line.getQuantity() == null ? BigDecimal.ZERO : line.getQuantity();
            if (quantity.compareTo(BigDecimal.ZERO) <= 0) {
                throw new ErpCallException(-1, "委外发料单 " + payload.getIssueDocNo() + " 行 " + line.getLineNo()
                        + " 数量必须大于 0", false);
            }
            ErpSubcontractIssueRequest.Line req = new ErpSubcontractIssueRequest.Line();
            req.setMaterialId(line.getMaterialId());
            req.setQuantity(quantity);
            req.setBatchNo(line.getBatchNo());
            lines.add(req);
        }
        ErpSubcontractIssueRequest request = new ErpSubcontractIssueRequest();
        request.setIdempotencyKey("MSI:" + payload.getIssueDocNo());
        // M124：对方单号随单提交，ERP 落 pur_subcontract_issue.external_no，回填与对账靠它精确匹配
        request.setExternalNo(payload.getIssueDocNo());
        request.setIssueDate(LocalDate.now());
        request.setLines(lines);

        ErpSubcontractIssueResponse response = client.subcontractIssue(payload.getSubcontractNo(), request);
        log.info("委外发料单 {} → ERP 委外单 {} 发料成功：发料单号 {}，{} 行，成本 {}",
                payload.getIssueDocNo(), payload.getSubcontractNo(), response.getIssueNo(),
                response.getPostedLines(), response.getTotalCostAmount());
        applySubcontractCosts(payload, response);
        return "issueNo=" + response.getIssueNo() + "，postedLines=" + response.getPostedLines()
                + "，cost=" + response.getTotalCostAmount()
                + (response.isIdempotent() ? "（幂等命中）" : "");
    }

    /**
     * M124 委外发料成本按行落账。
     *
     * <p>对齐方式：ERP 过账时按请求顺序编 {@code lineNo} 1..N，所以用<b>下标</b>对齐
     * （两边行号体系不同，按 {@code lineNo} 硬配会串行）。两道防线：</p>
     * <ul>
     *   <li>行数不等 → 整批不回写，逐行留痕「ERP 回 N 行 / 请求 M 行」；</li>
     *   <li>找不到领料行 → 跳过该行、其余照写（宁可少一行也不写错行）。</li>
     * </ul>
     * <p>不抛异常：库存与凭证已在 ERP 落账，这里失败只该留痕，不该把事件重试到 DEAD。</p>
     */
    private void applySubcontractCosts(MaterialIssuedPayload payload, ErpSubcontractIssueResponse response) {
        List<ErpSubcontractIssueResponse.IssueLine> erpLines = response.getLines();
        List<MaterialIssuedPayload.Line> mesLines = payload.getLines();
        if (erpLines == null || erpLines.isEmpty()) {
            log.warn("[M124] 委外发料单 {} 的 ERP 回执没有行成本（cost={}），成本留待回填",
                    payload.getIssueDocNo(), response.getTotalCostAmount());
            markPending(mesLines, "ERP 回执未回行成本，成本留待回填");
            return;
        }
        if (erpLines.size() != mesLines.size()) {
            log.warn("[M124] 委外发料单 {} 行数不一致（ERP {} / MES {}），整批不回写，留待回填",
                    payload.getIssueDocNo(), erpLines.size(), mesLines.size());
            markPending(mesLines, "ERP 回 " + erpLines.size() + " 行 / MES " + mesLines.size()
                    + " 行，成本留待回填");
            return;
        }
        int applied = 0;
        for (int i = 0; i < mesLines.size(); i++) {
            MaterialIssuedPayload.Line mesLine = mesLines.get(i);
            ErpSubcontractIssueResponse.IssueLine erpLine = erpLines.get(i);
            Long lineId = mesLine.getIssueLineId() != null
                    ? mesLine.getIssueLineId()
                    : costRecorder.resolveIssueLineId(payload.getIssueDocNo(), mesLine.getLineNo());
            if (lineId == null) {
                log.warn("[M124] 委外发料单 {} 行 {} 找不到领料行，该行成本未回写：cost={}",
                        payload.getIssueDocNo(), mesLine.getLineNo(), erpLine.getCostAmount());
                continue;
            }
            costRecorder.recordIssuedCost(lineId, erpLine.getCostAmount());
            applied++;
        }
        log.info("[M124] 委外发料单 {} 成本按行回写：{}/{} 行，合计 {}",
                payload.getIssueDocNo(), applied, mesLines.size(),
                erpLines.stream().map(ErpSubcontractIssueResponse.IssueLine::getCostAmount)
                        .filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    /** 逐行留痕（找不到行 id 的跳过——没有 id 就没法写 remark） */
    private void markPending(List<MaterialIssuedPayload.Line> mesLines, String note) {
        for (MaterialIssuedPayload.Line line : mesLines) {
            if (line.getIssueLineId() == null) {
                continue;
            }
            try {
                costRecorder.markCostPending(line.getIssueLineId(), note);
            } catch (Exception e) {
                log.warn("[M124] 留痕失败（不影响投递）：lineId={}, note={}", line.getIssueLineId(), note, e);
            }
        }
    }

    /**
     * M111 降级判据：五个条件全满足才换方式重试一次，缺一条就把原错误抛回去。
     *
     * <ul>
     *   <li>开关开着——关掉即回到「批次对不上就卡死」的老行为；</li>
     *   <li>本次确实带了批次——本来没带批次时 ERP 已经按 FIFO 跨批了，再试一次没有意义；</li>
     *   <li>没有序列号——序列号物料必须整件指定，跨批分配会破坏「哪几件出库」的事实；</li>
     *   <li>错误码是 30001——用错误码而不是 {@code retryable} 判定：30001 在客户端被归为可重试
     *       （质量放行场景的并发抢库存），但「可重试」和「换个方式能成功」是两件事；</li>
     *   <li>本行只降一次——降级请求自己失败时不会再降级（见 {@link #outboundWithBatchFallback}）。</li>
     * </ul>
     */
    private boolean shouldFallback(MaterialIssuedPayload.Line line, ErpCallException e) {
        return properties.isIssueBatchFallback()
                && StringUtils.hasText(line.getBatchNo())
                && !StringUtils.hasText(line.getSerialNos())
                && e.getCode() == ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;
    }

    /**
     * 不带批次再试一次：ERP 侧 {@code batchNo} 为空即跨批扣减（{@code InventoryService.issue}），
     * 返回的 {@code batchNos} 是这条明细真实动到的批次串。
     *
     * <p>幂等键保持不变（{@code MR:单号:行号}）——首次已被 ERP 以 30001 拒掉、库存未动；
     * 若上一轮其实是「超时但成功」，同键会被 ERP 幂等拦下并回放结果，不会重复扣减。
     */
    private StockWriteResponse outboundWithBatchFallback(MaterialIssuedPayload payload,
                                                         MaterialIssuedPayload.Line line,
                                                         Long warehouseId,
                                                         ErpCallException original) {
        StockWriteRequest request = buildRequest(payload, line, warehouseId, null);
        request.setStrategy("FIFO");
        request.setRemark("MES 领料出库（M111 批次降级），工单 " + defaultString(payload.getWorkOrderDocNo())
                + "，原批次 " + line.getBatchNo() + " 在 ERP 无可用量，按 FIFO 跨批分配");
        try {
            return client.outbound(request);
        } catch (ErpCallException again) {
            // 降级也失败：把两个事实都写进消息，否则运维只看到「库存不足」分不清是没货还是又选错批次
            throw new ErpCallException(again.getCode(),
                    "[M111] 批次降级后仍失败（原批次 " + line.getBatchNo()
                            + " 为 MES 自造、ERP 无此批次桶）：" + again.getMessage()
                            + "；降级前错误：" + original.getMessage(),
                    again.isRetryable());
        }
    }

    /** 组一次出库请求；batchNo 为空表示由 ERP 跨批分配 */
    private StockWriteRequest buildRequest(MaterialIssuedPayload payload, MaterialIssuedPayload.Line line,
                                           Long warehouseId, String batchNo) {
        BigDecimal quantity = line.getQuantity() == null ? BigDecimal.ZERO : line.getQuantity();
        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey("MR:" + payload.getIssueDocNo() + ":" + line.getLineNo());
        request.setMaterialId(line.getMaterialId());
        request.setWarehouseId(warehouseId);
        request.setQuantity(quantity);
        // M67：批次与号都要带——不带批次 ERP 会按 FIFO 自挑，MES 页面写着 B-01、ERP 记着 B-02；
        // 不带号则序列号物料必被 10001 拒（既有缺陷，本里程碑一并修）
        request.setBatchNo(batchNo);
        request.setSerialNos(line.getSerialNos());
        request.setExternalNo(payload.getIssueDocNo());
        request.setRemark("MES 领料出库，工单 " + defaultString(payload.getWorkOrderDocNo())
                + (StringUtils.hasText(batchNo) ? "，批次 " + batchNo : "")
                + (StringUtils.hasText(line.getSerialNos()) ? "，序列号 " + line.getSerialNos() : ""));
        return request;
    }

    /**
     * 批次回写（M111）：把 ERP 实际动到的批次写回领料行并留痕。
     * 与成本回写同一定位——库存已经动了，回写失败只能记日志，不能把事件打回重试，
     * 否则下次重试幂等命中、批次反而永远补不上（只能靠 psql 或 M112 的同步补）。
     */
    private void recordBatch(String issueDocNo, MaterialIssuedPayload.Line line, StockWriteResponse response) {
        try {
            Long lineId = line.getIssueLineId() != null
                    ? line.getIssueLineId() : costRecorder.resolveIssueLineId(issueDocNo, line.getLineNo());
            if (lineId == null) {
                log.warn("领料单 {} 行 {} 找不到领料行，ERP 批次未回写：batchNos={}",
                        issueDocNo, line.getLineNo(), response.getBatchNos());
                return;
            }
            // 空批次不回写：ERP 幂等命中回放的是缓存响应（正常带批次），这条只是防御——
            // 拿空值覆盖会把已经校准好的批次抹掉
            if (!StringUtils.hasText(response.getBatchNos())) {
                log.warn("领料单 {} 行 {} ERP 未返回批次，跳过回写（原批次 {}）",
                        issueDocNo, line.getLineNo(), line.getBatchNo());
                return;
            }
            costRecorder.recordIssuedBatch(lineId, response.getBatchNos(), line.getBatchNo());
            log.info("领料单 {} 行 {} 批次已按 ERP 校准：{} → {}",
                    issueDocNo, line.getLineNo(), line.getBatchNo(), response.getBatchNos());
        } catch (Exception e) {
            log.warn("领料单 {} 行 {} 批次回写失败（可用 psql 或 M112 同步补）：batchNos={}",
                    issueDocNo, line.getLineNo(), response.getBatchNos(), e);
        }
    }

    /** 记已发成本：优先用载荷里的 issueLineId，老载荷按「单号 + 行号」反查 */
    private void recordCost(String issueDocNo, MaterialIssuedPayload.Line line, StockWriteResponse response) {
        try {
            Long lineId = line.getIssueLineId() != null
                    ? line.getIssueLineId() : costRecorder.resolveIssueLineId(issueDocNo, line.getLineNo());
            if (lineId == null) {
                log.warn("领料单 {} 行 {} 找不到领料行，成本未回写：costAmount={}",
                        issueDocNo, line.getLineNo(), response.getCostAmount());
                return;
            }
            costRecorder.recordIssuedCost(lineId, response.getCostAmount());
        } catch (Exception e) {
            log.warn("领料单 {} 行 {} 成本回写失败（可用回填接口补）：costAmount={}",
                    issueDocNo, line.getLineNo(), response.getCostAmount(), e);
        }
    }

    private String defaultString(String value) {
        return value == null ? "-" : value;
    }

    private MaterialIssuedPayload parse(String raw) {
        try {
            return objectMapper.readValue(raw, MaterialIssuedPayload.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "Outbox 载荷解析失败：" + e.getMessage(), false);
        }
    }
}
