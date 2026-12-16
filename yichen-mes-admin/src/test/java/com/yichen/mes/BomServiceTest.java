package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomDetail;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.dto.BomView;
import com.yichen.mes.base.entity.Bom;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.framework.config.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M8-B1 制造 BOM 主数据：草稿 → 发布（ACTIVE 唯一）→ 归档 → 复制新版本。
 * 共享 H2 库，用 JdbcTemplate 物理清理（踩坑 17：逻辑删除会撞测试库唯一索引）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BomServiceTest {

    /** 产出物料 */
    private static final Long PRODUCT = 8_900_001L;
    /** 组件 A / B / C */
    private static final Long COMP_A = 8_900_002L;
    private static final Long COMP_B = 8_900_003L;
    private static final Long COMP_C = 8_900_004L;

    @Autowired private BomService bomService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?,?,?)",
                PRODUCT, COMP_A, COMP_B, COMP_C);
        insertMaterial(PRODUCT, "P-100", "减速箱总成", "台");
        insertMaterial(COMP_A, "C-001", "壳体", "件");
        insertMaterial(COMP_B, "C-002", "齿轮", "件");
        insertMaterial(COMP_C, "C-003", "轴承", "套");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("建草稿：头行同存、行号 10/20、单位取物料缓存、状态 DRAFT")
    void createDraft() {
        BomDetail detail = bomService.create(request("BOM-P100", "1.0",
                line(COMP_A, "1", "0", true),
                line(COMP_B, "2", "0.05", false)));

        Bom header = detail.getHeader();
        assertTrue(header.getDocNo().matches("^BOM\\d{12}$"), "单号格式不符: " + header.getDocNo());
        assertEquals("DRAFT", header.getStatus());
        assertEquals("减速箱总成", detail.getProductName());
        assertEquals(2, detail.getLines().size());
        assertEquals(10, detail.getLines().get(0).getLineNo());
        assertEquals(20, detail.getLines().get(1).getLineNo());
        assertEquals("件", detail.getLines().get(0).getUnit());
        assertTrue(detail.getLines().get(0).getIsKey());
        assertEquals(0, detail.getLines().get(1).getLossRate().compareTo(new BigDecimal("0.05")));
    }

    @Test
    @DisplayName("发布：头行同时置 ACTIVE；同产品再次发布被拒 30029")
    void publishAndActiveUnique() {
        Long first = bomService.create(request("BOM-P100", "1.0", line(COMP_A, "1", "0", false)))
                .getHeader().getId();
        bomService.publish(first);

        BomDetail published = bomService.detail(first);
        assertEquals("ACTIVE", published.getHeader().getStatus());
        assertEquals("ACTIVE", published.getLines().get(0).getStatus());
        assertNotNull(bomService.findActiveByProduct(PRODUCT));

        Long second = bomService.create(request("BOM-P100", "2.0", line(COMP_B, "1", "0", false)))
                .getHeader().getId();
        assertBiz(() -> bomService.publish(second), ErrorCode.BOM_ALREADY_ACTIVE);
    }

    @Test
    @DisplayName("校验：组件是自身、组件重复、用量为 0、损耗率 1 全部被拒")
    void lineValidation() {
        assertBiz(() -> bomService.create(request("BOM-P100", "1.0", line(PRODUCT, "1", "0", false))),
                ErrorCode.BOM_CYCLE);
        assertBiz(() -> bomService.create(request("BOM-P100", "1.0",
                        line(COMP_A, "1", "0", false), line(COMP_A, "2", "0", false))),
                ErrorCode.PARAM_ERROR);
        assertBiz(() -> bomService.create(request("BOM-P100", "1.0", line(COMP_A, "0", "0", false))),
                ErrorCode.PARAM_ERROR);
        assertBiz(() -> bomService.create(request("BOM-P100", "1.0", line(COMP_A, "1", "1", false))),
                ErrorCode.PARAM_ERROR);
    }

    @Test
    @DisplayName("环检测：A 用 B、B 用 A 时，发布后者被拒 30030")
    void cycleBetweenTwoProducts() {
        // 先把 B 作为产出的生效 BOM 建好：B 用 A
        Long bomOfA = bomService.create(requestFor(PRODUCT, "BOM-P100", "1.0",
                line(COMP_A, "1", "0", false))).getHeader().getId();
        bomService.publish(bomOfA);

        // 再给 A 建 BOM，组件指向 P100 → 展开时 P100 的 BOM 又用 A，成环
        Long bomOfCompA = bomService.create(requestFor(COMP_A, "BOM-C001", "1.0",
                line(PRODUCT, "1", "0", false))).getHeader().getId();

        assertBiz(() -> bomService.publish(bomOfCompA), ErrorCode.BOM_CYCLE);
    }

    @Test
    @DisplayName("ACTIVE 只读：不可改、不可删、不可再次发布；归档后不可再发布")
    void activeIsReadOnly() {
        Long id = bomService.create(request("BOM-P100", "1.0", line(COMP_A, "1", "0", false)))
                .getHeader().getId();
        bomService.publish(id);

        assertBiz(() -> bomService.update(id, request("BOM-P100", "1.0", line(COMP_B, "1", "0", false))),
                ErrorCode.BOM_STATUS_ERROR);
        assertBiz(() -> bomService.deleteDraft(id), ErrorCode.BOM_STATUS_ERROR);
        assertBiz(() -> bomService.publish(id), ErrorCode.BOM_STATUS_ERROR);

        bomService.archive(id);
        assertEquals("ARCHIVED", bomService.detail(id).getHeader().getStatus());
        assertBiz(() -> bomService.publish(id), ErrorCode.BOM_STATUS_ERROR);
        // 归档后同产品可以发布新版本
        Long v2 = bomService.create(request("BOM-P100", "2.0", line(COMP_B, "1", "0", false)))
                .getHeader().getId();
        bomService.publish(v2);
        assertEquals("ACTIVE", bomService.detail(v2).getHeader().getStatus());
    }

    @Test
    @DisplayName("复制新版本：版本末位 +1，行与关键件标记完整复制，状态 DRAFT")
    void copyNewVersion() {
        Long id = bomService.create(request("BOM-P100", "1.0",
                line(COMP_A, "1", "0", true), line(COMP_C, "4", "0.02", false)))
                .getHeader().getId();
        bomService.publish(id);

        BomDetail copied = bomService.copy(id, null);

        assertEquals("1.1", copied.getHeader().getBomVersion());
        assertEquals("DRAFT", copied.getHeader().getStatus());
        assertEquals(2, copied.getLines().size());
        assertFalse(copied.getLines().get(1).getIsKey(), "第二行非关键件");
        assertTrue(copied.getLines().get(0).getIsKey(), "关键件标记随版本复制");
        assertEquals("C-003", copied.getLines().get(1).getMaterialCode());
        assertEquals(0, copied.getLines().get(1).getQtyPer().compareTo(new BigDecimal("4")));
        // 旧版本仍是 ACTIVE，新草稿未发布
        assertEquals("ACTIVE", bomService.detail(id).getHeader().getStatus());
        assertNull(bomService.findActiveByProduct(COMP_A), "组件 A 没有自己的 BOM");
    }

    @Test
    @DisplayName("列表：关键词按编号/产品编码命中，lineCount 正确")
    void pageWithKeywordAndLineCount() {
        bomService.create(request("BOM-P100", "1.0",
                line(COMP_A, "1", "0", false), line(COMP_B, "2", "0", false)));

        var page = bomService.page(1, 20, null, "p-100");
        assertEquals(1, page.getRecords().size());
        BomView view = page.getRecords().get(0);
        assertEquals("BOM-P100", view.getCode());
        assertEquals("P-100", view.getProductCode());
        assertEquals(2, view.getLineCount());

        assertEquals(0, bomService.page(1, 20, "ACTIVE", null).getRecords().size());
    }

    // ---------------------------------------------------------------- 辅助

    private BomCreateRequest request(String code, String version, BomLineRequest... lines) {
        return requestFor(PRODUCT, code, version, lines);
    }

    private BomCreateRequest requestFor(Long productId, String code, String version, BomLineRequest... lines) {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode(code);
        req.setBomVersion(version);
        req.setProductMaterialId(productId);
        req.setBaseQty(BigDecimal.ONE);
        req.setItems(List.of(lines));
        return req;
    }

    private BomLineRequest line(Long materialId, String qtyPer, String lossRate, boolean key) {
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(materialId);
        line.setQtyPer(new BigDecimal(qtyPer));
        line.setLossRate(new BigDecimal(lossRate));
        line.setIsKey(key);
        return line;
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String unit) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "version, deleted) VALUES (?, 1, ?, ?, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, unit);
    }

    private void assertBiz(Runnable action, ErrorCode expected) {
        BusinessException ex = assertThrows(BusinessException.class, action::run);
        assertEquals(expected.getCode(), ex.getCode(),
                "期望错误码 " + expected + "，实际: " + ex.getMessage());
    }
}
