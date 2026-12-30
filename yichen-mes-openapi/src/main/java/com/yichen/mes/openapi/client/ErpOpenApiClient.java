package com.yichen.mes.openapi.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpBatchDto;
import com.yichen.mes.openapi.dto.ErpCostAdjustRequest;
import com.yichen.mes.openapi.dto.ErpCostAdjustResponse;
import com.yichen.mes.openapi.dto.ErpCostDto;
import com.yichen.mes.openapi.dto.ErpInTransitBucketDto;
import com.yichen.mes.openapi.dto.ErpInTransitDto;
import com.yichen.mes.openapi.dto.ErpMaterialDto;
import com.yichen.mes.openapi.dto.ErpPage;
import com.yichen.mes.openapi.dto.ErpRequisitionProgress;
import com.yichen.mes.openapi.dto.ErpRequisitionRequest;
import com.yichen.mes.openapi.dto.ErpRequisitionResponse;
import com.yichen.mes.openapi.dto.ErpSalesItemDto;
import com.yichen.mes.openapi.dto.ErpSalesPromiseRequest;
import com.yichen.mes.openapi.dto.ErpSalesPromiseResponse;
import com.yichen.mes.openapi.dto.ErpSerialDto;
import com.yichen.mes.openapi.dto.ErpStockDto;
import com.yichen.mes.openapi.dto.ErpSubcontractIssueRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractIssueResponse;
import com.yichen.mes.openapi.dto.ErpReceiptBreakdown;
import com.yichen.mes.openapi.dto.ErpSubcontractIssueView;
import com.yichen.mes.openapi.dto.ErpSubcontractReceiptRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractReceiptResponse;
import com.yichen.mes.openapi.dto.ErpSubcontractReturnRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractReturnResponse;
import com.yichen.mes.openapi.dto.ErpSubcontractStatusDto;
import com.yichen.mes.openapi.dto.ErpSubcontractWriteRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractWriteResponse;
import com.yichen.mes.openapi.dto.ErpStockSummaryDto;
import com.yichen.mes.openapi.dto.ErpSupplierDto;
import com.yichen.mes.openapi.dto.ErpTransactionDto;
import com.yichen.mes.openapi.dto.QualityReleaseRequest;
import com.yichen.mes.openapi.dto.QualityReleaseResponse;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * ERP 开放平台客户端：负责签名、发送与统一响应解包。
 *
 * 只做传输与错误分类，不含业务语义；业务映射在 {@code outbox} 包里。
 * 不重试：重试策略由 Outbox 投递器统一控制（避免两层重试叠加放大流量）。
 */
@Slf4j
@Component
public class ErpOpenApiClient {

    /** 完工入库（ERP V16 写接口） */
    static final String INBOUND_PATH = "/api/v1/open/v1/inventory/inbound";

    /** 领料出库（ERP V16 写接口） */
    static final String OUTBOUND_PATH = "/api/v1/open/v1/inventory/outbound";

    /** 物料主数据（ERP 读接口，scope base:read） */
    static final String MATERIALS_PATH = "/api/v1/open/v1/base/materials";

    /** 供应商简表（ERP 读接口，scope base:read，M118 委外工序下拉用） */
    static final String SUPPLIERS_PATH = "/api/v1/open/v1/base/suppliers";

    /** 委外加工单（ERP 写接口，scope purchase:write，M118；M119 下发用） */
    static final String SUBCONTRACTS_PATH = "/api/v1/open/v1/purchase/subcontracts";

    /** 委外发料子路径（M119）：POST {SUBCONTRACTS_PATH}/{bizNo}/issues */
    static final String SUBCONTRACT_ISSUES_SUFFIX = "/issues";

    /** 委外收货子路径（M120）：POST {SUBCONTRACTS_PATH}/{bizNo}/receipts */
    static final String SUBCONTRACT_RECEIPTS_SUFFIX = "/receipts";

    /** 委外退货子路径（M121）：POST {SUBCONTRACTS_PATH}/{bizNo}/returns */
    static final String SUBCONTRACT_RETURNS_SUFFIX = "/returns";

    /** 库存结存（ERP 读接口，scope inventory:read） */
    static final String STOCKS_PATH = "/api/v1/open/v1/inventory/stocks";

    /** 采购申请（ERP 写接口，scope purchase:write，M11-B） */
    static final String REQUISITIONS_PATH = "/api/v1/open/v1/purchase/requisitions";

    /** 采购申请执行进度（ERP 读接口，scope purchase:read，M12-A） */
    static final String REQUISITIONS_STATUS_PATH = "/api/v1/open/v1/purchase/requisitions/status";

    /** 采购在途（ERP 读接口，scope purchase:read，M12-B） */
    static final String IN_TRANSIT_PATH = "/api/v1/open/v1/purchase/in-transit";

    static final String IN_TRANSIT_DATED_PATH = "/api/v1/open/v1/purchase/in-transit/dated";

    /** 质检判定回写：按判定自动搬库存状态（ERP M15 写接口，scope inventory:write） */
    static final String QUALITY_RELEASE_PATH = "/api/v1/open/v1/inventory/quality-release";

    static final String COSTS_PATH = "/api/v1/open/v1/inventory/costs";

    /** 待交销售订单行（ERP 读接口，scope sales:read，M24-A） */
    /** 待交销售行分页上限与页大小：防止 ERP 侧异常时无限翻页 */
    private static final int MAX_SALES_PAGES = 10;

    private static final int SALES_PAGE_SIZE = 200;

    static final String SALES_OPEN_ITEMS_PATH = "/api/v1/open/v1/sales/open-items";

    /** 销售承诺日回写（ERP M28 写接口，scope sales:write） */
    static final String SALES_PROMISES_PATH = "/api/v1/open/v1/sales/promises";

    /** 产成品成本重估（ERP M22-B 写接口，scope inventory:write） */
    static final String COST_ADJUST_PATH = "/api/v1/open/v1/inventory/cost-adjust";

    /** 按物料汇总库存（ERP 读接口，scope inventory:read，M24-B） */
    static final String STOCK_SUMMARY_PATH = "/api/v1/open/v1/inventory/stock-summary";

    /** 按业务单号反查库存流水（ERP 读接口，scope inventory:read，M106 对账用；单批上限 100） */
    static final String TRANSACTIONS_PATH = "/api/v1/open/v1/inventory/transactions";
    private static final int TRANSACTIONS_BATCH = 100;
    static final String SERIALS_PATH = "/api/v1/open/v1/inventory/serials";

    /** 完工入库分项完整性（ERP 读接口，scope inventory:read，M125 成本收口用；单批上限 100） */
    static final String RECEIPT_BREAKDOWNS_PATH = "/api/v1/open/v1/production/receipt-breakdowns";
    private static final int BREAKDOWNS_BATCH = 100;

    /** 批次级可用库存（ERP 读接口，scope inventory:read，M112 领料选批用；不含 DEFAULT 桶） */
    static final String BATCHES_PATH = "/api/v1/open/v1/inventory/batches";

    /** 库存汇总单批上限（与 ERP 契约一致）与最多批数：防止物料爆炸时无限请求 */
    private static final int STOCK_SUMMARY_BATCH = 50;

    private static final int MAX_STOCK_SUMMARY_BATCHES = 20;

    private final ErpIntegrationProperties properties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public ErpOpenApiClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getTimeoutMs());
        factory.setReadTimeout(properties.getTimeoutMs());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /** 工单完工入库 */
    public StockWriteResponse inbound(StockWriteRequest request) {
        JsonNode data = post(INBOUND_PATH, request);
        if (data == null || data.isNull()) {
            return new StockWriteResponse();
        }
        try {
            return objectMapper.treeToValue(data, StockWriteResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * 产成品成本重估：把已按默认价暂估入库的成品金额纠正到工单实际材料成本。
     * 只调金额不调数量，ERP 按自家在手量算差额。
     */
    public ErpCostAdjustResponse adjustCost(ErpCostAdjustRequest request) {
        JsonNode data = post(COST_ADJUST_PATH, request);
        if (data == null || data.isNull()) {
            return new ErpCostAdjustResponse();
        }
        try {
            return objectMapper.treeToValue(data, ErpCostAdjustResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 响应解析失败：" + e.getMessage(), false);
        }
    }

    /** 领料出库 */
    public StockWriteResponse outbound(StockWriteRequest request) {
        JsonNode data = post(OUTBOUND_PATH, request);
        if (data == null || data.isNull()) {
            return new StockWriteResponse();
        }
        try {
            return objectMapper.treeToValue(data, StockWriteResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * M119 建委外加工单。ERP 按 {@code (external_no, source_ref)} 业务去重：
     * 同一张工单重复下发会回同一张单（{@code idempotent=true}），不会建出第二张。
     */
    public ErpSubcontractWriteResponse createSubcontract(ErpSubcontractWriteRequest request) {
        JsonNode data = post(SUBCONTRACTS_PATH, request);
        if (data == null || data.isNull()) {
            return new ErpSubcontractWriteResponse();
        }
        try {
            return objectMapper.treeToValue(data, ErpSubcontractWriteResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 委外单响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * M119 委外发料（整单多行）。ERP 侧只写 {@code SUBCON_OUT} 流水并记账，
     * <b>不要</b>再调 {@link #outbound}——两条路都走会双扣库存、双记 1405。
     */
    public ErpSubcontractIssueResponse subcontractIssue(String bizNo, ErpSubcontractIssueRequest request) {
        if (!StringUtils.hasText(bizNo)) {
            throw new ErpCallException(-1, "委外发料缺少 ERP 委外单号", false);
        }
        String path = SUBCONTRACTS_PATH + "/" + URLEncoder.encode(bizNo, StandardCharsets.UTF_8)
                + SUBCONTRACT_ISSUES_SUFFIX;
        JsonNode data = post(path, request);
        if (data == null || data.isNull()) {
            return new ErpSubcontractIssueResponse();
        }
        try {
            return objectMapper.treeToValue(data, ErpSubcontractIssueResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 委外发料响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * M120 委外收货：ERP 完成成品入库（{@code SUBCON_IN}）、凭证与加工费应付，MES 只落台账。
     *
     * <p><b>不要</b>同时调 {@link #inbound}——同一批成品会被入两次库（设计文档 D2 的整个前提）。</p>
     */
    public ErpSubcontractReceiptResponse subcontractReceipt(String bizNo, ErpSubcontractReceiptRequest request) {
        if (!StringUtils.hasText(bizNo)) {
            throw new ErpCallException(-1, "委外收货缺少 ERP 委外单号", false);
        }
        String path = SUBCONTRACTS_PATH + "/" + URLEncoder.encode(bizNo, StandardCharsets.UTF_8)
                + SUBCONTRACT_RECEIPTS_SUFFIX;
        JsonNode data = post(path, request);
        if (data == null || data.isNull()) {
            return new ErpSubcontractReceiptResponse();
        }
        try {
            return objectMapper.treeToValue(data, ErpSubcontractReceiptResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 委外收货响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * M121 委外退料：外协厂没用完的组件退回我方仓库（ERP 记 {@code SCT} 退货单 + {@code SUBCON_RET} + 借 1405/贷 1408）。
     *
     * <p><b>不要</b>同时调 {@link #inbound}——那是普通反向入库，会让 1408 永远挂着这批料（设计文档 D3）。</p>
     */
    public ErpSubcontractReturnResponse subcontractReturn(String bizNo, ErpSubcontractReturnRequest request) {
        if (!StringUtils.hasText(bizNo)) {
            throw new ErpCallException(-1, "委外退料缺少 ERP 委外单号", false);
        }
        String path = SUBCONTRACTS_PATH + "/" + URLEncoder.encode(bizNo, StandardCharsets.UTF_8)
                + SUBCONTRACT_RETURNS_SUFFIX;
        JsonNode data = post(path, request);
        if (data == null || data.isNull()) {
            return new ErpSubcontractReturnResponse();
        }
        try {
            return objectMapper.treeToValue(data, ErpSubcontractReturnResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 委外退料响应解析失败：" + e.getMessage(), false);
        }
    }

    /** M119 按 externalNo 查委外单（含组件待发量）。查不到返回空列表，不抛错 */
    public List<ErpSubcontractStatusDto> fetchSubcontracts(List<String> externalNos) {        if (externalNos == null || externalNos.isEmpty()) {
            return List.of();
        }
        Map<String, String> query = new LinkedHashMap<>();
        query.put("externalNos", String.join(",", externalNos));
        JsonNode data = get(SUBCONTRACTS_PATH, query);
        if (data == null || data.isNull() || !data.isArray()) {
            return List.of();
        }
        try {
            return objectMapper.convertValue(data, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, ErpSubcontractStatusDto.class));
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 委外单查询响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * M124 委外发料单明细：按委外单号取该单全部发料单 + 行成本。
     *
     * <p>回填用。查不到或 ERP 返回空都返回空列表，不抛错——回填是「有则补、无则记未匹配」，
     * 不该因为一张委外单没有发料单就让整批回填失败。</p>
     */
    public List<ErpSubcontractIssueView> fetchSubcontractIssues(String bizNo) {
        if (!StringUtils.hasText(bizNo)) {
            return List.of();
        }
        String path = SUBCONTRACTS_PATH + "/" + URLEncoder.encode(bizNo, StandardCharsets.UTF_8)
                + SUBCONTRACT_ISSUES_SUFFIX;
        JsonNode data = get(path, new LinkedHashMap<>());
        if (data == null || data.isNull() || !data.isArray()) {
            return List.of();
        }
        try {
            return objectMapper.convertValue(data, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, ErpSubcontractIssueView.class));
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 委外发料单查询响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * 完工入库分项完整性（M125）：告诉 MES「哪些工单的入库流水还没拆出材料/人工/费用」。
     *
     * <p>不关心金额，只关心分项：金额恰好的完工也可能三列全空（真机 64/71 笔），
     * 用金额判「要不要重估」会整批漏掉。单批上限 100，超出只查前 100 个。</p>
     */
    public List<ErpReceiptBreakdown> fetchReceiptBreakdowns(List<String> workOrderNos) {
        if (workOrderNos == null || workOrderNos.isEmpty()) {
            return List.of();
        }
        List<String> wanted = workOrderNos.stream()
                .filter(StringUtils::hasText).map(String::trim).distinct()
                .limit(BREAKDOWNS_BATCH).toList();
        if (wanted.isEmpty()) {
            return List.of();
        }
        Map<String, String> query = new LinkedHashMap<>();
        query.put("workOrderNos", String.join(",", wanted));
        JsonNode data = get(RECEIPT_BREAKDOWNS_PATH, query);
        if (data == null || data.isNull() || !data.isArray()) {
            return List.of();
        }
        try {
            return objectMapper.convertValue(data, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, ErpReceiptBreakdown.class));
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 完工分项清单解析失败：" + e.getMessage(), false);
        }
    }

    /** 质检判定回写：合格/让步放行到非限制，不合格冻结；ERP 按自家台账余量搬，不传数量 */
    public QualityReleaseResponse releaseQuality(QualityReleaseRequest request) {
        JsonNode data = post(QUALITY_RELEASE_PATH, request);
        if (data == null || data.isNull()) {
            return new QualityReleaseResponse();
        }
        try {
            return objectMapper.treeToValue(data, QualityReleaseResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 质量放行响应解析失败：" + e.getMessage(), false);
        }
    }

    /** 推送采购申请（请购单）；幂等键在 body 内，被签名 bodyHash 覆盖 */
    public ErpRequisitionResponse pushRequisition(ErpRequisitionRequest request) {
        JsonNode data = post(REQUISITIONS_PATH, request);
        if (data == null || data.isNull()) {
            return new ErpRequisitionResponse();
        }
        try {
            return objectMapper.treeToValue(data, ErpRequisitionResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 请购单响应解析失败：" + e.getMessage(), false);
        }
    }

    /** 批量查采购申请执行进度（PR → PO → 入库）；最多 20 个单号，ERP 侧截断 */
    public List<ErpRequisitionProgress> fetchRequisitionProgress(List<String> docNos) {
        if (docNos == null || docNos.isEmpty()) {
            return List.of();
        }
        Map<String, String> query = new LinkedHashMap<>();
        query.put("docNos", String.join(",", docNos));
        JsonNode data = get(REQUISITIONS_STATUS_PATH, query);
        if (data == null || data.isNull()) {
            return List.of();
        }
        try {
            return objectMapper.convertValue(data, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, ErpRequisitionProgress.class));
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 采购进度响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * 按业务单号批量读库存成本（M21-A）：MES 领料/退料单号 → ERP 流水成本，上限 50 个。
     * ERP 侧查不到的单号不返回行，调用方按缺失处理（没推过或推失败）。
     */
    public List<ErpCostDto> fetchCosts(List<String> bizNos) {
        if (bizNos == null || bizNos.isEmpty()) {
            return List.of();
        }
        Map<String, String> query = new LinkedHashMap<>();
        query.put("bizNos", String.join(",", bizNos));
        JsonNode data = get(COSTS_PATH, query);
        if (data == null || data.isNull()) {
            return List.of();
        }
        try {
            return objectMapper.convertValue(data, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, ErpCostDto.class));
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 成本响应解析失败：" + e.getMessage(), false);
        }
    }

    /** 批量查物料采购在途（已审核未收货 PO + 未转单 PR）；只返回有在途的物料 */
    /**
     * 采购在途按到货日分档（M24-F）：ERP 侧要求新接口存在，旧 ERP 会回 404。
     *
     * <p>不在这里做「失败回退汇总」——回退是业务决策（要不要用偏乐观的口径继续算），
     * 必须由调用方（MRP）显式决定并标记，否则这次降级在页面上无迹可寻。
     */
    public List<ErpInTransitBucketDto> fetchInTransitDated(List<Long> materialIds) {
        if (materialIds == null || materialIds.isEmpty()) {
            return List.of();
        }
        Map<String, String> query = new LinkedHashMap<>();
        query.put("materialIds", materialIds.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",")));
        JsonNode data = get(IN_TRANSIT_DATED_PATH, query);
        if (data == null || data.isNull()) {
            return List.of();
        }
        try {
            return objectMapper.convertValue(data, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, ErpInTransitBucketDto.class));
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 在途分档响应解析失败：" + e.getMessage(), false);
        }
    }

    public List<ErpInTransitDto> fetchInTransit(List<Long> materialIds) {
        if (materialIds == null || materialIds.isEmpty()) {
            return List.of();
        }
        Map<String, String> query = new LinkedHashMap<>();
        query.put("materialIds", materialIds.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",")));
        JsonNode data = get(IN_TRANSIT_PATH, query);
        if (data == null || data.isNull()) {
            return List.of();
        }
        try {
            return objectMapper.convertValue(data, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, ErpInTransitDto.class));
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 采购在途响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * 按业务单号反查库存流水（M106）：ERP 单次最多 100 个单号，这里按 100 分批。
     *
     * <p>返回空数组是正常结果（ERP 确实没收到这些单），与「调用失败」必须区分开：
     * 失败抛 {@link ErpCallException}，对账据此降级为「ERP 不可达」而不是「差异」。
     */
    public List<ErpTransactionDto> fetchTransactions(List<String> bizNos) {
        List<String> wanted = bizNos == null ? List.of() : bizNos.stream()
                .filter(org.springframework.util.StringUtils::hasText)
                .map(String::trim)
                .distinct()
                .toList();
        if (wanted.isEmpty()) {
            return List.of();
        }
        List<ErpTransactionDto> all = new ArrayList<>(wanted.size());
        for (int start = 0; start < wanted.size(); start += TRANSACTIONS_BATCH) {
            List<String> batch = wanted.subList(start, Math.min(start + TRANSACTIONS_BATCH, wanted.size()));
            Map<String, String> query = new LinkedHashMap<>();
            query.put("bizNos", String.join(",", batch));
            JsonNode data = get(TRANSACTIONS_PATH, query);
            if (data == null || data.isNull()) {
                continue;
            }
            try {
                all.addAll(objectMapper.convertValue(data, objectMapper.getTypeFactory()
                        .constructCollectionType(List.class, ErpTransactionDto.class)));
            } catch (Exception e) {
                throw new ErpCallException(-1, "ERP 库存流水响应解析失败：" + e.getMessage(), false);
            }
        }
        return all;
    }

    /**
     * 按物料批量拉库存汇总（M24-B）：ERP 单次最多 50 个物料，这里按 50 分批，
     * 最多 {@value #MAX_STOCK_SUMMARY_BATCHES} 批；超过直接报错而不是静默只查前 N 个
     * （「以为抵了全部库存其实只抵了一部分」会让净需求偏大，属于静默错账）。
     */
    public List<ErpStockSummaryDto> fetchStockSummary(List<Long> materialIds) {
        List<Long> wanted = materialIds == null ? List.of() : materialIds.stream()
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (wanted.isEmpty()) {
            return List.of();
        }
        int limit = STOCK_SUMMARY_BATCH * MAX_STOCK_SUMMARY_BATCHES;
        if (wanted.size() > limit) {
            throw new ErpCallException(-1, "库存汇总一次最多 " + limit + " 个物料，本次 " + wanted.size() + " 个", false);
        }
        List<ErpStockSummaryDto> all = new ArrayList<>(wanted.size());
        for (int start = 0; start < wanted.size(); start += STOCK_SUMMARY_BATCH) {
            List<Long> batch = wanted.subList(start, Math.min(start + STOCK_SUMMARY_BATCH, wanted.size()));
            Map<String, String> query = new LinkedHashMap<>();
            query.put("materialIds", batch.stream().map(String::valueOf)
                    .collect(java.util.stream.Collectors.joining(",")));
            JsonNode data = get(STOCK_SUMMARY_PATH, query);
            if (data == null || data.isNull()) {
                continue;
            }
            try {
                all.addAll(objectMapper.convertValue(data, objectMapper.getTypeFactory()
                        .constructCollectionType(List.class, ErpStockSummaryDto.class)));
            } catch (Exception e) {
                throw new ErpCallException(-1, "ERP 库存汇总响应解析失败：" + e.getMessage(), false);
            }
        }
        return all;
    }

    /**
     * 拉某物料在某仓、还有量的序列号（M67）。空列表表示「不按号管理 / 本仓没号」，
     * 两种情况都不算错——弹窗只需显示「无可选号」，不必区分原因。
     */
    public List<ErpSerialDto> fetchSerials(Long materialId, Long warehouseId, String keyword) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("materialId", String.valueOf(materialId));
        if (warehouseId != null) {
            query.put("warehouseId", String.valueOf(warehouseId));
        }
        if (StringUtils.hasText(keyword)) {
            query.put("keyword", keyword.trim());
        }
        JsonNode data = get(SERIALS_PATH, query);
        if (data == null || data.isNull()) {
            return List.of();
        }
        try {
            return objectMapper.convertValue(data, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, ErpSerialDto.class));
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 序列号响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * 拉某物料在某仓的<b>真实批次桶</b>（M112）：ERP 已按 FEFO 排序，且不含 {@code DEFAULT}。
     *
     * <p>与 {@link #fetchStock} 的区别：那个是台账行（可能只有 {@code DEFAULT}），
     * 这个是「能按批号选批」的桶。空列表是<b>合法结果</b>，表示该物料不按批次管理或已清零，
     * 调用方应据此走「不选批次、ERP 自动 FIFO」，而不是报错。
     */
    public List<ErpBatchDto> fetchBatches(Long materialId, Long warehouseId) {
        return fetchBatches(java.util.List.of(materialId), warehouseId);
    }

    /**
     * M123：一次拉多个物料的真实批次桶（ERP 侧 {@code materialIds} 逗号分隔，上限 50）。
     *
     * <p>领料/倒冲建单前要问清整单组件——逐物料请求会把一次报工拖成 N 次往返；
     * 超过 50 个物料时按 50 一批切分（超限整批报 10001，会让整张单发不出去）。
     */
    public List<ErpBatchDto> fetchBatches(java.util.List<Long> materialIds, Long warehouseId) {
        if (materialIds == null || materialIds.isEmpty()) {
            return List.of();
        }
        java.util.List<Long> wanted = materialIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        java.util.List<ErpBatchDto> result = new java.util.ArrayList<>();
        for (int from = 0; from < wanted.size(); from += BATCHES_BATCH_SIZE) {
            java.util.List<Long> chunk = wanted.subList(from,
                    Math.min(from + BATCHES_BATCH_SIZE, wanted.size()));
            Map<String, String> query = new LinkedHashMap<>();
            query.put("materialIds", chunk.stream().map(String::valueOf)
                    .collect(java.util.stream.Collectors.joining(",")));
            if (warehouseId != null) {
                query.put("warehouseId", String.valueOf(warehouseId));
            }
            JsonNode data = get(BATCHES_PATH, query);
            if (data != null && !data.isNull()) {
                try {
                    result.addAll(objectMapper.convertValue(data, objectMapper.getTypeFactory()
                            .constructCollectionType(List.class, ErpBatchDto.class)));
                } catch (Exception e) {
                    throw new ErpCallException(-1, "ERP 批次响应解析失败：" + e.getMessage(), false);
                }
            }
        }
        return result;
    }

    /** ERP 批次查询的物料上限（开放接口 MAX_MATERIALS = 50） */
    private static final int BATCHES_BATCH_SIZE = 50;

    /** 查某物料在某仓的结存；无记录返回 null（不是 0，调用方按“未知”处理） */    public ErpStockDto fetchStock(Long materialId, Long warehouseId) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("pageNum", "1");
        query.put("pageSize", "50");
        query.put("materialId", String.valueOf(materialId));
        if (warehouseId != null) {
            query.put("warehouseId", String.valueOf(warehouseId));
        }
        JsonNode data = get(STOCKS_PATH, query);
        if (data == null || data.isNull()) {
            return null;
        }
        try {
            ErpPage<ErpStockDto> page = objectMapper.convertValue(data,
                    objectMapper.getTypeFactory().constructParametricType(ErpPage.class, ErpStockDto.class));
            return page.getRecords().isEmpty() ? null : page.getRecords().get(0);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 库存响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * 拉供应商简表（M118 委外工序下拉）：按关键词取前 50 个，MES 不落镜像。
     *
     * <p>ERP 抖动时抛 {@code ErpCallException}，由调用方决定降级（工序页按「暂时拉不到，
     * 可先手工填已存在供应商」处理，不阻塞工序保存）。</p>
     */
    public List<ErpSupplierDto> fetchSuppliers(String keyword) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("pageNum", "1");
        query.put("pageSize", "50");
        if (StringUtils.hasText(keyword)) {
            query.put("keyword", keyword.trim());
        }
        JsonNode data = get(SUPPLIERS_PATH, query);
        if (data == null || data.isNull()) {
            return List.of();
        }
        JsonNode records = data.get("records");
        if (records == null || !records.isArray()) {
            return List.of();
        }
        try {
            return objectMapper.convertValue(records, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, ErpSupplierDto.class));
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 供应商响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * 拉取物料主数据（增量）：updatedAfter 为空表示全量首拉。
     * ERP 把 Long 序列化成字符串（含 total），这里统一转回数值，避免精度问题。
     */
    public ErpPage<ErpMaterialDto> fetchMaterials(long pageNum, long pageSize, LocalDateTime updatedAfter) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("pageNum", String.valueOf(pageNum));
        query.put("pageSize", String.valueOf(pageSize));
        if (updatedAfter != null) {
            query.put("updatedTimeAfter", updatedAfter.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        }
        JsonNode data = get(MATERIALS_PATH, query);
        if (data == null || data.isNull()) {
            return new ErpPage<>();
        }
        try {
            return objectMapper.convertValue(data,
                    objectMapper.getTypeFactory().constructParametricType(ErpPage.class, ErpMaterialDto.class));
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 物料响应解析失败：" + e.getMessage(), false);
        }
    }

    /**
     * 拉取待交销售订单行（M24-A）：按交期区间分页拉全量，上限 {@value #MAX_SALES_PAGES} 页。
     * ERP 的 total 序列化成字符串，这里只按 records 是否为空判断继续翻页。
     */
    public List<ErpSalesItemDto> fetchOpenSalesItems(LocalDate from, LocalDate to) {
        List<ErpSalesItemDto> all = new ArrayList<>();
        for (int page = 1; page <= MAX_SALES_PAGES; page++) {
            Map<String, String> query = new LinkedHashMap<>();
            query.put("pageNum", String.valueOf(page));
            query.put("pageSize", String.valueOf(SALES_PAGE_SIZE));
            if (from != null) {
                query.put("from", from.toString());
            }
            if (to != null) {
                query.put("to", to.toString());
            }
            JsonNode data = get(SALES_OPEN_ITEMS_PATH, query);
            if (data == null || data.isNull()) {
                break;
            }
            ErpPage<ErpSalesItemDto> pageData;
            try {
                pageData = objectMapper.convertValue(data, objectMapper.getTypeFactory()
                        .constructParametricType(ErpPage.class, ErpSalesItemDto.class));
            } catch (Exception e) {
                throw new ErpCallException(-1, "ERP 待交销售行响应解析失败：" + e.getMessage(), false);
            }
            List<ErpSalesItemDto> records = pageData.getRecords();
            if (records == null || records.isEmpty()) {
                break;
            }
            all.addAll(records);
            if (records.size() < SALES_PAGE_SIZE) {
                break;
            }
        }
        return all;
    }

    /**
     * 销售承诺日回写（M28）：把「这行能哪天交」写到 ERP 销售订单行。
     *
     * <p>失败一律抛出（{@link ErpCallException}），**不返回空结果**——页面必须能区分
     * 「写进去了」和「没写进去」，静默成功会让销售以为已经答复客户。
     */
    public ErpSalesPromiseResponse promiseSales(ErpSalesPromiseRequest request) {
        JsonNode data = post(SALES_PROMISES_PATH, request);
        if (data == null || data.isNull()) {
            throw new ErpCallException(-1, "ERP 销售承诺响应为空", false);
        }
        try {
            return objectMapper.convertValue(data, ErpSalesPromiseResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 销售承诺响应解析失败：" + e.getMessage(), false);
        }
    }

    private JsonNode get(String path, Map<String, String> query) {
        if (!StringUtils.hasText(properties.getAppKey()) || !StringUtils.hasText(properties.getAppSecret())) {
            throw new ErpCallException(-1, "未配置 ERP 开放平台凭据（YICHEN_MES_ERP_APP_KEY/SECRET）", false);
        }
        String canonicalQuery = canonicalQuery(query);
        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String signature = ErpSignatures.sign(properties.getAppSecret(), "GET", path, canonicalQuery,
                timestamp, nonce, new byte[0]);
        String url = baseUrl() + path + (canonicalQuery.isEmpty() ? "" : "?" + canonicalQuery);

        try {
            ResponseEntity<String> response = restClient.get()
                    .uri(URI.create(url))
                    .header("X-App-Key", properties.getAppKey())
                    .header("X-Timestamp", timestamp)
                    .header("X-Nonce", nonce)
                    .header("X-Signature", signature)
                    .retrieve()
                    .toEntity(String.class);
            return unwrap(response.getBody());
        } catch (RestClientResponseException e) {
            JsonNode node = tryParse(e.getResponseBodyAsString());
            int code = node != null && node.hasNonNull("code") ? node.get("code").asInt() : e.getStatusCode().value();
            String message = node != null && node.hasNonNull("message")
                    ? node.get("message").asText()
                    : e.getStatusText();
            throw new ErpCallException(code, "ERP 返回错误：" + message,
                    e.getStatusCode().is5xxServerError() || retryableCode(code));
        } catch (ResourceAccessException e) {
            throw new ErpCallException(-1, "无法连接 ERP（" + url + "）：" + e.getMessage(), true);
        } catch (RestClientException e) {
            throw new ErpCallException(-1, "调用 ERP 失败：" + e.getMessage(), true);
        }
    }

    /** 与 ERP OpenApiSignatureFilter 保持一致：键值分别 UTF-8 编码后按键排序，& 拼接 */
    private String canonicalQuery(Map<String, String> query) {
        TreeMap<String, String> sorted = new TreeMap<>(query);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (e.getValue() == null) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private JsonNode post(String path, Object body) {
        if (!StringUtils.hasText(properties.getAppKey()) || !StringUtils.hasText(properties.getAppSecret())) {
            throw new ErpCallException(-1, "未配置 ERP 开放平台凭据（YICHEN_MES_ERP_APP_KEY/SECRET）", false);
        }
        byte[] payload;
        try {
            payload = objectMapper.writeValueAsBytes(body);
        } catch (Exception e) {
            throw new ErpCallException(-1, "请求体序列化失败：" + e.getMessage(), false);
        }

        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String signature = ErpSignatures.sign(properties.getAppSecret(), "POST", path, "",
                timestamp, nonce, payload);
        String url = baseUrl() + path;

        try {
            ResponseEntity<String> response = restClient.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-App-Key", properties.getAppKey())
                    .header("X-Timestamp", timestamp)
                    .header("X-Nonce", nonce)
                    .header("X-Signature", signature)
                    .body(payload)
                    .retrieve()
                    .toEntity(String.class);
            return unwrap(response.getBody());
        } catch (RestClientResponseException e) {
            JsonNode node = tryParse(e.getResponseBodyAsString());
            int code = node != null && node.hasNonNull("code") ? node.get("code").asInt() : e.getStatusCode().value();
            String message = node != null && node.hasNonNull("message")
                    ? node.get("message").asText()
                    : e.getStatusText();
            throw new ErpCallException(code, "ERP 返回错误：" + message,
                    e.getStatusCode().is5xxServerError() || retryableCode(code));
        } catch (ResourceAccessException e) {
            throw new ErpCallException(-1, "无法连接 ERP（" + url + "）：" + e.getMessage(), true);
        } catch (RestClientException e) {
            throw new ErpCallException(-1, "调用 ERP 失败：" + e.getMessage(), true);
        }
    }

    /** 解包 {code, message, data}，code != 0 抛错 */
    private JsonNode unwrap(String body) {
        JsonNode node = tryParse(body);
        if (node == null) {
            throw new ErpCallException(-1, "ERP 响应非 JSON：" + abbreviate(body), false);
        }
        int code = node.path("code").asInt(-1);
        if (code != 0) {
            throw new ErpCallException(code, "ERP 业务错误：" + node.path("message").asText(""),
                    retryableCode(code));
        }
        return node.get("data");
    }

    private JsonNode tryParse(String body) {
        if (!StringUtils.hasText(body)) {
            return null;
        }
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * ERP 业务码：库存不足（{@code ErrorCode.STOCK_NOT_ENOUGH}）。
     *
     * <p>出库时它的含义是「这个批次桶可发量不够」，既可能真没货，也可能只是批次号不对——
     * M111 靠它判断「要不要换成 FIFO 跨批再试一次」。业务码是五位数字，不能与 HTTP 状态码混比。
     */
    public static final int ERP_STOCK_NOT_ENOUGH = 30001;

    /**
     * 可重试的业务码。30001 库存不足在质量放行场景就是「两张判定抢同一批库存」，
     * 退避后按最新余量重算即可成功；入库/出库原本不会撞到它，扩大口径对它们无影响。
     */
    private boolean retryableCode(int code) {
        return code == 40002 || code == 10005 || code == ERP_STOCK_NOT_ENOUGH;
    }

    private String baseUrl() {
        String url = properties.getBaseUrl() == null ? "" : properties.getBaseUrl().trim();
        if (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private String abbreviate(String body) {
        if (body == null) {
            return "";
        }
        return body.length() <= 200 ? body : body.substring(0, 200) + "...";
    }
}
