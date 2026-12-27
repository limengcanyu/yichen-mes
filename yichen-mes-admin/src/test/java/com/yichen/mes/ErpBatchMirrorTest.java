package com.yichen.mes;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.trace.ErpBatchSnapshot;
import com.yichen.mes.execution.trace.ErpBatchSource;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.trace.dto.BatchCandidate;
import com.yichen.mes.trace.dto.BatchCandidateView;
import com.yichen.mes.trace.dto.ConsumeRequest;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.service.BatchService;
import com.yichen.mes.trace.service.ErpBatchMirrorService;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M112 ERP 批次按需镜像。口径见 docs/erp-batch-mirror-design.md。
 *
 * <p>要锁死的四件事：
 * <ol>
 *   <li>镜像只覆写 {@code remaining_qty}，<b>永不覆写 {@code qty}</b>（累计入库量是事实）；</li>
 *   <li>手工批次与 ERP 批号同名时<b>不改行</b>，只标 {@code conflict}（自动认领会篡改谱系语义）；</li>
 *   <li>ERP 不可达<b>不抛异常</b>，返回本地存量 + {@code stale}（查询类查不到就放行留痕）；</li>
 *   <li>ERP 镜像批次的余量<b>不参与充足性拦截</b>，手工批次照旧拦（不变量没有放宽到全部批次）。</li>
 * </ol>
 *
 * <p>桩用 {@code @TestConfiguration + @Order(HIGHEST_PRECEDENCE)}：镜像服务用
 * {@code orderedStream().findFirst()} 择一实现（多实现时 {@code getIfAvailable()} 会抛
 * {@code NoUniqueBeanDefinitionException}，AGENTS 坑 53），@Order 保证桩排在真实适配器之前。
 */
@Import(ErpBatchMirrorTest.Stub.class)
class ErpBatchMirrorTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_A = 9_700_001L;
    private static final Long MATERIAL_B = 9_700_002L;
    private static final Long WAREHOUSE = 1L;

    @Autowired
    private ErpBatchMirrorService mirrorService;

    @Autowired
    private BatchService batchService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        Stub.reset();
        jdbc.update("DELETE FROM tr_genealogy_edge");
        jdbc.update("DELETE FROM tr_batch WHERE material_id IN (?,?)", MATERIAL_A, MATERIAL_B);
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM tr_genealogy_edge");
        jdbc.update("DELETE FROM tr_batch WHERE material_id IN (?,?)", MATERIAL_A, MATERIAL_B);
        TenantContext.clear();
    }

    @Test
    @DisplayName("首次同步把 ERP 批次建成本地镜像行：source=ERP、余量=ERP 可用量、留痕仓库与同步时刻")
    void mirrorsErpBatchIntoTrBatch() {
        Stub.batches = List.of(snapshot("C-20261226-0001", "14"));

        BatchCandidateView view = mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        assertEquals(1, view.getCandidates().size());
        BatchCandidate candidate = view.getCandidates().get(0);
        assertEquals("C-20261226-0001", candidate.getBatchNo());
        assertEquals(Batch.SOURCE_ERP, candidate.getSource());
        assertEquals(0, new BigDecimal("14").compareTo(candidate.getRemainingQty()));
        assertFalse(view.isStale(), "本次连上了 ERP，不该标 stale");
        assertNotNull(view.getSyncedTime());

        Batch saved = batchService.getById(candidate.getBatchId());
        assertEquals(Batch.SOURCE_ERP, saved.getSource());
        assertEquals(WAREHOUSE, saved.getWarehouseId());
        assertNotNull(saved.getErpSyncedTime());
        assertEquals("INCOMING", saved.getBatchType());
    }

    @Test
    @DisplayName("二次同步只刷余量，绝不覆写累计入库量 qty")
    void resyncUpdatesRemainingQtyNotQty() {
        Stub.batches = List.of(snapshot("B-RESYNC", "14"));
        mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);
        Batch first = onlyBatch(MATERIAL_A, "B-RESYNC");
        assertEquals(0, new BigDecimal("14").compareTo(first.getQty()));

        // ERP 侧被别处出库，可用量降到 5
        Stub.batches = List.of(snapshot("B-RESYNC", "5"));
        mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        Batch second = onlyBatch(MATERIAL_A, "B-RESYNC");
        assertEquals(0, new BigDecimal("5").compareTo(second.getRemainingQty()), "余量以 ERP 为准");
        assertEquals(0, new BigDecimal("14").compareTo(second.getQty()),
                "qty 是累计入库事实，每轮同步都覆写等于把历史抹掉");
    }

    @Test
    @DisplayName("ERP 档案 FROZEN → 本地 LOCKED")
    void frozenBatchMapsToLocked() {
        Stub.batches = List.of(snapshot("B-FROZEN", "3", LocalDate.of(2027, 6, 1), "FROZEN"));

        mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        assertEquals("LOCKED", onlyBatch(MATERIAL_A, "B-FROZEN").getStatus());
    }

    @Test
    @DisplayName("ERP 档案 EXPIRED → 本地 EXPIRED")
    void expiredBatchMapsToExpired() {
        Stub.batches = List.of(snapshot("B-EXPIRED", "3", LocalDate.of(2026, 1, 1), "EXPIRED"));

        mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        assertEquals("EXPIRED", onlyBatch(MATERIAL_A, "B-EXPIRED").getStatus());
    }

    @Test
    @DisplayName("手工批次与 ERP 批号同名：一行不改，只标 conflict")
    void manualBatchWithSameNoNotOverwritten() {
        Batch manual = manualBatch(MATERIAL_A, "B-CLASH", "99");
        manual.setRemark("手工建的批次，谱系已挂上");
        batchService.updateById(manual);
        Stub.batches = List.of(snapshot("B-CLASH", "7"));

        BatchCandidateView view = mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        Batch still = batchService.getById(manual.getId());
        assertEquals(Batch.SOURCE_MANUAL, still.getSource(), "自动认领会把既有谱系的语义改掉");
        assertEquals(0, new BigDecimal("99").compareTo(still.getRemainingQty()), "手工批次余量不能被 ERP 覆写");
        assertEquals("手工建的批次，谱系已挂上", still.getRemark());
        assertTrue(view.getCandidates().stream().anyMatch(BatchCandidate::isConflict),
                "必须让页面提示「与 ERP 批号同名」，由人决定是不是同一批");
        assertEquals(1, batchService.count(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, MATERIAL_A).eq(Batch::getBatchNo, "B-CLASH")),
                "不能因为同名就多建一行（唯一键是 material_id + batch_no）");
    }

    @Test
    @DisplayName("ERP 不可达：返回本地存量并标 stale，绝不抛异常")
    void erpUnavailableReturnsStaleCandidates() {
        Stub.batches = List.of(snapshot("B-CACHED", "6"));
        mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        Stub.failWith = "ERP 连接超时：Read timed out";

        BatchCandidateView view = mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        assertTrue(view.isStale(), "连不上要标 stale，让页面提示数字可能过期");
        assertNotNull(view.getSyncError());
        assertTrue(view.getSyncError().contains("超时"));
        assertEquals(1, view.getCandidates().size(), "本地存量要照常返回，不能因 ERP 抖动让车间开不了单");
        assertEquals("B-CACHED", view.getCandidates().get(0).getBatchNo());
        assertTrue(view.getCandidates().get(0).isStale(), "行级也要标 stale，让页面把数字标灰");
        assertNotNull(view.getSyncedTime(), "stale 时要给出上次成功同步的时刻");
    }

    @Test
    @DisplayName("ERP 不可达时手工批次照常可选：ERP 抖动不该让车间连手工料都领不了")
    void erpUnavailableStillReturnsManualBatches() {
        manualBatch(MATERIAL_A, "M-HAND-1", "8");
        Stub.failWith = "ERP 连接超时：Read timed out";

        BatchCandidateView view = mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        assertTrue(view.isStale());
        assertEquals(1, view.getCandidates().size(), "手工批次不依赖 ERP，必须留在候选里");
        BatchCandidate only = view.getCandidates().get(0);
        assertEquals("M-HAND-1", only.getBatchNo());
        assertEquals(Batch.SOURCE_MANUAL, only.getSource());
        assertFalse(only.isStale(), "手工批次的数字是本地实时值，不该跟着 ERP 一起标过期");
    }

    @Test
    @DisplayName("同名冲突在候选清单里只出现一行（不能一处 conflict 一处不 conflict）")
    void sameNoManualAppearsOnceInCandidates() {
        manualBatch(MATERIAL_A, "B-DUP", "99");
        Stub.batches = List.of(snapshot("B-DUP", "19"));

        BatchCandidateView view = mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        assertEquals(1, view.getCandidates().size(), "同一个 batchId 出现两行会让页面像看到两个批次");
        assertTrue(view.getCandidates().get(0).isConflict());
        assertEquals(Batch.SOURCE_MANUAL, view.getCandidates().get(0).getSource());
    }

    @Test
    @DisplayName("认领：手工批次升为 ERP 行，余量按 ERP 刷新，qty 与谱系不动")
    void adoptPromotesManualBatch() {
        Batch manual = manualBatch(MATERIAL_A, "B-ADOPT", "99");
        Stub.batches = List.of(snapshot("B-ADOPT", "19"));

        BatchCandidate adopted = mirrorService.adopt(manual.getId());

        assertEquals(Batch.SOURCE_ERP, adopted.getSource());
        assertEquals(0, new BigDecimal("19").compareTo(adopted.getRemainingQty()), "认领后可用量按 ERP 真值刷新");
        Batch row = batchService.getById(manual.getId());
        assertEquals(Batch.SOURCE_ERP, row.getSource());
        assertEquals(0, new BigDecimal("99").compareTo(row.getQty()), "qty 是累计入库事实，认领也不许改");
        assertNotNull(row.getErpSyncedTime());
        assertEquals(1, batchService.count(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, MATERIAL_A).eq(Batch::getBatchNo, "B-ADOPT")), "认领不能多建行");
    }

    @Test
    @DisplayName("认领必须先向 ERP 核实：ERP 查不到该批号就拒绝，不许人把任意手工批标成 ERP")
    void adoptRejectsUnknownBatchNo() {
        Batch manual = manualBatch(MATERIAL_A, "B-FAKE", "5");
        Stub.batches = List.of(snapshot("B-REAL", "5"));

        BusinessException ex = assertThrows(BusinessException.class, () -> mirrorService.adopt(manual.getId()));

        assertEquals(30016, ex.getCode(), "ERP 无此批号 = 批次不存在");
        assertEquals(Batch.SOURCE_MANUAL, batchService.getById(manual.getId()).getSource(), "拒绝的认领不能改数据");
    }

    @Test
    @DisplayName("认领时 ERP 不可达：报错不改数据（写操作不能像查询那样放行）")
    void adoptFailsWhenErpUnavailable() {
        Batch manual = manualBatch(MATERIAL_A, "B-OFFLINE", "5");
        Stub.failWith = "ERP 连接超时：Read timed out";

        assertThrows(BusinessException.class, () -> mirrorService.adopt(manual.getId()));
        assertEquals(Batch.SOURCE_MANUAL, batchService.getById(manual.getId()).getSource());
    }

    @Test
    @DisplayName("ERP 返回空：noBatchManaged=true，且本地不凭空建 DEFAULT 行")
    void erpEmptyReturnsNoBatchManaged() {
        Stub.batches = List.of();

        BatchCandidateView view = mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        assertTrue(view.isNoBatchManaged(), "空清单要明确表达「该物料不按批次管理」，页面据此提示直接发料");
        assertTrue(view.getCandidates().isEmpty());
        assertEquals(0, batchService.count(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, MATERIAL_A)), "ERP 没给任何真实批次桶，本地不该建行（尤其不能建 DEFAULT）");
    }

    @Test
    @DisplayName("ERP 镜像批次余量不足不拦：谱系照写、余量可为负（拦截交给 ERP）")
    void consumeErpBatchSkipsQtyGuard() {
        Stub.batches = List.of(snapshot("B-SHORT", "5"));
        mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);
        Batch mirrored = onlyBatch(MATERIAL_A, "B-SHORT");

        ConsumeRequest request = new ConsumeRequest();
        request.setBatchId(mirrored.getId());
        request.setQty(new BigDecimal("8"));
        batchService.consume(request);

        Batch after = batchService.getById(mirrored.getId());
        assertEquals(0, new BigDecimal("-3").compareTo(after.getRemainingQty()),
                "镜像量是快照，这里只做展示性递减；真实够不够由 ERP 出库校验说了算");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tr_genealogy_edge WHERE input_batch_id = ?",
                Integer.class, mirrored.getId()), "谱系边必须照写");
    }

    @Test
    @DisplayName("手工批次余量不足仍然拦（不变量没有放宽到全部批次）")
    void consumeManualBatchStillGuards() {
        Batch manual = manualBatch(MATERIAL_A, "B-MANUAL-SHORT", "5");

        ConsumeRequest request = new ConsumeRequest();
        request.setBatchId(manual.getId());
        request.setQty(new BigDecimal("8"));

        BusinessException e = assertThrows(BusinessException.class, () -> batchService.consume(request));
        assertTrue(e.getMessage().contains("不足"), "手工批次是本地真账，必须继续拦，实际=" + e.getMessage());
        assertEquals(0, new BigDecimal("5").compareTo(batchService.getById(manual.getId()).getRemainingQty()),
                "被拦下时数量不能动");
    }

    @Test
    @DisplayName("同一批号可属于不同物料（唯一键从全局改成物料内唯一）")
    void sameBatchNoDifferentMaterialsCoexist() {
        Stub.batches = List.of(snapshot("SHARED-01", "4"));
        mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        ErpBatchSnapshot b = snapshot("SHARED-01", "9");
        b.setMaterialId(MATERIAL_B);
        Stub.batches = List.of(b);
        mirrorService.listForIssue(MATERIAL_B, WAREHOUSE);

        assertEquals(1, batchService.count(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, MATERIAL_A).eq(Batch::getBatchNo, "SHARED-01")));
        assertEquals(1, batchService.count(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, MATERIAL_B).eq(Batch::getBatchNo, "SHARED-01")));
    }

    @Test
    @DisplayName("连续两次同步不产生重复行（幂等）")
    void mirrorIsIdempotent() {
        Stub.batches = List.of(snapshot("B-IDEM-1", "4"), snapshot("B-IDEM-2", "6"));

        mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);
        mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        assertEquals(2, batchService.count(Wrappers.<Batch>lambdaQuery().eq(Batch::getMaterialId, MATERIAL_A)),
                "两次同步只应有两行");
    }

    @Test
    @DisplayName("本地手工批次同时出现在候选里，ERP 行在前、手工行在后")
    void mergesManualCandidatesAfterErp() {
        manualBatch(MATERIAL_A, "Z-MANUAL", "2");
        Stub.batches = List.of(snapshot("A-ERP", "1"));

        BatchCandidateView view = mirrorService.listForIssue(MATERIAL_A, WAREHOUSE);

        assertEquals(2, view.getCandidates().size(), "手工批次不能被 ERP 结果挤掉——它们仍可发料（走 M111 兜底）");
        assertEquals("A-ERP", view.getCandidates().get(0).getBatchNo(), "ERP 行按 ERP 的 FEFO 顺序在前");
        assertEquals("Z-MANUAL", view.getCandidates().get(1).getBatchNo());
        assertEquals(Batch.SOURCE_MANUAL, view.getCandidates().get(1).getSource());
    }

    // ---------------- 夹具 ----------------

    private Batch onlyBatch(Long materialId, String batchNo) {
        List<Batch> rows = batchService.list(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getMaterialId, materialId).eq(Batch::getBatchNo, batchNo));
        assertEquals(1, rows.size(), "期望恰好一行：" + batchNo);
        return rows.get(0);
    }

    private Batch manualBatch(Long materialId, String batchNo, String qty) {
        Batch batch = new Batch();
        batch.setBatchNo(batchNo);
        batch.setMaterialId(materialId);
        batch.setMaterialCode("MAT-MIRROR");
        batch.setBatchType("INCOMING");
        batch.setQty(new BigDecimal(qty));
        batch.setRemainingQty(new BigDecimal(qty));
        batch.setStatus("AVAILABLE");
        batch.setSource(Batch.SOURCE_MANUAL);
        batchService.save(batch);
        return batch;
    }

    private static ErpBatchSnapshot snapshot(String batchNo, String qty) {
        return snapshot(batchNo, qty, null, null);
    }

    private static ErpBatchSnapshot snapshot(String batchNo, String qty, LocalDate expiry, String status) {
        ErpBatchSnapshot snapshot = new ErpBatchSnapshot();
        snapshot.setMaterialId(MATERIAL_A);
        snapshot.setMaterialCode("MAT-MIRROR");
        snapshot.setWarehouseId(WAREHOUSE);
        snapshot.setBatchNo(batchNo);
        snapshot.setQuantity(new BigDecimal(qty));
        snapshot.setLockedQty(BigDecimal.ZERO);
        snapshot.setCostPrice(new BigDecimal("10"));
        snapshot.setExpiryDate(expiry);
        snapshot.setBatchStatus(status);
        snapshot.setSourceType("PURCHASE");
        snapshot.setSourceDocNo("PR202612010001");
        return snapshot;
    }

    @TestConfiguration
    static class Stub {

        /** 下一次 fetch 返回什么；空列表 = 该物料不按批次管理 */
        static volatile List<ErpBatchSnapshot> batches = new ArrayList<>();

        /** 非空表示抛异常（模拟 ERP 不可达） */
        static volatile String failWith;

        static void reset() {
            batches = new ArrayList<>();
            failWith = null;
        }

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        ErpBatchSource stubErpBatchSource() {
            return (materialId, warehouseId) -> {
                if (failWith != null) {
                    throw new IllegalStateException(failWith);
                }
                return batches.stream()
                        .map(snapshot -> {
                            ErpBatchSnapshot copy = new ErpBatchSnapshot();
                            copy.setMaterialId(materialId);
                            copy.setMaterialCode(snapshot.getMaterialCode());
                            copy.setWarehouseId(warehouseId);
                            copy.setBatchNo(snapshot.getBatchNo());
                            copy.setQuantity(snapshot.getQuantity());
                            copy.setLockedQty(snapshot.getLockedQty());
                            copy.setCostPrice(snapshot.getCostPrice());
                            copy.setExpiryDate(snapshot.getExpiryDate());
                            copy.setBatchStatus(snapshot.getBatchStatus());
                            copy.setSourceType(snapshot.getSourceType());
                            copy.setSourceDocNo(snapshot.getSourceDocNo());
                            return copy;
                        })
                        .toList();
            };
        }
    }
}
