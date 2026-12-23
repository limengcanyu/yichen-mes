package com.yichen.mes;

import com.yichen.mes.base.entity.CheckItem;
import com.yichen.mes.base.entity.CheckTemplate;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.service.CheckSheetService;
import com.yichen.mes.base.service.CheckTemplateService;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M39 设备点检模板（集成，真实 PostgreSQL 18）：模板 + 项目整单维护、序号重排、同名拒绝、停用后不能生成点检单。
 *
 * <p>重点是「项目是整单替换的」——旧行逻辑删除、新行按提交顺序重排 seq，所以同序号也能重来。
 */
class CheckTemplateTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;

    @Autowired
    private EquipmentService equipmentService;
    @Autowired
    private CheckTemplateService templateService;
    @Autowired
    private CheckSheetService sheetService;

    private long seq = 0;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private Equipment newEquipment(String code) {
        Equipment e = new Equipment();
        e.setDocNo(code);
        e.setCode(code);
        e.setName(code + " 点检测试");
        e.setStatus("RUNNING");
        return equipmentService.createEquipment(e);
    }

    private CheckItem item(String name, String standard) {
        CheckItem i = new CheckItem();
        i.setName(name);
        i.setStandard(standard);
        i.setMethod("目视");
        return i;
    }

    private CheckTemplate newTemplate(Long equipmentId, String name, String shift, String... items) {
        CheckTemplate t = new CheckTemplate();
        t.setEquipmentId(equipmentId);
        t.setName(name + (++seq));   // 类内每次给不同名，避免同名规则互相干扰
        t.setShiftCode(shift);
        List<CheckItem> list = new ArrayList<>();
        for (String s : items) {
            list.add(item(s, s + " 判据"));
        }
        t.setItems(list);
        return templateService.create(t);
    }

    @Test
    @DisplayName("建模板带 3 个项目：详情按 seq 升序、required 默认 TRUE、带设备编码")
    void createWithItemsSorted() {
        Equipment eq = newEquipment("EQ-CHK-1");
        CheckTemplate created = newTemplate(eq.getId(), "班前点检", null, "油位", "气压", "异响");

        CheckTemplate detail = templateService.detail(created.getId());
        assertEquals(3, detail.getItems().size());
        assertEquals(List.of(1, 2, 3), detail.getItems().stream().map(CheckItem::getSeq).toList());
        assertEquals("油位", detail.getItems().get(0).getName());
        assertTrue(detail.getItems().stream().allMatch(i -> Boolean.TRUE.equals(i.getRequired())));
        assertEquals("EQ-CHK-1", detail.getEquipmentCode());
        assertEquals(3L, detail.getItemCount());
        assertEquals("ENABLED", detail.getStatus());
    }

    @Test
    @DisplayName("同设备同名模板被拒；不同设备可以同名")
    void duplicateNameRejected() {
        Equipment a = newEquipment("EQ-CHK-2A");
        Equipment b = newEquipment("EQ-CHK-2B");
        CheckTemplate t = new CheckTemplate();
        t.setEquipmentId(a.getId());
        t.setName("班后点检");
        t.setItems(List.of(item("油位", "刻线之间")));
        templateService.create(t);

        CheckTemplate again = new CheckTemplate();
        again.setEquipmentId(a.getId());
        again.setName("班后点检");
        BusinessException ex = assertThrows(BusinessException.class, () -> templateService.create(again));
        assertTrue(ex.getMessage().contains("同名"));

        CheckTemplate other = new CheckTemplate();
        other.setEquipmentId(b.getId());
        other.setName("班后点检");
        other.setItems(List.of(item("油位", "刻线之间")));
        assertNotNull(templateService.create(other).getId());
    }

    @Test
    @DisplayName("项目名为空、同一模板内项目重名都被拒")
    void invalidItemsRejected() {
        Equipment eq = newEquipment("EQ-CHK-3");
        CheckTemplate blank = new CheckTemplate();
        blank.setEquipmentId(eq.getId());
        blank.setName("空项模板");
        blank.setItems(List.of(item("  ", "判据")));
        BusinessException ex1 = assertThrows(BusinessException.class, () -> templateService.create(blank));
        assertTrue(ex1.getMessage().contains("名称不能为空"));

        CheckTemplate dup = new CheckTemplate();
        dup.setEquipmentId(eq.getId());
        dup.setName("重名项模板");
        dup.setItems(List.of(item("油位", "a"), item("油位", "b")));
        BusinessException ex2 = assertThrows(BusinessException.class, () -> templateService.create(dup));
        assertTrue(ex2.getMessage().contains("重复"));
    }

    @Test
    @DisplayName("编辑模板整单替换项目：旧行逻辑删除、新行 seq 重排，序号可从 1 重来")
    void updateReplacesItems() {
        Equipment eq = newEquipment("EQ-CHK-4");
        CheckTemplate created = newTemplate(eq.getId(), "周点检", "08:00", "油位", "气压", "异响");

        CheckTemplate upd = new CheckTemplate();
        upd.setEquipmentId(eq.getId());
        upd.setName(created.getName());
        upd.setShiftCode("13:00");
        upd.setItems(List.of(item("温度", "≤60℃"), item("皮带", "无裂纹")));
        templateService.update(created.getId(), upd);

        CheckTemplate detail = templateService.detail(created.getId());
        assertEquals(2, detail.getItems().size());
        assertEquals(List.of("温度", "皮带"), detail.getItems().stream().map(CheckItem::getName).toList());
        assertEquals(List.of(1, 2), detail.getItems().stream().map(CheckItem::getSeq).toList());
        assertEquals("13:00", detail.getShiftCode());

        // shiftCode 传 null 即清空（显式 set，坑 16/61）
        CheckTemplate clear = new CheckTemplate();
        clear.setEquipmentId(eq.getId());
        clear.setName(created.getName());
        clear.setShiftCode(null);
        clear.setItems(List.of(item("温度", "≤60℃")));
        templateService.update(created.getId(), clear);
        assertNull(templateService.detail(created.getId()).getShiftCode());
    }

    @Test
    @DisplayName("停用后不能生成点检单；历史单仍可查，模板也仍能看到")
    void disabledTemplateCannotGenerate() {
        Equipment eq = newEquipment("EQ-CHK-5");
        CheckTemplate created = newTemplate(eq.getId(), "停用点检", null, "油位", "气压");
        var sheet = sheetService.generate(created.getId(), LocalDate.now(), null);
        assertNotNull(sheet.getId());

        CheckTemplate upd = new CheckTemplate();
        upd.setEquipmentId(eq.getId());
        upd.setName(created.getName());
        upd.setStatus("DISABLED");
        upd.setItems(List.of(item("油位", "刻线之间")));
        templateService.update(created.getId(), upd);

        assertEquals("DISABLED", templateService.detail(created.getId()).getStatus());
        assertEquals(0, templateService.enabledList(eq.getId()).size());
        BusinessException ex = assertThrows(BusinessException.class,
                () -> sheetService.generate(created.getId(), LocalDate.now().plusDays(1), null));
        assertTrue(ex.getMessage().contains("停用"));

        // 历史单不受模板停用影响
        assertEquals(sheet.getDocNo(), sheetService.detail(sheet.getId()).getDocNo());
    }
}
