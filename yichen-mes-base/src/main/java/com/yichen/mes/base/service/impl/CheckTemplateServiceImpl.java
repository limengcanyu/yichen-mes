package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.CheckItem;
import com.yichen.mes.base.entity.CheckTemplate;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.mapper.CheckItemMapper;
import com.yichen.mes.base.mapper.CheckTemplateMapper;
import com.yichen.mes.base.service.CheckTemplateService;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class CheckTemplateServiceImpl extends ServiceImpl<CheckTemplateMapper, CheckTemplate>
        implements CheckTemplateService {

    private static final String ENABLED = "ENABLED";
    private static final String DISABLED = "DISABLED";

    private final CheckItemMapper itemMapper;
    private final EquipmentService equipmentService;

    @Override
    public IPage<CheckTemplate> page(long pageNum, long pageSize, Long equipmentId, String status, String keyword) {
        IPage<CheckTemplate> result = page(new Page<>(pageNum, pageSize), Wrappers.<CheckTemplate>lambdaQuery()
                .eq(equipmentId != null, CheckTemplate::getEquipmentId, equipmentId)
                .eq(status != null && !status.isBlank(), CheckTemplate::getStatus, status)
                .like(keyword != null && !keyword.isBlank(), CheckTemplate::getName, keyword == null ? null : keyword.trim())
                .orderByAsc(CheckTemplate::getEquipmentId)
                .orderByAsc(CheckTemplate::getId));
        fillDisplay(result.getRecords(), false);
        return result;
    }

    @Override
    public CheckTemplate detail(Long id) {
        CheckTemplate template = mustGet(id);
        fillDisplay(List.of(template), true);
        return template;
    }

    @Override
    @Transactional
    public CheckTemplate create(CheckTemplate template) {
        validate(template, null);
        template.setId(null);
        template.setName(template.getName().trim());
        if (template.getStatus() == null) {
            template.setStatus(ENABLED);
        }
        template.setShiftCode(blankToNull(template.getShiftCode()));
        save(template);
        saveItems(template.getId(), template.getItems());
        fillDisplay(List.of(template), true);
        return template;
    }

    @Override
    @Transactional
    public void update(Long id, CheckTemplate template) {
        CheckTemplate exist = mustGet(id);
        validate(template, exist.getId());
        // 显式 set：shiftCode/remark 传 null 就是清空（updateById 会跳过 null，坑 16/61）
        lambdaUpdate().eq(CheckTemplate::getId, id)
                .set(CheckTemplate::getName, template.getName().trim())
                .set(CheckTemplate::getShiftCode, blankToNull(template.getShiftCode()))
                .set(CheckTemplate::getStatus, template.getStatus() == null ? exist.getStatus() : template.getStatus())
                .set(CheckTemplate::getRemark, template.getRemark())
                .set(CheckTemplate::getUpdatedTime, LocalDateTime.now())
                .update();
        // 项目整单替换：旧行逻辑删除后，同 seq 的新行不会撞 uk_check_item_seq（索引带 deleted = FALSE）
        itemMapper.delete(Wrappers.<CheckItem>lambdaQuery().eq(CheckItem::getTemplateId, id));
        saveItems(id, template.getItems());
    }

    @Override
    @Transactional
    public void delete(Long id) {
        mustGet(id);
        itemMapper.delete(Wrappers.<CheckItem>lambdaQuery().eq(CheckItem::getTemplateId, id));
        removeById(id);
    }

    @Override
    public List<CheckTemplate> enabledList(Long equipmentId) {
        if (equipmentId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择设备");
        }
        List<CheckTemplate> list = list(Wrappers.<CheckTemplate>lambdaQuery()
                .eq(CheckTemplate::getEquipmentId, equipmentId)
                .eq(CheckTemplate::getStatus, ENABLED)
                .orderByAsc(CheckTemplate::getId));
        fillDisplay(list, false);
        return list;
    }

    private CheckTemplate mustGet(Long id) {
        CheckTemplate template = getById(id);
        if (template == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "点检模板不存在");
        }
        return template;
    }

    /** 设备编码/名称 + 项目数；{@code withItems} 时再带上项目列表（详情/新增返回用） */
    private void fillDisplay(List<CheckTemplate> templates, boolean withItems) {
        if (templates == null || templates.isEmpty()) {
            return;
        }
        Map<Long, Equipment> equipments = equipmentService
                .listByIds(templates.stream().map(CheckTemplate::getEquipmentId).distinct().toList())
                .stream().collect(Collectors.toMap(Equipment::getId, Function.identity()));
        for (CheckTemplate template : templates) {
            Equipment eq = equipments.get(template.getEquipmentId());
            if (eq != null) {
                template.setEquipmentCode(eq.getCode());
                template.setEquipmentName(eq.getName());
            }
            List<CheckItem> items = itemMapper.selectList(Wrappers.<CheckItem>lambdaQuery()
                    .eq(CheckItem::getTemplateId, template.getId())
                    .orderByAsc(CheckItem::getSeq));
            template.setItemCount((long) items.size());
            if (withItems) {
                template.setItems(items);
            }
        }
    }

    private void saveItems(Long templateId, List<CheckItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        int seq = 0;
        for (CheckItem item : items) {
            seq++;
            if (item.getName() == null || item.getName().isBlank()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "第 " + seq + " 个点检项目名称不能为空");
            }
            item.setId(null);
            item.setTemplateId(templateId);
            item.setSeq(seq);   // 序号由后端按提交顺序重排，前端不用算
            item.setName(item.getName().trim());
            item.setRequired(item.getRequired() == null || item.getRequired());
            item.setMethod(blankToNull(item.getMethod()));
            item.setStandard(blankToNull(item.getStandard()));
            itemMapper.insert(item);
        }
    }

    private void validate(CheckTemplate template, Long selfId) {
        if (template.getEquipmentId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择设备");
        }
        if (equipmentService.getById(template.getEquipmentId()) == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "设备不存在或已删除");
        }
        if (template.getName() == null || template.getName().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "模板名称不能为空");
        }
        if (template.getStatus() != null && !ENABLED.equals(template.getStatus()) && !DISABLED.equals(template.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "模板状态只能为 ENABLED 或 DISABLED");
        }
        long sameName = count(Wrappers.<CheckTemplate>lambdaQuery()
                .eq(CheckTemplate::getEquipmentId, template.getEquipmentId())
                .eq(CheckTemplate::getName, template.getName().trim())
                .ne(selfId != null, CheckTemplate::getId, selfId));
        if (sameName > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该设备已有同名点检模板，请换个名称");
        }
        if (template.getItems() != null && !template.getItems().isEmpty()) {
            Set<String> names = new HashSet<>();
            for (CheckItem item : template.getItems()) {
                if (item.getName() == null || item.getName().isBlank()) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "点检项目名称不能为空");
                }
                if (!names.add(item.getName().trim())) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "点检项目「" + item.getName().trim() + "」重复");
                }
            }
        }
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
