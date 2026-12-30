package com.yichen.mes.openapi.outbox;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.SubcontractDispatch;
import com.yichen.mes.execution.mapper.SubcontractDispatchMapper;
import com.yichen.mes.execution.service.MaterialCostRecorder;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpSubcontractReturnRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractReturnResponse;
import com.yichen.mes.openapi.dto.ErpSubcontractStatusDto;
import com.yichen.mes.openapi.dto.MaterialReturnedPayload;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MATERIAL_RETURNED → ERP 反向入库（领料红冲 / 退料）。
 *
 * 与出库处理器对称：按行推送，幂等键 MR:单号:行号:RET（与出库键不同，重投不会互相顶掉）。
 * 不传 price：MES 不知道 ERP 成本，ERP 侧未传价格时沿用当前结存成本，避免按 0 入账稀释移动加权成本。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MaterialReturnHandler {

    private final ObjectMapper objectMapper;
    private final ErpOpenApiClient client;
    private final ErpIntegrationProperties properties;
    private final MaterialCostRecorder costRecorder;
    /** M121：委外退料成功后累加台账 returned_qty（镜像，真值在 ERP） */
    private final SubcontractDispatchMapper dispatchMapper;

    public String handle(OutboxEvent event) {
        MaterialReturnedPayload payload = parse(event.getPayload());
        if (!StringUtils.hasText(payload.getIssueDocNo())) {
            throw new ErpCallException(-1, "Outbox 载荷缺少 issueDocNo", false);
        }
        if (payload.getLines() == null || payload.getLines().isEmpty()) {
            throw new ErpCallException(-1, "红冲载荷 " + payload.getIssueDocNo() + " 没有明细行", false);
        }
        // M121 分流：委外发料的退料是「退回供应商」，必须走 ERP 委外退货单（SCT + SUBCON_RET + 借1405/贷1408）；
        // 落到下面的逐行 /inventory/inbound 会变成普通反向入库，1408 永远挂着这批料。
        // 分流必须排在仓库配置校验之前——委外退货用 ERP 委外单的仓库，不读 default-issue-warehouse-id（M120 同源坑）
        if (MaterialIssue.SCENE_SUBCONTRACT.equals(payload.getScene())) {
            return handleSubcontractReturn(payload);
        }
        Long warehouseId = properties.getDefaultIssueWarehouseId();
        if (warehouseId == null) {
            throw new ErpCallException(-1, "未配置 yichen.mes.erp.default-issue-warehouse-id，无法退料入库", false);
        }

        List<String> bizNos = new ArrayList<>();
        int idempotentHits = 0;
        for (MaterialReturnedPayload.Line line : payload.getLines()) {
            if (line.getMaterialId() == null || line.getLineNo() == null) {
                throw new ErpCallException(-1, "红冲载荷 " + payload.getIssueDocNo() + " 存在缺少物料或行号的明细", false);
            }
            BigDecimal quantity = line.getQuantity() == null ? BigDecimal.ZERO : line.getQuantity();
            if (quantity.compareTo(BigDecimal.ZERO) <= 0) {
                throw new ErpCallException(-1, "红冲载荷 " + payload.getIssueDocNo() + " 行 " + line.getLineNo()
                        + " 数量必须大于 0", false);
            }

            StockWriteRequest request = new StockWriteRequest();
            request.setIdempotencyKey("MR:" + payload.getIssueDocNo() + ":" + line.getLineNo() + ":RET");
            request.setMaterialId(line.getMaterialId());
            request.setWarehouseId(warehouseId);
            request.setQuantity(quantity);
            // M67：退料入库同样要逐件给号（ERP 按号把 qty=1 的桶加回去）
            request.setBatchNo(line.getBatchNo());
            request.setSerialNos(line.getSerialNos());
            request.setExternalNo(payload.getIssueDocNo());
            // 带原领料单号：ERP 按原发料成本回冲，结存成本在这期间变过也不会灌入价差
            request.setSourceBizNo(sourceIssueDocNo(payload));
            // price 仍留空：退料成本由 ERP 依据原出库单价推算，MES 不猜成本
            String origin = sourceIssueDocNo(payload);
            boolean isReversal = origin.equals(payload.getIssueDocNo());
            request.setRemark((isReversal ? "MES 领料红冲" : "MES 退料（原领料单 " + origin + "）")
                    + "，工单 " + defaultString(payload.getWorkOrderDocNo())
                    + (StringUtils.hasText(line.getBatchNo()) ? "，批次 " + line.getBatchNo() : "")
                    + (StringUtils.hasText(line.getSerialNos()) ? "，序列号 " + line.getSerialNos() : ""));

            StockWriteResponse response = client.inbound(request);
            bizNos.add(response.getBizNo());
            if (response.isIdempotent()) {
                idempotentHits++;
            }
            // M21-B：退料金额累加到**原领料行**（同一次退料重投会命中 ERP 幂等，
            // 但金额仍会重复累加——所以重投前先看幂等命中，命中就不再加）
            if (!response.isIdempotent()) {
                recordCost(payload, line, response);
            }
        }
        log.info("领料单 {} 红冲入库成功：{} 行，bizNos={}，幂等命中 {} 行",
                payload.getIssueDocNo(), payload.getLines().size(), bizNos, idempotentHits);
        return "bizNos=" + bizNos + (idempotentHits > 0 ? "（幂等命中 " + idempotentHits + " 行）" : "");
    }

    /**
     * M121 委外退料：整单一次提交给 ERP 委外退货接口（幂等键 {@code SCS-RET:退料单号}）。
     *
     * <p>不逐行调用：逐行会为一行生成一张退货单，财务看到的「一张 SCT」与车间看到的「一次退料」数量对不上。</p>
     */
    private String handleSubcontractReturn(MaterialReturnedPayload payload) {
        if (!StringUtils.hasText(payload.getSubcontractNo())) {
            throw new ErpCallException(-1, "委外退料单 " + payload.getIssueDocNo() + " 缺少 ERP 委外单号", false);
        }
        // 先把 ERP 委外单的组件行拉下来：① 跨系统 materialId 不同源，靠 materialCode 换成 ERP 的 id；
        // ② 顺手用 ERP 权威的 returnableQty（已发 − 已退 − 按收货比例消耗）做前置校验，
        //    超退在 MES 侧就报清楚，而不是等 ERP 拒了把事件投成 DEAD。
        Map<Long, ErpSubcontractStatusDto.Component> componentsById = new LinkedHashMap<>();
        Map<String, ErpSubcontractStatusDto.Component> componentsByCode = new LinkedHashMap<>();
        loadErpComponents(payload.getSubcontractNo(), componentsById, componentsByCode);

        List<ErpSubcontractReturnRequest.Line> lines = new ArrayList<>();
        // 与 lines 同序的「提交给 ERP 的物料 id」：回执按它比对，不能用 MES 侧原始 id（映射后已经换成 ERP 的）
        List<Long> requestedIds = new ArrayList<>();
        for (MaterialReturnedPayload.Line line : payload.getLines()) {
            if (line.getMaterialId() == null) {
                throw new ErpCallException(-1, "委外退料单 " + payload.getIssueDocNo() + " 存在缺少物料的明细", false);
            }
            BigDecimal quantity = line.getQuantity() == null ? BigDecimal.ZERO : line.getQuantity();
            if (quantity.compareTo(BigDecimal.ZERO) <= 0) {
                throw new ErpCallException(-1, "委外退料单 " + payload.getIssueDocNo() + " 行 " + line.getLineNo()
                        + " 数量必须大于 0", false);
            }
            ErpSubcontractStatusDto.Component component = locateComponent(line, componentsById, componentsByCode);
            if (component == null && !componentsById.isEmpty()) {
                // ERP 查到了组件行、却对不上这一行：不能拿 MES 的 id 硬传（ERP 会报「该委外单没有这个组件」）
                throw new ErpCallException(-1, "ERP 委外单 " + payload.getSubcontractNo() + " 里找不到物料 "
                        + materialLabel(line) + " 的组件行，无法退料（请到 ERP 核对该组件是否在本单上）", false);
            }
            if (component != null && component.getReturnableQty() != null
                    && quantity.compareTo(component.getReturnableQty()) > 0) {
                throw new ErpCallException(-1, "物料 " + materialLabel(line) + " 可退 "
                        + component.getReturnableQty().stripTrailingZeros().toPlainString() + "，本次退 "
                        + quantity.stripTrailingZeros().toPlainString()
                        + "（已收货消耗的部分不能退，ERP 委外单 " + payload.getSubcontractNo() + "）", false);
            }
            ErpSubcontractReturnRequest.Line req = new ErpSubcontractReturnRequest.Line();
            // 已映射到 ERP 组件行就用它的 id；ERP 查不到组件（外部建单）时回落原 id，由 ERP 权威校验兜底
            req.setMaterialId(component == null ? line.getMaterialId() : component.getMaterialId());
            req.setQuantity(quantity);
            req.setBatchNo(line.getBatchNo());
            lines.add(req);
            requestedIds.add(req.getMaterialId());
        }
        ErpSubcontractReturnRequest request = new ErpSubcontractReturnRequest();
        request.setIdempotencyKey("SCS-RET:" + payload.getIssueDocNo());
        request.setReturnDate(LocalDate.now());
        request.setLines(lines);

        ErpSubcontractReturnResponse response = client.subcontractReturn(payload.getSubcontractNo(), request);
        if (!StringUtils.hasText(response.getReturnNo())) {
            // 没有单号＝ERP 没落账，不能当成功（否则台账 returned_qty 会虚增）
            throw new ErpCallException(-1,
                    "ERP 未返回退货单号，委外退料 " + payload.getIssueDocNo() + " 未落账（请到 ERP 核对）", false);
        }
        if (!response.isIdempotent()) {
            // 幂等命中不重复累加：ERP 回放的是首次金额/数量，再加一次就翻倍（与普通退料同规则）
            recordSubcontractCost(payload, response, requestedIds);
            recordDispatchReturned(payload);
        }
        log.info("委外退料单 {} → ERP 委外单 {} 退货成功：退货单号 {}，{} 行，成本 {}",
                payload.getIssueDocNo(), payload.getSubcontractNo(), response.getReturnNo(),
                response.getPostedLines(), response.getTotalCostAmount());
        return "returnNo=" + response.getReturnNo() + "，postedLines=" + response.getPostedLines()
                + "，cost=" + response.getTotalCostAmount()
                + (response.isIdempotent() ? "（幂等命中）" : "");
    }

    /**
     * 按行回写成本：ERP 退货明细与请求行<b>同序</b>（{@code returnComponents} 按请求顺序 lineNo++），
     * 但这里仍校验 materialId 一致才写——顺序对不上时宁可留缺口（可用回填接口补），也不能写错行。
     */
    private void recordSubcontractCost(MaterialReturnedPayload payload, ErpSubcontractReturnResponse response,
                                       List<Long> requestedIds) {
        List<ErpSubcontractReturnResponse.ReturnLine> returned =
                response.getLines() == null ? List.of() : response.getLines();
        for (int i = 0; i < payload.getLines().size(); i++) {
            MaterialReturnedPayload.Line line = payload.getLines().get(i);
            if (i >= returned.size()) {
                log.warn("委外退料单 {} 行 {} 未在 ERP 回执里找到对应明细，成本未回写",
                        payload.getIssueDocNo(), line.getLineNo());
                continue;
            }
            ErpSubcontractReturnResponse.ReturnLine back = returned.get(i);
            Long expectedId = i < requestedIds.size() ? requestedIds.get(i) : line.getMaterialId();
            if (!java.util.Objects.equals(back.getMaterialId(), expectedId)) {
                log.warn("委外退料单 {} 行 {} 的 ERP 明细物料不一致（期望 {}，实际 {}），成本未回写",
                        payload.getIssueDocNo(), line.getLineNo(), expectedId, back.getMaterialId());
                continue;
            }
            try {
                Long lineId = line.getIssueLineId() != null
                        ? line.getIssueLineId()
                        : costRecorder.resolveIssueLineIdFromReturn(payload.getIssueDocNo(), line.getLineNo());
                if (lineId == null) {
                    log.warn("委外退料单 {} 行 {} 找不到原领料行，成本未回写：costAmount={}",
                            payload.getIssueDocNo(), line.getLineNo(), back.getCostAmount());
                    continue;
                }
                costRecorder.addReturnedCost(lineId, back.getCostAmount());
            } catch (Exception e) {
                log.warn("委外退料单 {} 行 {} 成本回写失败（可用回填接口补）：costAmount={}",
                        payload.getIssueDocNo(), line.getLineNo(), back.getCostAmount(), e);
            }
        }
    }

    /**
     * 拉 ERP 委外单的组件行，按 id 与编码各建一份索引。
     *
     * <p>查不到（ERP 未启用、台账没记 externalNo、单是别人在 ERP 直接建的）一律留空——
     * 由 ERP 退货接口的权威校验兜底，不能让「读不到」把本来能退的单卡死（与 M119 发料前置校验同口径）。</p>
     */
    private void loadErpComponents(String subcontractNo,
                                   Map<Long, ErpSubcontractStatusDto.Component> byId,
                                   Map<String, ErpSubcontractStatusDto.Component> byCode) {
        String externalNo = externalNoOf(subcontractNo);
        List<ErpSubcontractStatusDto> list;
        try {
            list = client.fetchSubcontracts(List.of(externalNo));
        } catch (ErpCallException e) {
            log.warn("委外退料读取 ERP 委外单 {} 组件失败（按原 id 提交，由 ERP 校验兜底）：{}", subcontractNo, e.getMessage());
            return;
        }
        if (list == null || list.isEmpty()) {
            log.warn("ERP 按 externalNo={}（委外单 {}）查不到组件行，退料不做 id 映射与可退量前置校验",
                    externalNo, subcontractNo);
            return;
        }
        for (ErpSubcontractStatusDto.Item item : list.get(0).getItems()) {
            if (item.getComponents() == null) {
                continue;
            }
            for (ErpSubcontractStatusDto.Component component : item.getComponents()) {
                if (component.getMaterialId() != null) {
                    byId.putIfAbsent(component.getMaterialId(), component);
                }
                if (StringUtils.hasText(component.getMaterialCode())) {
                    byCode.putIfAbsent(component.getMaterialCode(), component);
                }
            }
        }
    }

    /** 退料行 → ERP 组件行：先按 materialId（真机领料行存的就是 ERP id），再按物料编码（页面按 BOM 带出的是 MES id） */
    private ErpSubcontractStatusDto.Component locateComponent(MaterialReturnedPayload.Line line,
                                                              Map<Long, ErpSubcontractStatusDto.Component> byId,
                                                              Map<String, ErpSubcontractStatusDto.Component> byCode) {
        ErpSubcontractStatusDto.Component component = byId.get(line.getMaterialId());
        if (component != null) {
            return component;
        }
        return StringUtils.hasText(line.getMaterialCode()) ? byCode.get(line.getMaterialCode()) : null;
    }

    private String materialLabel(MaterialReturnedPayload.Line line) {
        return StringUtils.hasText(line.getMaterialCode())
                ? line.getMaterialCode() : String.valueOf(line.getMaterialId());
    }

    /**
     * 页面填的 ERP 委外单号（bizNo）→ 下发时传给 ERP 的 externalNo（台账 docNo）。
     * 台账查不到就原样返回：单可能是别人在 ERP 直接建的，换不到不算错。
     */
    private String externalNoOf(String subcontractNo) {
        SubcontractDispatch dispatch = dispatchMapper.selectOne(Wrappers.<SubcontractDispatch>lambdaQuery()
                .eq(SubcontractDispatch::getErpBizNo, subcontractNo)
                .orderByDesc(SubcontractDispatch::getId)
                .last("LIMIT 1"));
        if (dispatch == null || !StringUtils.hasText(dispatch.getDocNo())) {
            return subcontractNo;
        }
        return dispatch.getDocNo();
    }

    /** 台账 {@code returned_qty} 镜像（真值在 ERP）。找不到台账不报错：退料已经落账，别让事件重试到 DEAD */
    private void recordDispatchReturned(MaterialReturnedPayload payload) {
        BigDecimal total = BigDecimal.ZERO;
        for (MaterialReturnedPayload.Line line : payload.getLines()) {
            total = total.add(line.getQuantity() == null ? BigDecimal.ZERO : line.getQuantity());
        }
        try {
            int rows = dispatchMapper.update(null, Wrappers.<SubcontractDispatch>lambdaUpdate()
                    .eq(SubcontractDispatch::getErpBizNo, payload.getSubcontractNo())
                    .setSql("returned_qty = COALESCE(returned_qty, 0) + " + total.toPlainString())
                    .set(SubcontractDispatch::getUpdatedTime, LocalDateTime.now()));
            if (rows == 0) {
                log.warn("委外退料单 {} 找不到 ERP 委外单 {} 的下发台账，returned_qty 未累加",
                        payload.getIssueDocNo(), payload.getSubcontractNo());
            }
        } catch (Exception e) {
            log.warn("委外退料单 {} 台账 returned_qty 累加失败（不影响 ERP 已退货）", payload.getIssueDocNo(), e);
        }
    }

    /**
     * 记已退成本。**幂等命中不累加**：ERP 回放的是首次金额，再加一次就翻倍了。
     * 回写失败不阻断投递（可用回填接口补）。
     */
    private void recordCost(MaterialReturnedPayload payload, MaterialReturnedPayload.Line line,
                            StockWriteResponse response) {
        try {
            Long lineId = line.getIssueLineId() != null
                    ? line.getIssueLineId()
                    : costRecorder.resolveIssueLineIdFromReturn(payload.getIssueDocNo(), line.getLineNo());
            if (lineId == null) {
                log.warn("退料单 {} 行 {} 找不到原领料行，成本未回写：costAmount={}",
                        payload.getIssueDocNo(), line.getLineNo(), response.getCostAmount());
                return;
            }
            costRecorder.addReturnedCost(lineId, response.getCostAmount());
        } catch (Exception e) {
            log.warn("退料单 {} 行 {} 成本回写失败（可用回填接口补）：costAmount={}",
                    payload.getIssueDocNo(), line.getLineNo(), response.getCostAmount(), e);
        }
    }

    /** 旧载荷没有 sourceIssueDocNo：按红冲语义回落到 issueDocNo 本身 */
    private String sourceIssueDocNo(MaterialReturnedPayload payload) {
        return StringUtils.hasText(payload.getSourceIssueDocNo())
                ? payload.getSourceIssueDocNo() : payload.getIssueDocNo();
    }

    private String defaultString(String value) {
        return value == null ? "-" : value;
    }

    private MaterialReturnedPayload parse(String raw) {
        try {
            return objectMapper.readValue(raw, MaterialReturnedPayload.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "Outbox 载荷解析失败：" + e.getMessage(), false);
        }
    }
}
