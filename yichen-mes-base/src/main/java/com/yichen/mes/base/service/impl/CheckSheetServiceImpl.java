package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.dto.CheckResultInput;
import com.yichen.mes.base.entity.CheckItem;
import com.yichen.mes.base.entity.CheckResult;
import com.yichen.mes.base.entity.CheckSheet;
import com.yichen.mes.base.entity.CheckTemplate;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.entity.MaintTask;
import com.yichen.mes.base.mapper.CheckResultMapper;
import com.yichen.mes.base.mapper.CheckSheetMapper;
import com.yichen.mes.base.service.CheckSheetService;
import com.yichen.mes.base.service.CheckTemplateService;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.base.service.MaintTaskService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class CheckSheetServiceImpl extends ServiceImpl<CheckSheetMapper, CheckSheet> implements CheckSheetService {

    private static final String DRAFT = "DRAFT";
    private static final String SUBMITTED = "SUBMITTED";
    private static final String OK = "OK";
    private static final String NG = "NG";
    private static final String NA = "NA";
    private static final String ONLY_NG_UNHANDLED = "NG_UNHANDLED";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final CheckResultMapper resultMapper;
    private final CheckTemplateService templateService;
    private final EquipmentService equipmentService;
    private final MaintTaskService maintTaskService;

    @Override
    public IPage<CheckSheet> page(long pageNum, long pageSize, String status, Long equipmentId, String only) {
        var query = Wrappers.<CheckSheet>lambdaQuery()
                .eq(status != null && !status.isBlank(), CheckSheet::getStatus, status)
                .eq(equipmentId != null, CheckSheet::getEquipmentId, equipmentId)
                .orderByDesc(CheckSheet::getCheckDate)
                .orderByDesc(CheckSheet::getId);
        if (ONLY_NG_UNHANDLED.equalsIgnoreCase(only)) {
            // 「还没人管」只看已提交单：草稿的 NG 只是过程数据，不该催现场
            query.eq(CheckSheet::getStatus, SUBMITTED)
                    .gt(CheckSheet::getNgCount, 0)
                    .exists("SELECT 1 FROM base_check_result r WHERE r.sheet_id = base_check_sheet.id "
                            + "AND r.deleted = FALSE AND r.result = 'NG' AND r.handled_task_id IS NULL");
        }
        IPage<CheckSheet> result = page(new Page<>(pageNum, pageSize), query);
        fillDisplay(result.getRecords(), false);
        return result;
    }

    @Override
    public CheckSheet detail(Long id) {
        CheckSheet sheet = mustGet(id);
        fillDisplay(List.of(sheet), true);
        return sheet;
    }

    @Override
    @Transactional
    public CheckSheet generate(Long templateId, LocalDate checkDate, String shiftCode) {
        CheckTemplate template = templateService.detail(templateId);
        if (!"ENABLED".equals(template.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "点检模板已停用，请先启用再生成点检单");
        }
        Equipment equipment = equipmentService.getById(template.getEquipmentId());
        if (equipment == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "设备不存在或已删除");
        }
        List<CheckItem> items = template.getItems() == null ? List.of() : template.getItems();
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该模板还没有点检项目，请先维护项目");
        }
        LocalDate date = checkDate == null ? LocalDate.now() : checkDate;
        String shift = blankToNull(shiftCode) == null ? template.getShiftCode() : blankToNull(shiftCode);

        CheckSheet sheet = new CheckSheet();
        sheet.setDocNo(nextDocNo(date));
        sheet.setStatus(DRAFT);
        sheet.setEquipmentId(template.getEquipmentId());
        sheet.setTemplateId(template.getId());
        sheet.setTemplateName(template.getName());
        sheet.setCheckDate(date);
        sheet.setShiftCode(shift);
        sheet.setNgCount(0);
        try {
            save(sheet);
        } catch (DuplicateKeyException e) {
            // uk_check_sheet_one_per_shift：同设备同日期同班次只允许一张（null 班次靠 COALESCE 归并）
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "该设备 " + date + (shift == null ? "" : " " + shift + " 班") + " 已有在途点检单，请直接打开那张");
        }
        for (CheckItem item : items) {
            CheckResult row = new CheckResult();
            row.setSheetId(sheet.getId());
            row.setItemId(item.getId());
            row.setSeq(item.getSeq());
            row.setItemName(item.getName());
            row.setStandard(item.getStandard());
            row.setRequired(item.getRequired());
            resultMapper.insert(row);
        }
        fillDisplay(List.of(sheet), true);
        return sheet;
    }

    @Override
    public void saveResults(Long id, List<CheckResultInput> rows) {
        CheckSheet sheet = mustGet(id);
        if (!DRAFT.equals(sheet.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION, "点检单已提交，不能再修改（要改请下一班重做）");
        }
        if (rows == null || rows.isEmpty()) {
            return;
        }
        for (CheckResultInput input : rows) {
            String value = normalizeResult(input.result());
            resultMapper.update(null, Wrappers.<CheckResult>lambdaUpdate()
                    .eq(CheckResult::getId, input.id())
                    .eq(CheckResult::getSheetId, id)
                    .set(CheckResult::getResult, value)
                    .set(CheckResult::getRemark, blankToNull(input.remark()))
                    .set(CheckResult::getUpdatedTime, LocalDateTime.now()));
        }
    }

    @Override
    public void submit(Long id) {
        CheckSheet sheet = mustGet(id);
        if (!DRAFT.equals(sheet.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION, "该点检单已提交，请勿重复提交");
        }
        List<CheckResult> results = listResults(id);
        int ng = 0;
        for (CheckResult row : results) {
            String value = row.getResult();
            if (value == null || value.isBlank()) {
                if (Boolean.TRUE.equals(row.getRequired())) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR,
                            "第 " + row.getSeq() + " 项「" + row.getItemName() + "」是必检项，请先选正常/异常/不适用");
                }
                continue;
            }
            if (NG.equals(value)) {
                if (row.getRemark() == null || row.getRemark().isBlank()) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR,
                            "第 " + row.getSeq() + " 项「" + row.getItemName() + "」判为异常，请写明现场情况");
                }
                ng++;
            }
        }
        int rows = baseMapper.update(null, Wrappers.<CheckSheet>lambdaUpdate()
                .eq(CheckSheet::getId, id)
                .eq(CheckSheet::getStatus, DRAFT)
                .set(CheckSheet::getStatus, SUBMITTED)
                .set(CheckSheet::getSubmittedAt, LocalDateTime.now())
                .set(CheckSheet::getNgCount, ng)
                .set(CheckSheet::getUpdatedTime, LocalDateTime.now()));
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "点检单已被他人提交，请刷新后重试");
        }
    }

    @Override
    public void delete(Long id) {
        CheckSheet sheet = mustGet(id);
        if (!DRAFT.equals(sheet.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION, "已提交的点检单不能删除（点检记录要留痕）");
        }
        resultMapper.delete(Wrappers.<CheckResult>lambdaQuery().eq(CheckResult::getSheetId, id));
        removeById(id);
    }

    @Override
    @Transactional
    public Long convertToTask(Long sheetId, Long resultId) {
        CheckSheet sheet = mustGet(sheetId);
        if (!SUBMITTED.equals(sheet.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION, "请先提交点检单，再把异常项转成维修任务");
        }
        CheckResult row = resultMapper.selectById(resultId);
        if (row == null || !sheetId.equals(row.getSheetId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "点检行不存在或不属于该单");
        }
        if (!NG.equals(row.getResult())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "只有判为「异常」的项才能转维修任务");
        }
        if (row.getHandledTaskId() != null) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION, "该项已转过维修任务（" + row.getHandledTaskNo() + "）");
        }
        Equipment equipment = equipmentService.getById(sheet.getEquipmentId());
        if (equipment == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "设备不存在或已删除");
        }
        MaintTask task = new MaintTask();
        task.setEquipmentId(sheet.getEquipmentId());
        task.setTitle(trimTo(equipment.getCode() + " " + row.getItemName(), 128));
        task.setTaskType("CORRECTIVE");
        task.setPlanDate(LocalDate.now());
        task.setRemark(trimTo("点检单 " + sheet.getDocNo() + " 第 " + row.getSeq() + " 项异常："
                + (row.getRemark() == null ? "" : row.getRemark()), 500));
        MaintTask created = maintTaskService.createManual(task);

        int rows = resultMapper.update(null, Wrappers.<CheckResult>lambdaUpdate()
                .eq(CheckResult::getId, resultId)
                .isNull(CheckResult::getHandledTaskId)
                .set(CheckResult::getHandledTaskId, created.getId())
                .set(CheckResult::getHandledTaskNo, created.getDocNo())
                .set(CheckResult::getUpdatedTime, LocalDateTime.now()));
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "该项已被他人转为维修任务，请刷新后重试");
        }
        return created.getId();
    }

    private CheckSheet mustGet(Long id) {
        CheckSheet sheet = getById(id);
        if (sheet == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "点检单不存在");
        }
        return sheet;
    }

    private List<CheckResult> listResults(Long sheetId) {
        return resultMapper.selectList(Wrappers.<CheckResult>lambdaQuery()
                .eq(CheckResult::getSheetId, sheetId)
                .orderByAsc(CheckResult::getSeq));
    }

    private String nextDocNo(LocalDate date) {
        String head = "PC" + date.format(DATE);
        return head + String.format("%04d", baseMapper.maxSeqIncludingDeleted(head) + 1);
    }

    private void fillDisplay(List<CheckSheet> sheets, boolean withResults) {
        if (sheets == null || sheets.isEmpty()) {
            return;
        }
        Map<Long, Equipment> equipments = equipmentService
                .listByIds(sheets.stream().map(CheckSheet::getEquipmentId).distinct().toList())
                .stream().collect(Collectors.toMap(Equipment::getId, Function.identity()));
        for (CheckSheet sheet : sheets) {
            Equipment eq = equipments.get(sheet.getEquipmentId());
            if (eq != null) {
                sheet.setEquipmentCode(eq.getCode());
                sheet.setEquipmentName(eq.getName());
            }
            sheet.setNgUnhandled(unhandledNgCount(sheet.getId()) > 0);
            if (withResults) {
                sheet.setResults(listResults(sheet.getId()));
            }
        }
    }

    private long unhandledNgCount(Long sheetId) {
        return resultMapper.selectCount(Wrappers.<CheckResult>lambdaQuery()
                .eq(CheckResult::getSheetId, sheetId)
                .eq(CheckResult::getResult, NG)
                .isNull(CheckResult::getHandledTaskId));
    }

    private static String normalizeResult(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim().toUpperCase();
        if (!OK.equals(v) && !NG.equals(v) && !NA.equals(v)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "点检结果只能是 OK / NG / NA");
        }
        return v;
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static String trimTo(String v, int max) {
        return v.length() <= max ? v : v.substring(0, max);
    }
}
