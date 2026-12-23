package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.dto.MaintTaskSpareCost;
import com.yichen.mes.base.dto.SpareIssueOutcome;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.entity.MaintTask;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.entity.SpareIssue;
import com.yichen.mes.base.entity.SpareIssueLine;
import com.yichen.mes.base.mapper.SpareIssueLineMapper;
import com.yichen.mes.base.mapper.SpareIssueMapper;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.base.service.MaintTaskService;
import com.yichen.mes.base.service.MaterialService;
import com.yichen.mes.base.service.SpareIssueService;
import com.yichen.mes.base.service.SpareStockPort;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class SpareIssueServiceImpl extends ServiceImpl<SpareIssueMapper, SpareIssue> implements SpareIssueService {

    private static final String DRAFT = "DRAFT";
    private static final String ISSUED = "ISSUED";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** 允许挂料的保养任务状态：CANCELED 拒绝（撤销的任务不该再产生成本） */
    private static final List<String> TASK_ALLOWED = List.of("OPEN", "IN_PROGRESS", "DONE");

    private final EquipmentService equipmentService;
    private final MaintTaskService maintTaskService;
    private final MaterialService materialService;
    private final SpareIssueLineMapper lineMapper;

    /** 出库出口在 openapi；拿不到实现必须明确报错（没有本地库存可兜底，设计 D9/Q-端口） */
    private final ObjectProvider<SpareStockPort> stockPortProvider;

    @Override
    public IPage<SpareIssue> page(long pageNum, long pageSize, Long equipmentId, String status, String keyword) {
        IPage<SpareIssue> result = page(new Page<>(pageNum, pageSize), Wrappers.<SpareIssue>lambdaQuery()
                .eq(equipmentId != null, SpareIssue::getEquipmentId, equipmentId)
                .eq(status != null && !status.isBlank(), SpareIssue::getStatus, status)
                .and(keyword != null && !keyword.isBlank(), w -> w
                        .like(SpareIssue::getDocNo, keyword)
                        .or()
                        .like(SpareIssue::getMaintTaskNo, keyword))
                .orderByDesc(SpareIssue::getCreatedTime)
                .orderByDesc(SpareIssue::getId));
        fillDisplay(result.getRecords(), false);
        return result;
    }

    @Override
    public SpareIssue detail(Long id) {
        SpareIssue issue = mustGet(id);
        fillDisplay(List.of(issue), true);
        return issue;
    }

    @Override
    public SpareIssue create(SpareIssue issue) {
        validateAndFill(issue);
        issue.setId(null);
        issue.setDocNo(nextDocNo());
        issue.setStatus(DRAFT);
        issue.setIssuedAt(null);
        issue.setTotalAmount(null);
        save(issue);
        saveLines(issue);
        return detail(issue.getId());
    }

    @Override
    public void update(Long id, SpareIssue issue) {
        SpareIssue db = mustGet(id);
        requireDraft(db, "改");
        if (issuedLineCount(id) > 0) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    "已有 " + issuedLineCount(id) + " 行备件出库，不能改单；请新建一张补领单");
        }
        issue.setId(id);
        issue.setDocNo(db.getDocNo());
        issue.setStatus(DRAFT);
        issue.setIssuedAt(null);
        issue.setTotalAmount(null);
        validateAndFill(issue);
        // updateById 会跳过 null（坑 16/61）：备件单里每个可空列都要显式 set
        int rows = baseMapper.update(null, Wrappers.<SpareIssue>lambdaUpdate()
                .eq(SpareIssue::getId, id)
                .eq(SpareIssue::getStatus, DRAFT)
                .set(SpareIssue::getEquipmentId, issue.getEquipmentId())
                .set(SpareIssue::getMaintTaskId, issue.getMaintTaskId())
                .set(SpareIssue::getMaintTaskNo, issue.getMaintTaskNo())
                .set(SpareIssue::getRemark, issue.getRemark())
                .set(SpareIssue::getUpdatedTime, LocalDateTime.now()));
        requireUpdated(rows, "单据已被他人处理，请刷新后重试");
        // 行整单替换：旧行逻辑删除，新行按提交顺序重排 line_no（与 M39 模板项目同款）
        lineMapper.delete(Wrappers.<SpareIssueLine>lambdaQuery().eq(SpareIssueLine::getIssueId, id));
        saveLines(issue);
    }

    @Override
    public void delete(Long id) {
        SpareIssue db = mustGet(id);
        requireDraft(db, "删");
        int issued = issuedLineCount(id);
        if (issued > 0) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    "已有 " + issued + " 行备件出库（ERP 库存已变动），不能删除；未出库的行可另开单");
        }
        lineMapper.delete(Wrappers.<SpareIssueLine>lambdaQuery().eq(SpareIssueLine::getIssueId, id));
        removeById(id);
    }

    /**
     * 出库：逐行同步调 ERP。
     *
     * <p><b>故意不加 {@code @Transactional}</b>：ERP 库存是外部副作用，本地回滚不了它。每条成功行立即落库，
     * 失败行留待下一次点击重试（已出库行不再发请求，ERP 幂等键是第二层保险）。
     */
    @Override
    public SpareIssueOutcome issue(Long id) {
        SpareIssue issue = mustGet(id);
        if (ISSUED.equals(issue.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION, "该单已全部出库，不用重复出库");
        }
        List<SpareIssueLine> lines = linesOf(id);
        if (lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该单没有明细行，无法出库");
        }
        SpareStockPort port = stockPortProvider.getIfAvailable();
        if (port == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "未接入 ERP（缺少备件出库实现），无法出库备件；请先配置 yichen.mes.erp.* 后重启");
        }

        int ok = 0;
        List<String> failures = new ArrayList<>();
        for (SpareIssueLine line : lines) {
            if (Boolean.TRUE.equals(line.getIssued())) {
                continue;
            }
            String key = "SP:" + issue.getDocNo() + ":" + line.getLineNo();
            try {
                SpareStockPort.SpareStockResult result = port.issue(new SpareStockPort.SpareStockRequest(
                        key, line.getMaterialId(), line.getQuantity(), issue.getDocNo(),
                        "设备备件领用 " + issue.getDocNo()));
                SpareIssueLine patch = new SpareIssueLine();
                patch.setId(line.getId());
                patch.setIssued(Boolean.TRUE);
                patch.setUnitCost(result.unitCost());
                patch.setCostAmount(result.costAmount());
                patch.setErpBizNo(result.bizNo());
                // updateById 更新 0 行不抛异常（坑 52），必须自己检查
                requireUpdated(lineMapper.updateById(patch), "第 " + line.getLineNo() + " 行备件已被他人处理，请刷新后重试");
                ok++;
            } catch (BusinessException e) {
                log.warn("备件出库失败：{} 第 {} 行 materialId={} 原因={}", issue.getDocNo(), line.getLineNo(),
                        line.getMaterialId(), e.getMessage());
                failures.add("第 " + line.getLineNo() + " 行 " + describe(line) + "：" + e.getMessage());
            } catch (Exception e) {
                log.error("备件出库异常：{} 第 {} 行", issue.getDocNo(), line.getLineNo(), e);
                failures.add("第 " + line.getLineNo() + " 行 " + describe(line) + "：出库异常（" + e.getMessage() + "）");
            }
        }

        List<SpareIssueLine> after = linesOf(id);
        boolean allIssued = after.stream().allMatch(l -> Boolean.TRUE.equals(l.getIssued()));
        if (allIssued) {
            BigDecimal total = after.stream()
                    .map(l -> l.getCostAmount() == null ? BigDecimal.ZERO : l.getCostAmount())
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            LocalDateTime now = LocalDateTime.now();
            // 条件更新 where status='DRAFT'：并发下第二个请求拿到 0 行要能说清楚（设计 D12）
            int rows = baseMapper.update(null, Wrappers.<SpareIssue>lambdaUpdate()
                    .eq(SpareIssue::getId, id)
                    .eq(SpareIssue::getStatus, DRAFT)
                    .set(SpareIssue::getStatus, ISSUED)
                    .set(SpareIssue::getIssuedAt, now)
                    .set(SpareIssue::getTotalAmount, total)
                    .set(SpareIssue::getUpdatedTime, now));
            requireUpdated(rows, "单据状态已被他人改动，请刷新后查看");
            return new SpareIssueOutcome(ok, 0, true, List.of(),
                    "全部 " + after.size() + " 行已出库，合计金额 ¥" + total.setScale(2, java.math.RoundingMode.HALF_UP));
        }

        String message = ok + " 行已出库，" + failures.size() + " 行失败："
                + String.join("；", failures)
                + "。已出库的行不会重复出库，补齐后可直接再点「出库」。";
        return new SpareIssueOutcome(ok, failures.size(), false, failures, message);
    }

    // ---------------- 内部 ----------------

    private void validateAndFill(SpareIssue issue) {
        if (issue.getEquipmentId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择设备");
        }
        Equipment equipment = equipmentService.getById(issue.getEquipmentId());
        if (equipment == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "设备不存在或已删除");
        }
        issue.setMaintTaskNo(null);
        if (issue.getMaintTaskId() != null) {
            MaintTask task = maintTaskService.getById(issue.getMaintTaskId());
            if (task == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "保养任务不存在或已删除");
            }
            if (!Objects.equals(task.getEquipmentId(), issue.getEquipmentId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "任务 " + task.getDocNo() + " 属于另一台设备，备件不能跨设备挂账");
            }
            if (!TASK_ALLOWED.contains(task.getStatus())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "任务 " + task.getDocNo() + " 已取消，不能挂备件成本");
            }
            issue.setMaintTaskNo(task.getDocNo());
        }

        List<SpareIssueLine> lines = issue.getLines();
        if (lines == null || lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "至少填一行备件");
        }
        int no = 0;
        for (SpareIssueLine line : lines) {
            if (line.getMaterialId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "第 " + (no + 1) + " 行没有选择物料");
            }
            if (line.getQuantity() == null || line.getQuantity().signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "第 " + (no + 1) + " 行数量必须大于 0");
            }
            Material material = materialService.getOne(Wrappers.<Material>lambdaQuery()
                    .eq(Material::getErpMaterialId, line.getMaterialId())
                    .last("limit 1"), false);
            if (material == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + (no + 1) + " 行的物料（id " + line.getMaterialId() + "）不在本地物料缓存中，请先同步物料主数据");
            }
            line.setId(null);
            line.setIssueId(issue.getId());
            line.setLineNo(++no);
            line.setMaterialCode(material.getCode());
            line.setMaterialName(material.getName());
            line.setUnit(material.getUnit());
            line.setIssued(Boolean.FALSE);
            line.setUnitCost(null);
            line.setCostAmount(null);
            line.setErpBizNo(null);
        }
        issue.setRemark(blankToNull(issue.getRemark()));
    }

    private void saveLines(SpareIssue issue) {
        for (SpareIssueLine line : issue.getLines()) {
            line.setIssueId(issue.getId());
            lineMapper.insert(line);
        }
    }

    private void requireDraft(SpareIssue issue, String action) {
        if (!DRAFT.equals(issue.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    "已全部出库的备件单不能" + action + "（ERP 库存已变动）");
        }
    }

    private int issuedLineCount(Long issueId) {
        return Math.toIntExact(lineMapper.selectCount(Wrappers.<SpareIssueLine>lambdaQuery()
                .eq(SpareIssueLine::getIssueId, issueId)
                .eq(SpareIssueLine::getIssued, true)));
    }

    private List<SpareIssueLine> linesOf(Long issueId) {
        return lineMapper.selectList(Wrappers.<SpareIssueLine>lambdaQuery()
                .eq(SpareIssueLine::getIssueId, issueId)
                .orderByAsc(SpareIssueLine::getLineNo));
    }

    private SpareIssue mustGet(Long id) {
        SpareIssue issue = getById(id);
        if (issue == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "备件领用单不存在");
        }
        return issue;
    }

    private void requireUpdated(int rows, String message) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION, message);
        }
    }

    private String describe(SpareIssueLine line) {
        return (line.getMaterialCode() == null ? "" : line.getMaterialCode() + " ")
                + (line.getMaterialName() == null ? "" : line.getMaterialName());
    }

    private String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    /** 列表/详情的展示字段统一回填（坑 58：少一个出口就是「列表有、详情没有」） */
    private void fillDisplay(List<SpareIssue> issues, boolean withLines) {
        if (issues == null || issues.isEmpty()) {
            return;
        }
        Map<Long, Equipment> equipments = equipmentService
                .listByIds(issues.stream().map(SpareIssue::getEquipmentId).filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(Equipment::getId, Function.identity()));
        List<SpareIssueLine> allLines = lineMapper.selectList(Wrappers.<SpareIssueLine>lambdaQuery()
                .in(SpareIssueLine::getIssueId, issues.stream().map(SpareIssue::getId).toList()));
        Map<Long, Long> counts = allLines.stream()
                .collect(Collectors.groupingBy(SpareIssueLine::getIssueId, Collectors.counting()));
        Map<Long, Long> issuedCounts = allLines.stream()
                .filter(l -> Boolean.TRUE.equals(l.getIssued()))
                .collect(Collectors.groupingBy(SpareIssueLine::getIssueId, Collectors.counting()));
        for (SpareIssue issue : issues) {
            Equipment equipment = equipments.get(issue.getEquipmentId());
            if (equipment != null) {
                issue.setEquipmentCode(equipment.getCode());
                issue.setEquipmentName(equipment.getName());
            }
            issue.setLineCount(Math.toIntExact(counts.getOrDefault(issue.getId(), 0L)));
            issue.setIssuedCount(Math.toIntExact(issuedCounts.getOrDefault(issue.getId(), 0L)));
            if (withLines) {
                issue.setLines(linesOf(issue.getId()));
            }
        }
    }

    private String nextDocNo() {
        String head = "SP" + LocalDate.now().format(DATE);
        return head + String.format("%04d", baseMapper.maxSeqIncludingDeleted(head) + 1);
    }
}
