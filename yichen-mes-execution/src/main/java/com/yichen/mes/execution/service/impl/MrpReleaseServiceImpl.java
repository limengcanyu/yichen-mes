package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.base.entity.Bom;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MrpLine;
import com.yichen.mes.execution.dto.MrpMakeOrder;
import com.yichen.mes.execution.dto.MrpReleaseRequest;
import com.yichen.mes.execution.dto.MrpReleaseResult;
import com.yichen.mes.execution.dto.MrpReleaseView;
import com.yichen.mes.execution.dto.MrpResult;
import com.yichen.mes.execution.dto.MrpSkipLine;
import com.yichen.mes.execution.entity.MrpRelease;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.MrpReleaseMapper;
import com.yichen.mes.execution.procurement.PurchaseRequisitionPort;
import com.yichen.mes.execution.procurement.RequisitionPushCommand;
import com.yichen.mes.execution.procurement.RequisitionPushLine;
import com.yichen.mes.execution.procurement.RequisitionPushResult;
import com.yichen.mes.execution.service.MrpPlanService;
import com.yichen.mes.execution.service.MrpReleaseService;
import com.yichen.mes.execution.service.WorkOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * MRP 落单（M24-C）。口径见 {@code docs/mrp-release-design.md}。
 *
 * <p>三道防线，缺一个都会出重复单据：
 * <ol>
 *   <li>净需求抵减「已计划量」（{@code CREATED / SCHEDULED} 工单余量）——跨天防重复；</li>
 *   <li>快照指纹幂等 —— 同一时刻误触防重复；</li>
 *   <li>请购单幂等键 {@code MES-<MR 单号>} —— 本地回滚后重试防重复。</li>
 * </ol>
 *
 * <p>时间围栏（M24-D）：只落需求日 ≤ 今天 + {@code fenceDays} 的缺口，围栏外的行标 {@code FENCED} 跳过；
 * 围栏落进批次（{@code fence_days}），重试不带参数则沿用。围栏不影响净需求数值。
 *
 * <p>失败边界：数据不完整（缺工艺路线 / BOM / 需求日）只跳过该行；
 * 外部系统失败（ERP 推送）整批回滚，批次记 {@code FAILED} 供同号重试。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MrpReleaseServiceImpl implements MrpReleaseService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;

    /** 交期落在需求日当天结束（对标 SAP 要求完工日期） */
    private static final LocalTime DUE_TIME = LocalTime.of(23, 59, 59);

    private static final String KIND_MAKE = "MAKE";

    private static final String KIND_BUY = "BUY";

    private static final int MAX_RECENT = 50;

    /** 跳过原因码：围栏外（M24-D）与其他原因分开，前端按码配色 */
    private static final String REASON_FENCED = "FENCED";

    private static final String REASON_MISSING_DUE_DATE = "MISSING_DUE_DATE";

    private static final String REASON_MISSING_ROUTING = "MISSING_ROUTING";

    private static final String REASON_MISSING_BOM = "MISSING_BOM";

    private static final String REASON_UNKNOWN = "UNKNOWN";

    private final MrpPlanService mrpPlanService;
    private final WorkOrderService workOrderService;
    private final PurchaseRequisitionPort purchaseRequisitionPort;
    private final MrpReleaseMapper mrpReleaseMapper;
    private final BomService bomService;
    private final PlatformTransactionManager transactionManager;
    private final ObjectMapper objectMapper;

    @Override
    public MrpReleaseResult release(MrpReleaseRequest request) {
        if (request == null) {
            throw param("落单参数不能为空");
        }
        MrpRelease existing = loadRetryTarget(request.getReleaseNo());

        // 重试沿用批次的窗口：请求没带 from/to 时不能按「今天起 30 天」重算，
        // 否则重试算出的净需求与首次落单不是同一批需求，幂等键也会指向错误内容
        LocalDate from = request.getFrom() != null ? request.getFrom()
                : (existing == null ? null : existing.getFromDate());
        LocalDate to = request.getTo() != null ? request.getTo()
                : (existing == null ? null : existing.getToDate());
        // 围栏同样沿用：重试的语义是「把上次失败的那批补出来」，
        // 按前端当前值重算会落出上次没有的远期行，幂等键却还是同一个
        Integer fenceDays = request.getFenceDays() != null ? request.getFenceDays()
                : (existing == null || existing.getFenceDays() == null ? 0 : existing.getFenceDays());
        MrpResult plan = mrpPlanService.netDemand(from, to, fenceDays);
        int fence = plan.getFenceDays() == null ? 0 : plan.getFenceDays();
        LocalDate fenceEnd = fence > 0 ? LocalDate.now().plusDays(fence) : null;
        if (plan.isErpMissing()) {
            throw new BusinessException(ErrorCode.ERP_UNAVAILABLE,
                    "ERP 不可用，无法计算净需求，不能落单");
        }

        Set<Long> filter = request.getMaterialIds() == null || request.getMaterialIds().isEmpty()
                ? null : new HashSet<>(request.getMaterialIds());
        List<MrpLine> makeTargets = new ArrayList<>();
        List<MrpLine> buyTargets = new ArrayList<>();
        List<MrpSkipLine> skipped = new ArrayList<>();
        collect(plan.getMakeLines(), true, filter, fence, fenceEnd, makeTargets, skipped);
        collect(plan.getBuyLines(), false, filter, fence, fenceEnd, buyTargets, skipped);

        if (makeTargets.isEmpty() && buyTargets.isEmpty()) {
            long fenced = skipped.stream().filter(s -> REASON_FENCED.equals(s.getReasonCode())).count();
            // 全部被围栏挡住必须与「真的没缺口」区分：否则人会以为系统算错了
            throw param(fenced > 0
                    ? "没有可落单的净需求（" + fenced + " 行在时间围栏外）"
                    : "没有可落单的净需求" + skipHint(skipped));
        }

        List<MrpLine> allTargets = new ArrayList<>(makeTargets);
        allTargets.addAll(buyTargets);
        // 快照指纹只做追溯（同指纹多批次 = 出现过重复提交，可排查），不做回放：
        // 回放会让「工单被删/取消、缺口恢复」后再也落不了单，比并发重复更糟。
        // 防重复的唯一闸是「已计划量」抵减（plannedQty）。
        String hash = snapshotHash(allTargets);

        String docNo = existing != null ? existing.getDocNo() : nextDocNo();
        MrpRelease record = existing != null ? existing : new MrpRelease();
        record.setDocNo(docNo);
        record.setFromDate(plan.getFrom());
        record.setToDate(plan.getTo());
        record.setSnapshotHash(hash);
        record.setFenceDays(fence);
        record.setStatus("PENDING");
        record.setRemark(request.getRemark());

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        MrpReleaseResult result;
        try {
            result = tx.execute(status ->
                    doRelease(record, docNo, plan, fence, makeTargets, buyTargets, skipped));
        } catch (RuntimeException e) {
            // 整批回滚后单独落一条 FAILED，供「为什么这批没成」可查、可同号重试
            markFailed(record, e.getMessage());
            throw e;
        }
        if (result == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "落单未返回结果");
        }
        return result;
    }

    @Override
    public List<MrpReleaseView> recent(int limit) {
        int size = limit <= 0 ? 10 : Math.min(limit, MAX_RECENT);
        List<MrpRelease> list = mrpReleaseMapper.selectList(Wrappers.<MrpRelease>lambdaQuery()
                .orderByDesc(MrpRelease::getCreatedTime)
                .orderByDesc(MrpRelease::getDocNo)
                .last("LIMIT " + size));
        List<MrpReleaseView> views = new ArrayList<>(list.size());
        for (MrpRelease r : list) {
            MrpReleaseView v = new MrpReleaseView();
            v.setId(r.getId());
            v.setDocNo(r.getDocNo());
            v.setStatus(r.getStatus());
            v.setFromDate(r.getFromDate());
            v.setToDate(r.getToDate());
            v.setMakeCount(r.getMakeCount());
            v.setBuyCount(r.getBuyCount());
            v.setMakeQty(r.getMakeQty());
            v.setBuyQty(r.getBuyQty());
            v.setWorkOrderNos(r.getWorkOrderNos());
            v.setRequisitionNo(r.getRequisitionNo());
            v.setFenceDays(r.getFenceDays() == null ? 0 : r.getFenceDays());
            v.setErrorMsg(r.getErrorMsg());
            v.setCreatedTime(r.getCreatedTime());
            v.setRemark(r.getRemark());
            views.add(v);
        }
        return views;
    }

    // ---------------- 选行 ----------------

    /**
     * 分类净需求行：可落单 → targets；不可落单 → skipped（带原因）；已满足静默略过。
     *
     * <p>未知行（库存/在途查不到）一律不落单：此时无法判断会不会与既有供给重复。
     */
    private void collect(List<MrpLine> lines, boolean make, Set<Long> filter,
                         int fenceDays, LocalDate fenceEnd,
                         List<MrpLine> targets, List<MrpSkipLine> skipped) {
        for (MrpLine line : lines) {
            if (filter != null && !filter.contains(line.getMaterialId())) {
                continue;
            }
            if (line.getNetQty() == null) {
                skipped.add(skip(line, make ? KIND_MAKE : KIND_BUY,
                        REASON_UNKNOWN, unknownReason(line)));
                continue;
            }
            if (line.getNetQty().signum() <= 0) {
                continue;
            }
            if (line.getEarliestDate() == null) {
                skipped.add(skip(line, make ? KIND_MAKE : KIND_BUY,
                        REASON_MISSING_DUE_DATE, "缺少需求日，无法确定交期"));
                continue;
            }
            // 围栏按「最早需求日」判断：合并口径下同一物料只有一个需求日（见设计 §4.6）
            if (fenceEnd != null && line.getEarliestDate().isAfter(fenceEnd)) {
                skipped.add(skip(line, make ? KIND_MAKE : KIND_BUY, REASON_FENCED,
                        "需求日 " + line.getEarliestDate() + " 超出落单围栏（" + fenceDays
                                + " 天，今天起至 " + fenceEnd + "）"));
                continue;
            }
            if (make) {
                if (line.getRoutingId() == null) {
                    skipped.add(skip(line, KIND_MAKE, REASON_MISSING_ROUTING,
                            "没有可用工艺路线（工单必须引用路线）"));
                    continue;
                }
                if (line.getBomId() == null && line.getMaterialId() != null) {
                    // 兜一次：展开时没带出 BOM，仍按物料取生效 BOM（工单只存 BOM id）
                    Bom active = bomService.findActiveByProduct(line.getMaterialId());
                    if (active != null) {
                        line.setBomId(active.getId());
                    }
                }
                if (line.getBomId() == null) {
                    skipped.add(skip(line, KIND_MAKE, REASON_MISSING_BOM, "没有已发布 BOM"));
                    continue;
                }
            }
            targets.add(line);
        }
    }

    private MrpSkipLine skip(MrpLine line, String kind, String reasonCode, String reason) {
        MrpSkipLine s = new MrpSkipLine();
        s.setMaterialId(line.getMaterialId());
        s.setMaterialCode(line.getMaterialCode());
        s.setMaterialName(line.getMaterialName());
        s.setKind(kind);
        s.setReasonCode(reasonCode);
        s.setReason(reason);
        return s;
    }

    private String unknownReason(MrpLine line) {
        if ("STOCK".equals(line.getUnknownReason())) {
            return "库存未知（ERP 库存接口不可用），先修复数据再落单";
        }
        if ("IN_TRANSIT".equals(line.getUnknownReason())) {
            return "采购在途未知（ERP 在途接口不可用），先修复数据再落单";
        }
        return "供给未知，先修复数据再落单";
    }

    private String skipHint(List<MrpSkipLine> skipped) {
        if (skipped.isEmpty()) {
            return "";
        }
        MrpSkipLine first = skipped.get(0);
        return "（" + nvl(first.getMaterialCode()) + "：" + first.getReason()
                + "，共 " + skipped.size() + " 行未落单）";
    }

    // ---------------- 事务内：建单 + 推送 ----------------

    private MrpReleaseResult doRelease(MrpRelease record, String docNo, MrpResult plan, int fenceDays,
                                       List<MrpLine> makeTargets, List<MrpLine> buyTargets,
                                       List<MrpSkipLine> skipped) {
        MrpReleaseResult result = new MrpReleaseResult();
        result.setDocNo(docNo);
        result.setFrom(plan.getFrom());
        result.setTo(plan.getTo());
        result.setFenceDays(fenceDays);
        result.setSkipped(skipped);

        BigDecimal makeQty = BigDecimal.ZERO;
        List<String> workOrderNos = new ArrayList<>();
        for (MrpLine line : makeTargets) {
            WorkOrder wo = new WorkOrder();
            wo.setProductMaterialId(line.getMaterialId());
            wo.setBomId(line.getBomId());
            wo.setRoutingId(line.getRoutingId());
            // M117：工单量用建议开工量（生产批量取整后），净需求仍原样留在明细上
            BigDecimal makeOrderQty = orderQty(line);
            wo.setPlanQty(makeOrderQty);
            // 只写交期：plan_start/end 归排程回写，建单写死会让排程自我参照
            wo.setDueTime(line.getEarliestDate().atTime(DUE_TIME));
            wo.setSourceType("MRP");
            wo.setSourceOrderNo(docNo);
            wo.setRemark(makeLotRemark(line, makeOrderQty, "MRP 落单 " + docNo));
            WorkOrder created = workOrderService.create(wo);

            MrpMakeOrder mo = new MrpMakeOrder();
            mo.setMaterialId(line.getMaterialId());
            mo.setMaterialCode(line.getMaterialCode());
            mo.setMaterialName(line.getMaterialName());
            mo.setWorkOrderId(created.getId());
            mo.setWorkOrderNo(created.getDocNo());
            mo.setQuantity(makeOrderQty);
            mo.setDueDate(line.getEarliestDate());
            result.getMakeOrders().add(mo);
            workOrderNos.add(created.getDocNo());
            makeQty = makeQty.add(makeOrderQty);
        }

        BigDecimal buyQty = BigDecimal.ZERO;
        if (!buyTargets.isEmpty()) {
            RequisitionPushCommand command = new RequisitionPushCommand();
            command.setDocNo(docNo);
            command.setIdempotencyKey("MES-" + docNo);
            command.setExternalNo(docNo);
            command.setRequestDate(LocalDate.now());
            command.setRemark("MRP 落单 " + docNo);
            for (MrpLine line : buyTargets) {
                RequisitionPushLine pushLine = new RequisitionPushLine();
                pushLine.setMaterialId(line.getMaterialId());
                // M115：采购件按批量取整后的建议量下单（净需求仍原样保留在行上，两者不合并）
                BigDecimal qty = orderQty(line);
                pushLine.setQuantity(qty);
                // M24-F：带上 MRP 需求日，ERP 落 pur_requisition_item.delivery_date，
                // 下次 MRP 回读在途时就能按时间分档（不传 = 这份在途永远抵所有行）
                pushLine.setDeliveryDate(line.getEarliestDate());
                // 单价不传：由 ERP 转单时回退物料采购价，避免两套定价口径
                pushLine.setRemark(lotRemark(line, qty));
                command.getLines().add(pushLine);
                buyQty = buyQty.add(qty);
            }
            RequisitionPushResult pushed = purchaseRequisitionPort.push(command);
            result.setRequisitionNo(pushed.getBizNo());
        }

        result.setBuyCount(buyTargets.size());
        result.setBuyQty(buyQty);
        result.setStatus(skipped.isEmpty() ? "SUCCESS" : "PARTIAL");
        result.setMessage(skipped.isEmpty() ? null
                : "有 " + skipped.size() + " 行因数据不完整未落单，其余已生成");

        record.setStatus(result.getStatus());
        record.setMakeCount(result.getMakeOrders().size());
        record.setBuyCount(buyTargets.size());
        record.setMakeQty(makeQty);
        record.setBuyQty(buyQty);
        record.setWorkOrderNos(cut(String.join(",", workOrderNos), 1000));
        record.setRequisitionNo(cut(result.getRequisitionNo(), 32));
        record.setPayloadJson(json(result));
        record.setErrorMsg(null);
        save(record);
        return result;
    }

    // ---------------- 幂等 / 重试 / 落库 ----------------

    private MrpRelease loadRetryTarget(String releaseNo) {
        if (!StringUtils.hasText(releaseNo)) {
            return null;
        }
        MrpRelease existing = mrpReleaseMapper.selectOne(Wrappers.<MrpRelease>lambdaQuery()
                .eq(MrpRelease::getDocNo, releaseNo.trim()));
        if (existing == null) {
            throw param("落单批次不存在：" + releaseNo);
        }
        if ("SUCCESS".equals(existing.getStatus())) {
            throw param("批次 " + releaseNo + " 已成功，无需重试");
        }
        return existing;
    }

    private void save(MrpRelease record) {
        if (record.getId() == null) {
            mrpReleaseMapper.insert(record);
        } else {
            mrpReleaseMapper.updateById(record);
        }
    }

    /** 失败记录用独立事务写：主事务已回滚，否则「为什么没成」也跟着消失 */
    private void markFailed(MrpRelease record, String detail) {
        TransactionTemplate rn = new TransactionTemplate(transactionManager);
        rn.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            rn.executeWithoutResult(status -> {
                MrpRelease row = mrpReleaseMapper.selectOne(Wrappers.<MrpRelease>lambdaQuery()
                        .eq(MrpRelease::getDocNo, record.getDocNo()));
                if (row == null) {
                    row = new MrpRelease();
                    row.setDocNo(record.getDocNo());
                    row.setFromDate(record.getFromDate());
                    row.setToDate(record.getToDate());
                    row.setSnapshotHash(record.getSnapshotHash());
                    // 围栏必须留在失败批次上，否则同号重试会按 0（不限）落出上次没有的远期行
                    row.setFenceDays(record.getFenceDays());
                    row.setRemark(record.getRemark());
                }
                row.setStatus("FAILED");
                row.setErrorMsg(cut(detail, 500));
                row.setMakeCount(0);
                row.setBuyCount(0);
                row.setMakeQty(BigDecimal.ZERO);
                row.setBuyQty(BigDecimal.ZERO);
                if (row.getId() == null) {
                    mrpReleaseMapper.insert(row);
                } else {
                    mrpReleaseMapper.updateById(row);
                }
            });
        } catch (RuntimeException e) {
            log.warn("落单失败记录落库失败（批次 {}）：{}", record.getDocNo(), e.getMessage());
        }
    }

    private String nextDocNo() {
        String head = "MR" + LocalDate.now().format(DATE);
        long count = mrpReleaseMapper.selectCount(Wrappers.<MrpRelease>lambdaQuery()
                .likeRight(MrpRelease::getDocNo, head));
        return head + String.format("%04d", count + 1);
    }

    /**
     * 快照指纹：按物料排序的 {@code materialId|下单量|earliestDate}，SHA256 前 32 位。
     *
     * <p>M115 起用 {@link #orderQty} 而不是 {@code netQty}：批量参数（起订/整箱）改了会让下单量变，
     * 指纹若只看净需求，同一份计划会被判成「没变化」而拒绝二次落单，改参数要等需求变化才生效。
     */
    private String snapshotHash(List<MrpLine> lines) {
        List<String> parts = new ArrayList<>(lines.size());
        for (MrpLine line : lines) {
            parts.add(line.getMaterialId() + "|" + num(orderQty(line)) + "|" + line.getEarliestDate());
        }
        parts.sort(Comparator.naturalOrder());
        return sha256(String.join(";", parts)).substring(0, 32);
    }

    /**
     * 实际下单/开工量（M115 采购、M117 自制）：两类件都用批量取整后的 {@code lotSizingQty}，
     * 无建议（旧快照 / 供给未知 / 净需求为 0）时回退净需求。
     *
     * <p>回退是给「旧快照 / 供给未知」留的兜底：{@code lotSizingQty} 为 null 时不能凭空造一个量。
     */
    private static BigDecimal orderQty(MrpLine line) {
        BigDecimal lot = line.getLotSizingQty();
        if (lot != null && lot.signum() > 0) {
            return lot;
        }
        return line.getNetQty();
    }

    /**
     * 自制工单的备注（M117）：取整过就写明「净需求 37，按生产批量（最小 20 / 舍入 10）取整为 40」。
     *
     * <p>与采购侧的 {@link #lotRemark} 同理：工单量比 MRP 净需求大时不说明，车间会当成需求算错。
     */
    private static String makeLotRemark(MrpLine line, BigDecimal qty, String prefix) {
        StringBuilder sb = new StringBuilder(prefix).append("，净需求 ").append(num(line.getNetQty()));
        if (Boolean.TRUE.equals(line.getLotSizeRounded())) {
            sb.append("，按生产批量（");
            boolean hasMin = line.getMinProductionQty() != null;
            if (hasMin) {
                sb.append("最小 ").append(num(line.getMinProductionQty()));
            }
            if (line.getProductionRounding() != null) {
                if (hasMin) {
                    sb.append(" / ");
                }
                sb.append("舍入 ").append(num(line.getProductionRounding()));
            }
            sb.append("）取整为 ").append(num(qty));
        }
        return sb.append(" @ ").append(line.getEarliestDate()).toString();
    }

    /**
     * 采购请购行的备注（M115）：取整过就写明「净需求 37，按起订 500 / 倍数 300 取整为 500」。
     *
     * <p>为什么必须写：采购员看到请购 500、而 MRP 页面净需求 37，不去说明会被当成重复下单，
     * 反过来也可能照着 37 改小，破坏供应商的最小起订量。
     */
    private static String lotRemark(MrpLine line, BigDecimal qty) {
        StringBuilder sb = new StringBuilder("MRP 净需求 ").append(num(line.getNetQty()));
        if (Boolean.TRUE.equals(line.getLotSizeRounded())) {
            sb.append("，按");
            boolean hasMoq = line.getMinOrderQty() != null;
            if (hasMoq) {
                sb.append("起订 ").append(num(line.getMinOrderQty()));
            }
            if (line.getOrderMultiple() != null) {
                if (hasMoq) {
                    sb.append(" / ");
                }
                sb.append("倍数 ").append(num(line.getOrderMultiple()));
            }
            sb.append(" 取整为 ").append(num(qty));
        }
        return sb.append("，需求日 ").append(line.getEarliestDate()).toString();
    }

    private String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "SHA-256 不可用");
        }
    }

    private String json(MrpReleaseResult result) {
        try {
            return objectMapper.writeValueAsString(result);
        } catch (Exception e) {
            // 批次快照只用于展示与追溯，写不进去不能拖垮落单本身
            log.warn("落单结果序列化失败：{}", e.getMessage());
            return null;
        }
    }

    private static String num(BigDecimal value) {
        return value == null ? "0" : value.stripTrailingZeros().toPlainString();
    }

    private static String cut(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static String nvl(String text) {
        return text == null ? "-" : text;
    }

    private static BusinessException param(String message) {
        return new BusinessException(ErrorCode.PARAM_ERROR, message);
    }
}
