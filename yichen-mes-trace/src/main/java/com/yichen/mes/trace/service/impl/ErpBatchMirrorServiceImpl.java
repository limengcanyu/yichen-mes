package com.yichen.mes.trace.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.trace.ErpBatchScope;
import com.yichen.mes.execution.trace.ErpBatchScopePort;
import com.yichen.mes.execution.trace.ErpBatchSnapshot;
import com.yichen.mes.execution.trace.ErpBatchSource;
import com.yichen.mes.trace.dto.BatchCandidate;
import com.yichen.mes.trace.dto.BatchCandidateView;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.service.BatchService;
import com.yichen.mes.trace.service.ErpBatchMirrorService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * ERP 批次按需镜像（M112）。
 *
 * <p>每次打开选批弹窗都会：拉一次 ERP → 把结果 upsert 进本地批次台账（成 {@code source=ERP} 行，
 * 这样谱系边与追溯仍能落到本地 batch_id）→ 与本地手工批次合并返回。
 *
 * <p>三条规则各自对应一个失败模式，改动前务必读完：
 * <ol>
 *   <li><b>只覆写 remainingQty，绝不覆写 qty</b>——{@code qty} 是「累计入库量」这个事实，
 *       每轮同步都写它等于把历史抹掉（同「累计量 + 冲减量」原则）；</li>
 *   <li><b>手工批次与 ERP 批号同名时不改行</b>，只标 {@code conflict}——自动认领会悄悄把
 *       既有谱系的语义改成「来自 ERP 那批」，这是人才能决定的事；</li>
 *   <li><b>ERP 不可达不抛异常</b>，返回本地存量 + {@code stale}——查询类校验默认「查不到就放行 + 留痕」，
 *       否则 ERP 一次抖动就让车间开不了领料单。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ErpBatchMirrorServiceImpl implements ErpBatchMirrorService, ErpBatchScopePort {

    /** tr_batch.batch_no 列宽；ERP 批号超长只截断留痕，不拒整单 */
    private static final int BATCH_NO_MAX = 64;

    private final BatchService batchService;
    private final ObjectProvider<ErpBatchSource> erpBatchSource;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BatchCandidateView listForIssue(Long materialId, Long warehouseId) {
        if (materialId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料必填");
        }
        BatchCandidateView view = new BatchCandidateView();
        // 多实现择一必须自己遍历：getIfAvailable() 在多实现时会抛 NoUniqueBeanDefinitionException
        ErpBatchSource source = erpBatchSource.orderedStream().findFirst().orElse(null);
        if (source == null) {
            return stale(view, materialId, "ERP 集成未启用（未配置 yichen.mes.erp.enabled 或缺少实现）");
        }

        List<ErpBatchSnapshot> snapshots;
        try {
            snapshots = source.fetch(materialId, warehouseId);
        } catch (Exception e) {
            log.warn("拉取 ERP 批次失败，返回本地存量供选批：materialId={}, warehouseId={}, 原因={}",
                    materialId, warehouseId, e.getMessage());
            return stale(view, materialId, e.getMessage());
        }
        if (snapshots == null) {
            snapshots = List.of();
        }

        LocalDateTime now = LocalDateTime.now();
        Set<String> erpBatchNos = new HashSet<>();
        List<BatchCandidate> candidates = new ArrayList<>(snapshots.size() + 4);
        for (ErpBatchSnapshot snapshot : snapshots) {
            if (snapshot == null || snapshot.getBatchNo() == null || snapshot.getBatchNo().isBlank()) {
                continue;
            }
            String batchNo = truncate(snapshot.getBatchNo());
            erpBatchNos.add(batchNo);
            Batch mirrored = upsert(snapshot, batchNo, materialId, warehouseId, now, false);
            // 只在真拿到 ERP 镜像行时收录：命中同名手工批次时 upsert 原样返回那一行，
            // 它会被 manualCandidates 以 conflict=true 统一收一次。两处都收会出现
            // 「同一个 batchId 两行、一行标冲突一行不标」，页面看起来像两个不同批次（真机踩到）。
            if (Batch.SOURCE_ERP.equals(mirrored.getSource())) {
                candidates.add(toCandidate(mirrored, false));
            }
        }

        // 本物料在 ERP 无真实批次桶：空清单 + 语义标志（前端据此提示「可直接发料，ERP 自动 FIFO」）
        view.setNoBatchManaged(snapshots.isEmpty());
        view.setSyncedTime(now);
        candidates.addAll(manualCandidates(materialId, erpBatchNos));
        view.setCandidates(candidates);
        log.info("选批候选：materialId={}, ERP 批次数={}, 本地候选合计={}", materialId, erpBatchNos.size(),
                candidates.size());
        return view;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BatchCandidate adopt(Long batchId) {
        if (batchId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "批次必填");
        }
        Batch batch = batchService.getById(batchId);
        if (batch == null) {
            throw new BusinessException(ErrorCode.BATCH_NOT_FOUND, "批次不存在：" + batchId);
        }
        if (Batch.SOURCE_ERP.equals(batch.getSource())) {
            return toCandidate(batch, false);
        }
        ErpBatchSource source = erpBatchSource.orderedStream().findFirst().orElse(null);
        if (source == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "ERP 集成未启用，无法认领");
        }
        List<ErpBatchSnapshot> snapshots;
        try {
            snapshots = source.fetch(batch.getMaterialId(), batch.getWarehouseId());
        } catch (Exception e) {
            // 认领是写操作，不能像查询那样「查不到就放行」：拿不到 ERP 真值就不改数据
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "ERP 暂不可达，稍后再认领：" + e.getMessage());
        }
        ErpBatchSnapshot hit = (snapshots == null ? List.<ErpBatchSnapshot>of() : snapshots).stream()
                .filter(s -> s != null && s.getBatchNo() != null
                        && truncate(s.getBatchNo()).equals(batch.getBatchNo()))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.BATCH_NOT_FOUND,
                        "ERP 该仓没有批号 " + batch.getBatchNo() + "，不能认领"));
        Batch adopted = upsert(hit, truncate(hit.getBatchNo()), batch.getMaterialId(), batch.getWarehouseId(),
                LocalDateTime.now(), true);
        log.info("手工批次已认领为 ERP 批次：batchId={}, batchNo={}", adopted.getId(), adopted.getBatchNo());
        return toCandidate(adopted, false);
    }

    /** 单条 upsert：新建镜像行，或只刷新已有镜像行的量/状态/同步时刻 */
    private Batch upsert(ErpBatchSnapshot snapshot, String batchNo, Long materialId, Long warehouseId,
                         LocalDateTime now, boolean adoptManual) {
        BigDecimal quantity = snapshot.getQuantity() == null ? BigDecimal.ZERO : snapshot.getQuantity();
        Batch existing = findLocal(materialId, batchNo);
        if (existing == null) {
            Batch created = new Batch();
            created.setBatchNo(batchNo);
            created.setMaterialId(materialId);
            created.setMaterialCode(snapshot.getMaterialCode());
            created.setBatchType("INCOMING");
            created.setQty(quantity);
            created.setRemainingQty(quantity);
            created.setExpireDate(snapshot.getExpiryDate());
            created.setSourceOrderNo(truncateOrNull(snapshot.getSourceDocNo(), 64));
            created.setStatus(mapStatus(snapshot.getBatchStatus(), null));
            created.setSource(Batch.SOURCE_ERP);
            created.setWarehouseId(warehouseId);
            created.setErpSyncedTime(now);
            created.setErpBucket(Batch.ERP_BUCKET_YES);
            batchService.save(created);
            return created;
        }
        if (!Batch.SOURCE_ERP.equals(existing.getSource())) {
            if (!adoptManual) {
                // 手工批次与 ERP 批号同名：不改，交给页面标 conflict 由人决定
                return existing;
            }
            // 人已确认「这两行是同一批」：只换来源语义 + 刷快照值，qty 与谱系一律不动
            existing.setSource(Batch.SOURCE_ERP);
            existing.setWarehouseId(warehouseId);
            existing.setErpSyncedTime(now);
            existing.setErpBucket(Batch.ERP_BUCKET_YES);
            existing.setStatus(mapStatus(snapshot.getBatchStatus(), existing.getStatus()));
            if (snapshot.getExpiryDate() != null) {
                existing.setExpireDate(snapshot.getExpiryDate());
            }
            existing.setRemainingQty(quantity);
            batchService.updateById(existing);
            return existing;
        }
        // 只刷快照值：remaining_qty / status / expire_date / 同步时刻；qty 是累计入库事实，永不覆写
        existing.setRemainingQty(quantity);
        if (snapshot.getExpiryDate() != null) {
            existing.setExpireDate(snapshot.getExpiryDate());
        }
        existing.setStatus(mapStatus(snapshot.getBatchStatus(), existing.getStatus()));
        existing.setWarehouseId(warehouseId);
        existing.setErpSyncedTime(now);
        existing.setErpBucket(Batch.ERP_BUCKET_YES);
        batchService.updateById(existing);
        return existing;
    }

    /**
     * M123：一次性问清整单组件的 ERP 批次范围，并把结果落成本地批次台账。
     *
     * <p>三件必须一起做，缺一件分配就会选错批次：
     * <ol>
     *   <li><b>镜像 ERP 真桶</b>（{@link #upsert}）——本地要有 batch_id 才能记谱系，且要把可用量刷成 ERP 真值；</li>
     *   <li><b>打标</b>：出现的批号 {@code erp_bucket=YES}，本物料其余 {@code MANUAL} 行 {@code NO}；</li>
     *   <li><b>组范围</b>：物料有桶 → 返回桶清单（分配只从这些批号里挑）；物料零桶 → 空清单（ERP 不按批管理）。</li>
     * </ol>
     *
     * <p>查询失败一律返回 {@code UNKNOWN} 并带原因，不抛：领料前的查询类校验默认「查不到就放行 + 留痕」。
     */
    @Override
    public ErpBatchScope resolve(List<Long> materialIds, Long warehouseId) {
        if (materialIds == null || materialIds.isEmpty()) {
            return ErpBatchScope.unknown("没有物料可查");
        }
        List<Long> wanted = materialIds.stream().filter(Objects::nonNull).distinct().toList();
        ErpBatchSource source = erpBatchSource.orderedStream().findFirst().orElse(null);
        if (source == null) {
            return ErpBatchScope.unknown("ERP 集成未启用");
        }
        Map<Long, List<ErpBatchSnapshot>> fetched;
        try {
            fetched = source.fetchAll(wanted, warehouseId);
        } catch (Exception e) {
            log.warn("领料前拉取 ERP 批次范围失败，按未校验放行：materials={}, 原因={}", wanted.size(), e.getMessage());
            return ErpBatchScope.unknown(e.getMessage());
        }
        if (fetched == null) {
            // 约定：null = 「没查」（集成未启用）。绝不能退化成「每个物料零桶」——
            // 那会把所有领料事件的批号都置空，本地谱系与 ERP 实际出库批次从此对不上
            return ErpBatchScope.unknown("ERP 集成未启用");
        }
        LocalDateTime now = LocalDateTime.now();
        Map<Long, List<ErpBatchScope.ErpBatchBucket>> byMaterial = new LinkedHashMap<>();
        for (Long materialId : wanted) {
            List<ErpBatchSnapshot> snapshots = fetched.getOrDefault(materialId, List.of());
            Set<String> erpBatchNos = new LinkedHashSet<>();
            List<ErpBatchScope.ErpBatchBucket> buckets = new ArrayList<>(snapshots.size());
            for (ErpBatchSnapshot snapshot : snapshots) {
                if (snapshot == null || snapshot.getBatchNo() == null || snapshot.getBatchNo().isBlank()) {
                    continue;
                }
                String batchNo = truncate(snapshot.getBatchNo());
                erpBatchNos.add(batchNo);
                upsert(snapshot, batchNo, materialId, warehouseId, now, false);
                buckets.add(new ErpBatchScope.ErpBatchBucket(batchNo, snapshot.getQuantity(),
                        snapshot.getExpiryDate()));
            }
            markMissingManual(materialId, erpBatchNos);
            byMaterial.put(materialId, buckets);
        }
        log.info("领料前 ERP 批次范围：物料 {} 个，桶合计 {}", wanted.size(),
                byMaterial.values().stream().mapToInt(List::size).sum());
        return ErpBatchScope.queried(byMaterial);
    }

    /**
     * 本物料里 ERP 这次没返回的 {@code MANUAL} 行标 {@code erp_bucket=NO}——它们不能参与分配。
     *
     * <p>只动 {@code MANUAL}：{@code ERP} 镜像行本次没出现意味着「ERP 那边已经清空了」，
     * 但它的处置是「可用量归零」而不是「标成无桶」（它是真桶，只是空了）；
     * {@code VOID} 行跳过——停用是终态，不该被一次同步改写。
     */
    private void markMissingManual(Long materialId, Set<String> erpBatchNos) {
        List<Batch> manuals = batchService.list(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, materialId)
                .eq(Batch::getSource, Batch.SOURCE_MANUAL)
                .ne(Batch::getStatus, Batch.STATUS_VOID));
        for (Batch manual : manuals) {
            String expected = erpBatchNos.contains(manual.getBatchNo())
                    ? Batch.ERP_BUCKET_YES : Batch.ERP_BUCKET_NO;
            if (!expected.equals(manual.getErpBucket())) {
                manual.setErpBucket(expected);
                batchService.updateById(manual);
            }
        }
    }

    /**
     * 状态映射：ERP 档案状态优先，本地状态只在「同步把量补回来」时被放开。
     *
     * <p>为什么不一概按 ERP 覆写：{@code LOCKED} 是 MES 自己的齐套锁，ERP 不知道它，
     * 每轮同步都改回 {@code AVAILABLE} 等于把用户的锁悄悄解掉。反过来，
     * 本地 {@code CONSUMED}（发完过）而 ERP 又有量（退货回补 / 补料入库），必须放开，
     * 否则这个批次永远选不到。
     */
    private String mapStatus(String erpArchiveStatus, String current) {
        if ("FROZEN".equalsIgnoreCase(erpArchiveStatus)) {
            return "LOCKED";
        }
        if ("EXPIRED".equalsIgnoreCase(erpArchiveStatus)) {
            return "EXPIRED";
        }
        if (current == null || "CONSUMED".equals(current)) {
            return "AVAILABLE";
        }
        return current;
    }

    /** 本地候选：手工批次里还能用的（AVAILABLE / LOCKED 且有量），同名的标 conflict */
    private List<BatchCandidate> manualCandidates(Long materialId, Set<String> erpBatchNos) {
        List<Batch> manuals = batchService.list(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, materialId)
                .eq(Batch::getSource, Batch.SOURCE_MANUAL)
                .in(Batch::getStatus, List.of("AVAILABLE", "LOCKED"))
                .gt(Batch::getRemainingQty, BigDecimal.ZERO));
        List<BatchCandidate> result = new ArrayList<>(manuals.size());
        for (Batch manual : manuals) {
            result.add(toCandidate(manual, erpBatchNos.contains(manual.getBatchNo())));
        }
        result.sort(Comparator
                .comparing(BatchCandidate::getExpireDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(BatchCandidate::getBatchNo));
        return result;
    }

    /**
     * ERP 不可达：返回本地存量，不抛异常。
     *
     * <p>本地存量对两类批次的处理不同：已镜像的 ERP 行标 {@code stale}（数字是上次同步的），
     * 手工批次<b>照常返回</b>——它本来就不依赖 ERP，ERP 一次抖动不该让车间连手工料都领不了。
     */
    private BatchCandidateView stale(BatchCandidateView view, Long materialId, String reason) {
        List<Batch> mirrors = batchService.list(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, materialId)
                .eq(Batch::getSource, Batch.SOURCE_ERP)
                .in(Batch::getStatus, List.of("AVAILABLE", "LOCKED"))
                .gt(Batch::getRemainingQty, BigDecimal.ZERO));
        List<BatchCandidate> candidates = new ArrayList<>(mirrors.size() + 4);
        Set<String> erpBatchNos = new HashSet<>();
        LocalDateTime latest = null;
        for (Batch mirror : mirrors) {
            BatchCandidate candidate = toCandidate(mirror, false);
            candidate.setStale(true);
            candidates.add(candidate);
            erpBatchNos.add(mirror.getBatchNo());
            if (mirror.getErpSyncedTime() != null
                    && (latest == null || mirror.getErpSyncedTime().isAfter(latest))) {
                latest = mirror.getErpSyncedTime();
            }
        }
        candidates.addAll(manualCandidates(materialId, erpBatchNos));
        candidates.sort(Comparator
                .comparing(BatchCandidate::getExpireDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(BatchCandidate::getBatchNo));
        view.setCandidates(candidates);
        view.setStale(true);
        view.setSyncError(reason == null ? "ERP 不可达" : reason);
        view.setSyncedTime(latest);
        return view;
    }

    private BatchCandidate toCandidate(Batch batch, boolean conflict) {
        BatchCandidate candidate = new BatchCandidate();
        candidate.setBatchId(batch.getId());
        candidate.setBatchNo(batch.getBatchNo());
        candidate.setMaterialId(batch.getMaterialId());
        candidate.setMaterialCode(batch.getMaterialCode());
        candidate.setSource(batch.getSource() == null ? Batch.SOURCE_MANUAL : batch.getSource());
        candidate.setRemainingQty(batch.getRemainingQty());
        candidate.setQty(batch.getQty());
        candidate.setExpireDate(batch.getExpireDate());
        candidate.setWarehouseId(batch.getWarehouseId());
        candidate.setErpSyncedTime(batch.getErpSyncedTime());
        candidate.setErpBucket(batch.getErpBucket());
        candidate.setConflict(conflict);
        return candidate;
    }

    private Batch findLocal(Long materialId, String batchNo) {
        return batchService.getOne(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, materialId)
                .eq(Batch::getBatchNo, batchNo), false);
    }

    private static String truncate(String value) {
        return value.length() <= BATCH_NO_MAX ? value : value.substring(0, BATCH_NO_MAX);
    }

    private static String truncateOrNull(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
