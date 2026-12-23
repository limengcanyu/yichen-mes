package com.yichen.mes;

import com.yichen.mes.base.dto.SpareIssueOutcome;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.entity.MaintTask;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.entity.SpareIssue;
import com.yichen.mes.base.entity.SpareIssueLine;
import com.yichen.mes.base.mapper.SpareIssueLineMapper;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.base.service.MaintTaskService;
import com.yichen.mes.base.service.MaterialService;
import com.yichen.mes.base.service.SpareIssueService;
import com.yichen.mes.base.service.impl.SpareIssueServiceImpl;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M40 设备备件领用（集成，真实 PostgreSQL 18）：快照 / 校验 / 整单替换 / 部分成功 / 幂等键 / 成本派生。
 *
 * <p>最能说明设计的两条：{@code partialFailureKeepsDraftAndMarksSuccess}（出库是逐行外部副作用，
 * 部分成功是正常结局，成功行必须落库）与 {@code retryOnlyCallsUnissuedLines}（重试不能重复出库，
 * 靠行级 issued 标记 + ERP 幂等键双层保险）。
 */
class SpareIssueTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;

    /** 记录型假端口：不用 Mockito（本机 Java 25 上 inline mock 会把上下文弄挂，AGENTS 坑 26） */
    static class FakeSpareStock implements com.yichen.mes.base.service.SpareStockPort {

        final List<SpareStockRequest> calls = new ArrayList<>();
        final List<String> keys = new ArrayList<>();
        /** 这些 materialId 一律失败，模拟「库存不足」 */
        final List<Long> failing = new ArrayList<>();
        BigDecimal unitCost = new BigDecimal("12.5000");
        boolean alwaysFail = false;
        final AtomicInteger seq = new AtomicInteger();

        @Override
        public SpareStockResult issue(SpareStockRequest request) {
            calls.add(request);
            keys.add(request.idempotencyKey());
            if (alwaysFail || failing.contains(request.materialId())) {
                throw new BusinessException(com.yichen.mes.common.ErrorCode.PARAM_ERROR, "库存不足（可用 0）");
            }
            int n = seq.incrementAndGet();
            return new SpareStockResult("OUT-" + n, unitCost, unitCost.multiply(request.quantity()), false);
        }
    }

    @TestConfiguration
    static class FakePortConfig {
        @Bean
        @Primary
        FakeSpareStock fakeSpareStock() {
            return new FakeSpareStock();
        }
    }

    @Autowired
    private SpareIssueService issueService;
    @Autowired
    private SpareIssueLineMapper lineMapper;
    @Autowired
    private EquipmentService equipmentService;
    @Autowired
    private MaintTaskService taskService;
    @Autowired
    private MaterialService materialService;
    @Autowired
    private FakeSpareStock stock;

    private long seq = 0;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        stock.calls.clear();
        stock.keys.clear();
        stock.failing.clear();
        stock.alwaysFail = false;
        stock.unitCost = new BigDecimal("12.5000");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------- 造数 ----------------

    private Equipment newEquipment(String code) {
        Equipment e = new Equipment();
        e.setDocNo(code);
        e.setCode(code);
        e.setName(code + " 备件测试");
        e.setStatus("RUNNING");
        return equipmentService.createEquipment(e);
    }

    private Material newMaterial(String code, String unit) {
        Material m = new Material();
        m.setErpMaterialId(9_000_000L + (++seq));
        m.setCode(code);
        m.setName(code + " 轴承");
        m.setUnit(unit);
        m.setCategory("SPARE");
        materialService.save(m);
        return m;
    }

    private MaintTask newTask(Equipment eq) {
        MaintTask t = new MaintTask();
        t.setDocNo("MT-TEST-" + (++seq));
        t.setEquipmentId(eq.getId());
        t.setPlanId(null);
        t.setPlanName("临时维修");
        t.setTitle("换轴承");
        t.setTaskType("CORRECTIVE");
        t.setStatus("OPEN");
        t.setDueDate(LocalDate.now());
        t.setPlanDate(LocalDate.now());
        taskService.save(t);
        return t;
    }

    private SpareIssue draft(Equipment eq, MaintTask task, SpareIssueLine... lines) {
        SpareIssue issue = new SpareIssue();
        issue.setEquipmentId(eq.getId());
        issue.setMaintTaskId(task == null ? null : task.getId());
        issue.setRemark("测试");
        issue.setLines(new ArrayList<>(List.of(lines)));
        return issueService.create(issue);
    }

    private SpareIssueLine line(Material m, String qty) {
        SpareIssueLine l = new SpareIssueLine();
        l.setMaterialId(m.getErpMaterialId());
        l.setQuantity(new BigDecimal(qty));
        return l;
    }

    // ---------------- 用例 ----------------

    @Test
    @DisplayName("建单：物料编码/名称/单位快照进行，单号 SP 开头，状态 DRAFT")
    void createSnapshotsMaterialAndLines() {
        Equipment eq = newEquipment("EQ-SP1");
        Material m = newMaterial("SP-BRG-01", "件");

        SpareIssue issue = draft(eq, null, line(m, "2"));

        assertTrue(issue.getDocNo().startsWith("SP"), "单号前缀应为 SP：" + issue.getDocNo());
        assertEquals("DRAFT", issue.getStatus());
        assertEquals(1, issue.getLineCount());
        SpareIssueLine saved = issue.getLines().get(0);
        assertEquals(1, saved.getLineNo());
        assertEquals("SP-BRG-01", saved.getMaterialCode());
        assertEquals("SP-BRG-01 轴承", saved.getMaterialName());
        assertEquals("件", saved.getUnit());
        assertFalse(Boolean.TRUE.equals(saved.getIssued()));
        assertNull(saved.getCostAmount());
        // 列表与详情两个出口都要有设备编码（坑 58）
        assertEquals("EQ-SP1", issue.getEquipmentCode());
        assertEquals("EQ-SP1", issueService.page(1, 10, null, null, null).getRecords().get(0).getEquipmentCode());
    }

    @Test
    @DisplayName("空行或数量 <= 0 一律 10001")
    void rejectEmptyOrNonPositiveLines() {
        Equipment eq = newEquipment("EQ-SP2");
        Material m = newMaterial("SP-BRG-02", "件");

        SpareIssue noLines = new SpareIssue();
        noLines.setEquipmentId(eq.getId());
        noLines.setLines(List.of());
        assertEquals(10001, assertThrows(BusinessException.class, () -> issueService.create(noLines)).getCode());

        SpareIssue zero = new SpareIssue();
        zero.setEquipmentId(eq.getId());
        zero.setLines(List.of(line(m, "0")));
        assertEquals(10001, assertThrows(BusinessException.class, () -> issueService.create(zero)).getCode());
    }

    @Test
    @DisplayName("物料不在 md_material 缓存：10001 且点名行号")
    void rejectMaterialNotCached() {
        Equipment eq = newEquipment("EQ-SP3");
        SpareIssueLine ghost = new SpareIssueLine();
        ghost.setMaterialId(888_888_888L);
        ghost.setQuantity(new BigDecimal("1"));
        SpareIssue issue = new SpareIssue();
        issue.setEquipmentId(eq.getId());
        issue.setLines(List.of(ghost));

        BusinessException e = assertThrows(BusinessException.class, () -> issueService.create(issue));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("第 1 行"), e.getMessage());
    }

    @Test
    @DisplayName("任务必须属于同一台设备，且 CANCELED 的任务不收")
    void rejectTaskOfOtherEquipment() {
        Equipment a = newEquipment("EQ-SP4A");
        Equipment b = newEquipment("EQ-SP4B");
        Material m = newMaterial("SP-BRG-04", "件");
        MaintTask taskOfA = newTask(a);

        SpareIssue cross = new SpareIssue();
        cross.setEquipmentId(b.getId());
        cross.setMaintTaskId(taskOfA.getId());
        cross.setLines(List.of(line(m, "1")));
        BusinessException e = assertThrows(BusinessException.class, () -> issueService.create(cross));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("另一台设备"), e.getMessage());

        taskOfA.setStatus("CANCELED");
        taskService.updateById(taskOfA);
        SpareIssue canceled = new SpareIssue();
        canceled.setEquipmentId(a.getId());
        canceled.setMaintTaskId(taskOfA.getId());
        canceled.setLines(List.of(line(m, "1")));
        BusinessException e2 = assertThrows(BusinessException.class, () -> issueService.create(canceled));
        assertEquals(10001, e2.getCode());
        assertTrue(e2.getMessage().contains("已取消"), e2.getMessage());
    }

    @Test
    @DisplayName("改单整单替换明细：旧行逻辑删除、行号重排、金额清零")
    void updateReplacesLines() {
        Equipment eq = newEquipment("EQ-SP5");
        Material m1 = newMaterial("SP-BRG-05A", "件");
        Material m2 = newMaterial("SP-BRG-05B", "套");
        SpareIssue issue = draft(eq, null, line(m1, "1"));

        SpareIssue edit = new SpareIssue();
        edit.setEquipmentId(eq.getId());
        edit.setRemark(null); // 清空备注也要能生效（坑 16/61）
        edit.setLines(List.of(line(m2, "3"), line(m1, "4")));
        issueService.update(issue.getId(), edit);

        SpareIssue after = issueService.detail(issue.getId());
        assertEquals(2, after.getLines().size());
        assertEquals("SP-BRG-05B", after.getLines().get(0).getMaterialCode());
        assertEquals(1, after.getLines().get(0).getLineNo());
        assertEquals(2, after.getLines().get(1).getLineNo());
        assertEquals(0, new BigDecimal("3").compareTo(after.getLines().get(0).getQuantity()));
        assertNull(after.getRemark(), "备注应被清空");
        // 旧行逻辑删掉，但仍能查到（deleted=true），说明不是物理删
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM base_spare_issue_line WHERE issue_id = ? AND deleted = TRUE",
                Integer.class, issue.getId()));
    }

    @Test
    @DisplayName("出库：逐行调端口，回写行金额与单头 ISSUED，合计 = ΣERP 返回值")
    void issueWritesBackCostAndStatus() {
        Equipment eq = newEquipment("EQ-SP6");
        Material m1 = newMaterial("SP-BRG-06A", "件");
        Material m2 = newMaterial("SP-BRG-06B", "件");
        SpareIssue issue = draft(eq, null, line(m1, "2"), line(m2, "3"));

        SpareIssueOutcome outcome = issueService.issue(issue.getId());

        assertTrue(outcome.allIssued());
        assertEquals(2, outcome.issuedLines());
        assertEquals(0, outcome.failedLines());
        SpareIssue after = issueService.detail(issue.getId());
        assertEquals("ISSUED", after.getStatus());
        assertNotNull(after.getIssuedAt());
        // 12.5*2 + 12.5*3 = 62.5
        assertEquals(0, new BigDecimal("62.5000").compareTo(after.getTotalAmount()));
        assertTrue(after.getLines().stream().allMatch(l -> Boolean.TRUE.equals(l.getIssued())));
        assertTrue(after.getLines().stream().allMatch(l -> l.getErpBizNo() != null));
        assertEquals(2, stock.calls.size());
    }

    @Test
    @DisplayName("幂等键按行拼：SP:单号:行号")
    void issueUsesPerLineIdempotencyKey() {
        Equipment eq = newEquipment("EQ-SP7");
        Material m = newMaterial("SP-BRG-07", "件");
        SpareIssue issue = draft(eq, null, line(m, "1"), line(m, "2"));

        issueService.issue(issue.getId());

        assertEquals(List.of("SP:" + issue.getDocNo() + ":1", "SP:" + issue.getDocNo() + ":2"), stock.keys);
    }

    @Test
    @DisplayName("部分成功是正常结局：成功行落库、失败行留白，单头仍 DRAFT，消息点名行与物料")
    void partialFailureKeepsDraftAndMarksSuccess() {
        Equipment eq = newEquipment("EQ-SP8");
        Material ok = newMaterial("SP-BRG-08A", "件");
        Material bad = newMaterial("SP-BRG-08B", "件");
        stock.failing.add(bad.getErpMaterialId());
        SpareIssue issue = draft(eq, null, line(ok, "2"), line(bad, "1"));

        SpareIssueOutcome outcome = issueService.issue(issue.getId());

        assertEquals(1, outcome.issuedLines());
        assertEquals(1, outcome.failedLines());
        assertFalse(outcome.allIssued());
        assertTrue(outcome.failures().get(0).contains("第 2 行"), outcome.failures().get(0));
        assertTrue(outcome.failures().get(0).contains("SP-BRG-08B"), outcome.failures().get(0));
        SpareIssue after = issueService.detail(issue.getId());
        assertEquals("DRAFT", after.getStatus(), "部分成功时单头不转 ISSUED");
        assertTrue(Boolean.TRUE.equals(after.getLines().get(0).getIssued()));
        assertFalse(Boolean.TRUE.equals(after.getLines().get(1).getIssued()));
        assertNull(after.getTotalAmount(), "未全部出库不写合计");
        // 列表页「已出库 N/M」用派生列 issuedCount（列表不返回明细，前端数不出来）
        SpareIssue listed = issueService.page(1, 10, null, null, null).getRecords().stream()
                .filter(x -> x.getId().equals(issue.getId())).findFirst().orElseThrow();
        assertEquals(1, listed.getIssuedCount());
        assertEquals(2, listed.getLineCount());
    }

    @Test
    @DisplayName("重试只对未出库行发请求：已出库行不重复调 ERP")
    void retryOnlyCallsUnissuedLines() {
        Equipment eq = newEquipment("EQ-SP9");
        Material ok = newMaterial("SP-BRG-09A", "件");
        Material bad = newMaterial("SP-BRG-09B", "件");
        stock.failing.add(bad.getErpMaterialId());
        SpareIssue issue = draft(eq, null, line(ok, "1"), line(bad, "1"));
        assertEquals(1, issueService.issue(issue.getId()).issuedLines());
        assertEquals(2, stock.calls.size());

        stock.failing.clear();
        stock.calls.clear();
        stock.keys.clear();
        SpareIssueOutcome second = issueService.issue(issue.getId());

        assertTrue(second.allIssued());
        assertEquals(1, stock.calls.size(), "重试只该发第 2 行");
        assertEquals("SP:" + issue.getDocNo() + ":2", stock.keys.get(0));
        assertEquals("ISSUED", issueService.detail(issue.getId()).getStatus());
    }

    @Test
    @DisplayName("删除：没有行出库可删（含行），已出库行存在则 30003")
    void deleteOnlyWhenNothingIssued() {
        Equipment eq = newEquipment("EQ-SP10");
        Material m = newMaterial("SP-BRG-10", "件");

        SpareIssue plain = draft(eq, null, line(m, "1"));
        issueService.delete(plain.getId());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM base_spare_issue WHERE id = ? AND deleted = FALSE",
                Integer.class, plain.getId()));

        Material bad = newMaterial("SP-BRG-10B", "件");
        stock.failing.add(bad.getErpMaterialId());
        SpareIssue partial = draft(eq, null, line(m, "1"), line(bad, "1"));
        issueService.issue(partial.getId());
        BusinessException e = assertThrows(BusinessException.class, () -> issueService.delete(partial.getId()));
        assertEquals(30003, e.getCode());
        assertTrue(e.getMessage().contains("1 行"), e.getMessage());
    }

    @Test
    @DisplayName("全部出库后不可改不可删，也不能重复出库")
    void issuedIssueIsImmutable() {
        Equipment eq = newEquipment("EQ-SP11");
        Material m = newMaterial("SP-BRG-11", "件");
        SpareIssue issue = draft(eq, null, line(m, "1"));
        issueService.issue(issue.getId());

        SpareIssue edit = new SpareIssue();
        edit.setEquipmentId(eq.getId());
        edit.setLines(List.of(line(m, "5")));
        assertEquals(30003, assertThrows(BusinessException.class, () -> issueService.update(issue.getId(), edit)).getCode());
        assertEquals(30003, assertThrows(BusinessException.class, () -> issueService.delete(issue.getId())).getCode());
        assertEquals(30003, assertThrows(BusinessException.class, () -> issueService.issue(issue.getId())).getCode());
        // 库存不能再动：只有第一次那 1 次调用
        assertEquals(1, stock.calls.size());
    }

    @Test
    @DisplayName("任务备件成本只汇总已出库行，草稿单不计入；page 与 detail 都要有")
    void maintTaskSpareCostAggregatesIssuedOnly() {
        Equipment eq = newEquipment("EQ-SP12");
        Material m = newMaterial("SP-BRG-12", "件");
        MaintTask task = newTask(eq);

        draft(eq, task, line(m, "10")); // 10*12.5 = 125，但没出库
        SpareIssue issued = draft(eq, task, line(m, "2")); // 25
        issueService.issue(issued.getId());

        MaintTask detail = taskService.detail(task.getId());
        assertEquals(0, new BigDecimal("25").compareTo(detail.getSpareCost()));
        assertEquals("EQ-SP12", detail.getEquipmentCode(), "详情也要回填设备编码");

        MaintTask fromPage = taskService.page(1, 50, null, eq.getId(), null).getRecords().get(0);
        assertEquals(0, new BigDecimal("25").compareTo(fromPage.getSpareCost()));
    }

    @Test
    @DisplayName("没有备件出库实现时明确失败：报 10005 并提示未接入 ERP，绝不静默成功")
    void missingPortFailsLoudly() {
        Equipment eq = newEquipment("EQ-SP13");
        Material m = newMaterial("SP-BRG-13", "件");
        SpareIssue issue = draft(eq, null, line(m, "1"));

        // 空 BeanFactory 就是「没接入 ERP」的真实现场：getIfAvailable() 返回 null
        var emptyFactory = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        SpareIssueServiceImpl noPort = new SpareIssueServiceImpl(equipmentService, taskService, materialService,
                lineMapper, emptyFactory.getBeanProvider(com.yichen.mes.base.service.SpareStockPort.class));
        // 手工 new 出来的 ServiceImpl 拿不到 Spring 注入的 baseMapper，补上（只测「没有端口」这一条分支）
        org.springframework.test.util.ReflectionTestUtils.setField(noPort, "baseMapper",
                issueService.getBaseMapper());

        BusinessException e = assertThrows(BusinessException.class, () -> noPort.issue(issue.getId()));
        assertEquals(10005, e.getCode());
        assertTrue(e.getMessage().contains("ERP"), e.getMessage());
        assertEquals("DRAFT", issueService.detail(issue.getId()).getStatus(), "失败不该改动单据");
    }

    @Test
    @DisplayName("ERP 不可用（retryable）时行失败但单据保留，可再次重试")
    void erpOutageRetryable() {
        Equipment eq = newEquipment("EQ-SP14");
        Material m = newMaterial("SP-BRG-14", "件");
        SpareIssue issue = draft(eq, null, line(m, "1"));

        stock.alwaysFail = true;
        SpareIssueOutcome failed = issueService.issue(issue.getId());
        assertEquals(0, failed.issuedLines());
        assertFalse(failed.allIssued());
        assertEquals("DRAFT", issueService.detail(issue.getId()).getStatus());

        stock.alwaysFail = false;
        assertTrue(issueService.issue(issue.getId()).allIssued());
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, total_amount FROM base_spare_issue WHERE id = ?", issue.getId());
        assertEquals("ISSUED", row.get("status"));
    }
}
