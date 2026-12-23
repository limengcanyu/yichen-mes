package com.yichen.mes;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.base.dto.CheckResultInput;
import com.yichen.mes.base.entity.CheckItem;
import com.yichen.mes.base.entity.CheckResult;
import com.yichen.mes.base.entity.CheckSheet;
import com.yichen.mes.base.entity.CheckTemplate;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.entity.MaintTask;
import com.yichen.mes.base.service.CheckSheetService;
import com.yichen.mes.base.service.CheckTemplateService;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.base.service.MaintTaskService;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M39 设备点检单（集成，真实 PostgreSQL 18）：生成快照 / 一天一班一张 / 提交校验 / 提交后不可改 /
 * NG 转 M38 维修任务 / 「只看 NG 未处理」过滤 / 只有草稿能删。
 *
 * <p>核心口径：点检**不写设备状态**（D8），NG 的闭环是转出一张 {@code CORRECTIVE} 维修任务（D7）——
 * 维修任务开工后由 M38 把设备置 MAINTENANCE，两条链路在此接上。
 */
class CheckSheetTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;

    @Autowired
    private EquipmentService equipmentService;
    @Autowired
    private CheckTemplateService templateService;
    @Autowired
    private CheckSheetService sheetService;
    @Autowired
    private MaintTaskService taskService;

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

    private CheckTemplate newTemplate(Long equipmentId, String... itemNames) {
        CheckTemplate t = new CheckTemplate();
        t.setEquipmentId(equipmentId);
        t.setName("班前点检" + (++seq));
        List<CheckItem> items = new ArrayList<>();
        for (String n : itemNames) {
            CheckItem i = new CheckItem();
            i.setName(n);
            i.setStandard(n + " 判据");
            i.setMethod("目视");
            items.add(i);
        }
        t.setItems(items);
        return templateService.create(t);
    }

    private List<CheckResultInput> inputs(CheckSheet sheet, String... results) {
        List<CheckResult> rows = sheetService.detail(sheet.getId()).getResults();
        List<CheckResultInput> list = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            String r = i < results.length ? results[i] : null;
            String remark = "NG".equals(r) ? "现场：第 " + rows.get(i).getSeq() + " 项异常" : null;
            list.add(new CheckResultInput(rows.get(i).getId(), r, remark));
        }
        return list;
    }

    private CheckResult rowOf(CheckSheet sheet, String itemName) {
        return sheetService.detail(sheet.getId()).getResults().stream()
                .filter(r -> itemName.equals(r.getItemName())).findFirst()
                .orElseThrow(() -> new AssertionError("点检单没有项目 " + itemName));
    }

    @Test
    @DisplayName("按模板生成：项目名/判据/必检位快照进结果行，结果全空、状态 DRAFT、单号 PC 开头")
    void generateCopiesItemsAsResults() {
        Equipment eq = newEquipment("EQ-SHT-1");
        CheckTemplate tpl = newTemplate(eq.getId(), "油位", "气压", "异响");

        CheckSheet sheet = sheetService.generate(tpl.getId(), LocalDate.now(), null);
        assertNotNull(sheet.getId());
        assertTrue(sheet.getDocNo().startsWith("PC"));
        assertEquals("DRAFT", sheet.getStatus());
        assertEquals(tpl.getName(), sheet.getTemplateName());
        assertEquals(3, sheet.getResults().size());
        assertTrue(sheet.getResults().stream().allMatch(r -> r.getResult() == null));
        assertEquals("油位", sheet.getResults().get(0).getItemName());
        assertEquals("油位 判据", sheet.getResults().get(0).getStandard());
        assertTrue(sheet.getResults().get(0).getRequired());
        assertEquals(0, sheet.getNgCount());

        // 改模板不影响已生成的单（快照）
        CheckTemplate upd = new CheckTemplate();
        upd.setEquipmentId(eq.getId());
        upd.setName(tpl.getName());
        CheckItem only = new CheckItem();
        only.setName("只剩一项");
        upd.setItems(List.of(only));
        templateService.update(tpl.getId(), upd);
        assertEquals(3, sheetService.detail(sheet.getId()).getResults().size());
    }

    @Test
    @DisplayName("同设备同日期同班次只允许一张点检单；换班次或换日期可以；草稿删掉后可重新生成")
    void onePerShift() {
        Equipment eq = newEquipment("EQ-SHT-2");
        CheckTemplate tpl = newTemplate(eq.getId(), "油位");
        LocalDate day = LocalDate.now();

        CheckSheet first = sheetService.generate(tpl.getId(), day, "08:00");
        BusinessException dup = assertThrows(BusinessException.class,
                () -> sheetService.generate(tpl.getId(), day, "08:00"));
        assertTrue(dup.getMessage().contains("已有在途点检单"));

        assertNotNull(sheetService.generate(tpl.getId(), day, "13:00").getId());
        assertNotNull(sheetService.generate(tpl.getId(), day.plusDays(1), "08:00").getId());

        // 草稿删除后同班次可重开，且单号继续往下走（含已删除取 max，坑 17）
        sheetService.delete(first.getId());
        CheckSheet again = sheetService.generate(tpl.getId(), day, "08:00");
        assertNotEquals(first.getDocNo(), again.getDocNo());
    }

    @Test
    @DisplayName("草稿保存结果：OK/NG/NA 混合写回，草稿仍可继续改")
    void saveDraftResults() {
        Equipment eq = newEquipment("EQ-SHT-3");
        CheckTemplate tpl = newTemplate(eq.getId(), "油位", "气压", "异响");
        CheckSheet sheet = sheetService.generate(tpl.getId(), LocalDate.now(), null);

        sheetService.saveResults(sheet.getId(), inputs(sheet, "OK", "NA", "NG"));
        CheckSheet detail = sheetService.detail(sheet.getId());
        assertEquals(List.of("OK", "NA", "NG"), detail.getResults().stream().map(CheckResult::getResult).toList());
        assertEquals("DRAFT", detail.getStatus());

        // 再改一次：把 NG 改成 OK，草稿允许
        sheetService.saveResults(sheet.getId(), List.of(new CheckResultInput(rowOf(sheet, "异响").getId(), "OK", null)));
        assertEquals("OK", rowOf(sheet, "异响").getResult());

        BusinessException bad = assertThrows(BusinessException.class,
                () -> sheetService.saveResults(sheet.getId(), List.of(new CheckResultInput(rowOf(sheet, "油位").getId(), "PASS", null))));
        assertTrue(bad.getMessage().contains("OK / NG / NA"));
    }

    @Test
    @DisplayName("提交校验：必检项留空被拦（提示第几项），选不适用算填了")
    void submitRequiresRequiredResult() {
        Equipment eq = newEquipment("EQ-SHT-4");
        CheckTemplate tpl = newTemplate(eq.getId(), "油位", "气压");
        CheckSheet sheet = sheetService.generate(tpl.getId(), LocalDate.now(), null);

        sheetService.saveResults(sheet.getId(), inputs(sheet, "OK", null));
        BusinessException ex = assertThrows(BusinessException.class, () -> sheetService.submit(sheet.getId()));
        assertTrue(ex.getMessage().contains("必检项"), ex.getMessage());
        assertTrue(ex.getMessage().contains("气压"), ex.getMessage());

        sheetService.saveResults(sheet.getId(), List.of(new CheckResultInput(rowOf(sheet, "气压").getId(), "NA", null)));
        sheetService.submit(sheet.getId());
        assertEquals("SUBMITTED", sheetService.detail(sheet.getId()).getStatus());
    }

    @Test
    @DisplayName("提交校验：NG 项必须写现场情况")
    void submitRequiresNgRemark() {
        Equipment eq = newEquipment("EQ-SHT-5");
        CheckTemplate tpl = newTemplate(eq.getId(), "油位", "异响");
        CheckSheet sheet = sheetService.generate(tpl.getId(), LocalDate.now(), null);

        sheetService.saveResults(sheet.getId(), List.of(
                new CheckResultInput(rowOf(sheet, "油位").getId(), "OK", null),
                new CheckResultInput(rowOf(sheet, "异响").getId(), "NG", null)));
        BusinessException ex = assertThrows(BusinessException.class, () -> sheetService.submit(sheet.getId()));
        assertTrue(ex.getMessage().contains("写明现场情况"), ex.getMessage());
        assertEquals("DRAFT", sheetService.detail(sheet.getId()).getStatus());
    }

    @Test
    @DisplayName("提交算 ng_count；提交后再保存结果、再提交都被拒（单向）")
    void submitComputesNgCount() {
        Equipment eq = newEquipment("EQ-SHT-6");
        CheckTemplate tpl = newTemplate(eq.getId(), "油位", "气压", "异响");
        CheckSheet sheet = sheetService.generate(tpl.getId(), LocalDate.now(), null);
        sheetService.saveResults(sheet.getId(), inputs(sheet, "OK", "NG", "NA"));
        sheetService.submit(sheet.getId());

        CheckSheet detail = sheetService.detail(sheet.getId());
        assertEquals(1, detail.getNgCount());
        assertEquals("SUBMITTED", detail.getStatus());
        assertNotNull(detail.getSubmittedAt());
        assertTrue(Boolean.TRUE.equals(detail.getNgUnhandled()));

        assertThrows(BusinessException.class,
                () -> sheetService.saveResults(sheet.getId(), List.of(new CheckResultInput(rowOf(sheet, "油位").getId(), "NG", "改"))));
        assertThrows(BusinessException.class, () -> sheetService.submit(sheet.getId()));
        assertThrows(BusinessException.class, () -> sheetService.delete(sheet.getId()));
    }

    @Test
    @DisplayName("NG 转维修任务：生成 CORRECTIVE 任务（planId 为空）并回写单号；重复转、OK 行转都被拒")
    void ngConvertToTask() {
        Equipment eq = newEquipment("EQ-SHT-7");
        CheckTemplate tpl = newTemplate(eq.getId(), "油位", "异响");
        CheckSheet sheet = sheetService.generate(tpl.getId(), LocalDate.now(), null);
        sheetService.saveResults(sheet.getId(), inputs(sheet, "OK", "NG"));
        sheetService.submit(sheet.getId());

        CheckResult ngRow = rowOf(sheet, "异响");
        Long taskId = sheetService.convertToTask(sheet.getId(), ngRow.getId());
        MaintTask task = taskService.getById(taskId);
        assertNotNull(task);
        assertTrue(task.getDocNo().startsWith("MT"));
        assertEquals("CORRECTIVE", task.getTaskType());
        assertNull(task.getPlanId());
        assertNull(task.getDueDate());
        assertTrue(task.getTitle().contains("异响"), task.getTitle());
        assertTrue(task.getRemark().contains(sheet.getDocNo()), task.getRemark());

        CheckResult handled = rowOf(sheet, "异响");
        assertEquals(taskId, handled.getHandledTaskId());
        assertEquals(task.getDocNo(), handled.getHandledTaskNo());
        assertFalse(Boolean.TRUE.equals(sheetService.detail(sheet.getId()).getNgUnhandled()));

        BusinessException twice = assertThrows(BusinessException.class,
                () -> sheetService.convertToTask(sheet.getId(), rowOf(sheet, "异响").getId()));
        assertTrue(twice.getMessage().contains("已转过"), twice.getMessage());

        BusinessException okRow = assertThrows(BusinessException.class,
                () -> sheetService.convertToTask(sheet.getId(), rowOf(sheet, "油位").getId()));
        assertTrue(okRow.getMessage().contains("异常"), okRow.getMessage());
    }

    @Test
    @DisplayName("only=NG_UNHANDLED 只返回「已提交 + 有 NG + 还有 NG 行没转任务」的单")
    void onlyNgUnhandledFilter() {
        Equipment eq = newEquipment("EQ-SHT-8");
        CheckTemplate tpl = newTemplate(eq.getId(), "油位", "异响");

        CheckSheet pending = sheetService.generate(tpl.getId(), LocalDate.now(), "08:00");
        sheetService.saveResults(pending.getId(), inputs(pending, "OK", "NG"));
        sheetService.submit(pending.getId());

        CheckSheet handled = sheetService.generate(tpl.getId(), LocalDate.now(), "13:00");
        sheetService.saveResults(handled.getId(), inputs(handled, "OK", "NG"));
        sheetService.submit(handled.getId());
        sheetService.convertToTask(handled.getId(), rowOf(handled, "异响").getId());

        // 草稿单里的 NG 不该出现在「未处理」里（还没提交，只是过程数据）
        CheckSheet draft = sheetService.generate(tpl.getId(), LocalDate.now(), "23:00");
        sheetService.saveResults(draft.getId(), inputs(draft, "OK", "NG"));

        IPage<CheckSheet> page = sheetService.page(1, 20, null, eq.getId(), "NG_UNHANDLED");
        assertEquals(1, page.getTotal());
        assertEquals(pending.getId(), page.getRecords().get(0).getId());
        assertTrue(Boolean.TRUE.equals(page.getRecords().get(0).getNgUnhandled()));
    }
}
