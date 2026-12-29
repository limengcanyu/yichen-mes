package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.Workshop;
import com.yichen.mes.base.mapper.WorkshopMapper;
import com.yichen.mes.base.service.OperationService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 工序管理
 */
@RestController
@RequestMapping("/api/v1/base/operations")
@RequiredArgsConstructor
public class OperationController {

    private final OperationService service;
    private final WorkshopMapper workshopMapper;

    @GetMapping
    public Result<IPage<Operation>> list(@RequestParam(defaultValue = "1") long pageNum,
                                      @RequestParam(defaultValue = "20") long pageSize,
                                      @RequestParam(required = false) Long routingId) {
        // routingId 可选：BOM 编辑页按路线取工序做「投入工序」下拉
        // 注意：必须是 LambdaQueryWrapper，不能用 service.lambdaQuery()（chain wrapper 不支持分页插件的 sqlFirst 求值，直接 500）
        var query = Wrappers.<Operation>lambdaQuery();
        if (routingId != null) {
            query.eq(Operation::getRoutingId, routingId);
        }
        query.orderByAsc(Operation::getSeq);
        return Result.ok(service.page(new Page<>(pageNum, pageSize), query));
    }

    @GetMapping("/{id}")
    public Result<Operation> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    @PostMapping
    public Result<Operation> create(@RequestBody Operation entity) {
        if (entity.getCode() == null || entity.getCode().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "编码不能为空");
        }
        entity.setId(null);
        if (entity.getStatus() == null) {
            entity.setStatus("DRAFT");
        }
        checkLaborRate(entity.getLaborRate());
        checkWorkshop(entity.getWorkshopId());
        normalizeOutsource(entity);
        service.save(entity);
        return Result.ok(entity);
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody Operation entity) {
        entity.setId(id);
        entity.setCode(null); // 编码创建后不允许修改
        checkLaborRate(entity.getLaborRate());
        checkWorkshop(entity.getWorkshopId());
        normalizeOutsource(entity);
        service.updateById(entity);
        // 费率的「空」是有语义的（= 取全局默认 default-labor-rate），而 updateById 会跳过 null 字段，
        // 导致「把费率清空」不生效、界面显示清掉了但成本仍按旧费率算。PUT 是整单覆盖，这里显式落 null。
        // M118 委外四列同理：取消委外要真的清成 null/0，否则 M119 会把残留单价当成在用的委外价（坑 61）。
        service.lambdaUpdate().eq(Operation::getId, id)
                .set(Operation::getLaborRate, entity.getLaborRate())
                .set(Operation::getWorkshopId, entity.getWorkshopId())
                .set(Operation::getIsOutsourced, entity.getIsOutsourced())
                .set(Operation::getSubcontractSupplierId, entity.getSubcontractSupplierId())
                .set(Operation::getSubcontractSupplierName, entity.getSubcontractSupplierName())
                .set(Operation::getSubcontractPrice, entity.getSubcontractPrice())
                .set(Operation::getSubcontractLeadDays, entity.getSubcontractLeadDays())
                .update();
        return Result.ok();
    }

    /**
     * 委外四列校验与清零（M118）：
     * - 勾委外：供应商必填，单价/提前期不得为负（空按 0，未定价是合法状态）；
     * - 不勾委外：四列一律清零，避免「取消委外后残留单价」让下发委外单时误判。
     */
    private void normalizeOutsource(Operation entity) {
        if (!Boolean.TRUE.equals(entity.getIsOutsourced())) {
            entity.setSubcontractSupplierId(null);
            entity.setSubcontractSupplierName(null);
            entity.setSubcontractPrice(java.math.BigDecimal.ZERO);
            entity.setSubcontractLeadDays(0);
            return;
        }
        if (entity.getSubcontractSupplierId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外工序必须选择外协供应商");
        }
        if (entity.getSubcontractPrice() == null) {
            entity.setSubcontractPrice(java.math.BigDecimal.ZERO);
        }
        if (entity.getSubcontractPrice().signum() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外加工费单价不能为负数");
        }
        if (entity.getSubcontractLeadDays() == null) {
            entity.setSubcontractLeadDays(0);
        }
        if (entity.getSubcontractLeadDays() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "外协提前期不能为负数");
        }
    }

    /** 车间必须存在；空 = 不限车间（APS 全厂按类型挑工位） */
    private void checkWorkshop(Long workshopId) {
        if (workshopId == null) {
            return;
        }
        Workshop workshop = workshopMapper.selectById(workshopId);
        if (workshop == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "车间不存在：" + workshopId);
        }
    }

    private void checkLaborRate(java.math.BigDecimal laborRate) {
        if (laborRate != null && laborRate.signum() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "人工费率不能为负数");
        }
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        service.removeById(id);
        return Result.ok();
    }
}
