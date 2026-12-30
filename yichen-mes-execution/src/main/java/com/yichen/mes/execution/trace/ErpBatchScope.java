package com.yichen.mes.execution.trace;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * ERP 批次可用范围（M123）：领料/倒冲分配批次前，先问一次 ERP「这些物料在这个仓有哪些真桶、各多少」。
 *
 * <p>为什么必须有这个东西：{@code tr_batch} 里既有 {@code source=ERP} 的镜像行，也有
 * {@code source=MANUAL} 的本地自造行（期初、手工建档、完工入库），而旧的分配逻辑
 * 只看「本地还有量」不看来源。于是一个 ERP 根本没有的批号被选中 → ERP 按批号精确扣桶报 30001
 * → M111 降级跨批若总量也不够就 DEAD，撤销时又把料回补到那个假批次上。
 *
 * <p>口径：<b>「本地有」不算有，「ERP 有」才算有</b>。本对象只搬运「ERP 长什么样」的事实，
 * 怎么用（放行/拦截/不带批号）由调用方决定，这样两边可以分别测试。
 */
@Data
@NoArgsConstructor
public class ErpBatchScope {

    /** 未查询：ERP 集成关闭，或调用失败（按 D4 降级放行、不带批号、留痕） */
    public static final String MODE_UNKNOWN = "UNKNOWN";

    /** 已查询：按 {@link #byMaterial} 逐物料判定（有桶 = BATCHED，空 = ERP 不按批管理） */
    public static final String MODE_QUERIED = "QUERIED";

    private String mode = MODE_UNKNOWN;

    /** 未查询时的原因（写进 remark 留痕，人要知道这批料是「没校验」放过去的） */
    private String reason;

    /** 物料 ID → ERP 真实桶清单；查过但该物料不在 map 里（或清单为空）表示 ERP 不按批管理 */
    private Map<Long, List<ErpBatchBucket>> byMaterial = Map.of();

    /** 未校验（ERP 不可用/未启用） */
    public static ErpBatchScope unknown(String reason) {
        ErpBatchScope scope = new ErpBatchScope();
        scope.setMode(MODE_UNKNOWN);
        scope.setReason(reason);
        return scope;
    }

    public static ErpBatchScope queried(Map<Long, List<ErpBatchBucket>> byMaterial) {
        ErpBatchScope scope = new ErpBatchScope();
        scope.setMode(MODE_QUERIED);
        scope.setByMaterial(byMaterial == null ? Map.of() : byMaterial);
        return scope;
    }

    public boolean isQueried() {
        return MODE_QUERIED.equals(mode);
    }

    /**
     * 该物料的 ERP 真桶清单；空列表表示「这个物料在 ERP 不按批管理」。
     *
     * <p>未查询时返回 {@code null}（与「查了但没有桶」严格区分）——两种情况的处理不同：
     * 前者放行且不带批号，后者放行但也不带批号（由 ERP 走 DEFAULT 桶 FIFO），
     * 但拦截判据只在前者成立时才可能被跳过。
     */
    public List<ErpBatchBucket> bucketsOf(Long materialId) {
        if (!isQueried() || materialId == null) {
            return null;
        }
        List<ErpBatchBucket> buckets = byMaterial.get(materialId);
        return buckets == null ? Collections.emptyList() : buckets;
    }

    /** 该物料 ERP 真桶的可用量合计（每个桶取 ERP 返回的可用量，不取本地快照） */
    public BigDecimal availableOf(Long materialId) {
        List<ErpBatchBucket> buckets = bucketsOf(materialId);
        if (buckets == null || buckets.isEmpty()) {
            return BigDecimal.ZERO;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (ErpBatchBucket bucket : buckets) {
            if (bucket != null && bucket.getQuantity() != null) {
                sum = sum.add(bucket.getQuantity());
            }
        }
        return sum;
    }

    /** 该物料是否「ERP 不按批管理」（查过、零个真桶） */
    public boolean noBucketOf(Long materialId) {
        List<ErpBatchBucket> buckets = bucketsOf(materialId);
        return buckets != null && buckets.isEmpty();
    }

    /** 某个批号是否是 ERP 真桶（用于判定本地行能否参与分配） */
    public boolean containsBatchNo(Long materialId, String batchNo) {
        List<ErpBatchBucket> buckets = bucketsOf(materialId);
        if (buckets == null || batchNo == null) {
            return false;
        }
        for (ErpBatchBucket bucket : buckets) {
            if (bucket != null && batchNo.equals(bucket.getBatchNo())) {
                return true;
            }
        }
        return false;
    }

    /** 供运维/日志展示的一行摘要 */
    public String describe() {
        if (!isQueried()) {
            return "ERP 批次未校验" + (reason == null ? "" : "：" + reason);
        }
        List<String> parts = new ArrayList<>();
        byMaterial.forEach((materialId, buckets) -> parts.add(materialId + "=" + (buckets == null ? 0 : buckets.size()) + "桶"));
        return "ERP 批次已校验（" + String.join("，", parts) + "）";
    }

    /** 一个 ERP 真桶 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ErpBatchBucket {

        private String batchNo;

        /** ERP 返回的可用量（与出库校验同口径，不扣锁定量） */
        private BigDecimal quantity;

        private java.time.LocalDate expiryDate;
    }
}
