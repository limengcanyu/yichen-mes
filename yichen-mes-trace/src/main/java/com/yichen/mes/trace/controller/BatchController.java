package com.yichen.mes.trace.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.common.Result;
import com.yichen.mes.trace.dto.BatchCandidate;
import com.yichen.mes.trace.dto.BatchCandidateView;
import com.yichen.mes.trace.dto.BatchCreateRequest;
import com.yichen.mes.trace.dto.BatchVoidRequest;
import com.yichen.mes.trace.dto.BatchVoidResult;
import com.yichen.mes.trace.dto.ConsumeRequest;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.entity.GenealogyEdge;
import com.yichen.mes.trace.service.BatchService;
import com.yichen.mes.execution.trace.ErpBatchScope;
import com.yichen.mes.execution.trace.ErpBatchScopePort;
import com.yichen.mes.trace.service.ErpBatchMirrorService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 批次台账接口，路径 /api/v1/trace/batches */
@RestController
@RequestMapping("/api/v1/trace/batches")
@RequiredArgsConstructor
public class BatchController {

    private final BatchService service;
    private final ErpBatchMirrorService mirrorService;
    private final ErpBatchScopePort erpBatchScopePort;

    /**
     * 批次台账分页。
     *
     * <p>M123 加三个筛选：状态（含新终态 {@code VOID 已停用}）、ERP 桶标记（YES/NO/UNKNOWN）、
     * 批号/物料编码关键字。车间要能一眼筛出「本地有、ERP 无桶」的那些批次去清理。
     */
    @GetMapping
    public Result<IPage<Batch>> list(@RequestParam(defaultValue = "1") long pageNum,
                                     @RequestParam(defaultValue = "20") long pageSize,
                                     @RequestParam(required = false) String status,
                                     @RequestParam(required = false) String erpBucket,
                                     @RequestParam(required = false) String keyword) {
        return Result.ok(service.page(new Page<>(pageNum, pageSize),
                com.baomidou.mybatisplus.core.toolkit.Wrappers.<Batch>lambdaQuery()
                        .eq(org.springframework.util.StringUtils.hasText(status), Batch::getStatus, status)
                        .eq(org.springframework.util.StringUtils.hasText(erpBucket),
                                Batch::getErpBucket, erpBucket)
                        .and(org.springframework.util.StringUtils.hasText(keyword), w -> w
                                .like(Batch::getBatchNo, keyword).or().like(Batch::getMaterialCode, keyword))
                        .orderByDesc(Batch::getId)));
    }

    /**
     * 停用批次（M123）：{@code MANUAL} 且 ERP 确认无此批号桶的批次 → {@code VOID} + 余量清零。
     *
     * <p>这是「本地自造批次」的唯一出口。它与 M122 的死信撤销配合使用：
     * 先撤销那张推不过去的领料单（料回补到自造批次上），再把这些批次停用，差额就退出流转了。
     */
    @PostMapping("/{id}/void")
    public Result<BatchVoidResult> voidBatch(@PathVariable Long id,
                                            @Valid @RequestBody BatchVoidRequest request) {
        return Result.ok(service.voidBatch(id, request.getReason()));
    }

    /**
     * 领料选批候选（M112）：按需从 ERP 同步真实批次后，连同本地手工批次一起返回。
     *
     * <p>权限与同控制器其他接口一致、不加额外注解——这是车间领料的前置步骤，
     * 收紧成 {@code tra:batch} 会让没有该权限的发料人员打不开选批弹窗。
     */
    @GetMapping("/available")
    public Result<BatchCandidateView> available(@RequestParam Long materialId,
                                               @RequestParam(required = false) Long warehouseId) {
        return Result.ok(mirrorService.listForIssue(materialId, warehouseId));
    }

    /**
     * 与 ERP 核对某物料的批次桶（M123）：把 ERP 真桶镜像进台账，并给本地手工批次打
     * {@code YES/NO} 标记，返回该物料「在 ERP 无桶」的批号清单。
     *
     * <p>为什么需要这个端点：{@code erp_bucket} 只在「发起领料/倒冲」时被动刷新，
     * 而清理自造批次恰恰要在没单可发的时候做——没有主动核对入口，{@code NO} 永远打不上，
     * 停用按钮就永远不出现（真机验收第一轮就卡在这里）。
     */
    @PostMapping("/verify-erp")
    public Result<Map<String, Object>> verifyErp(@RequestParam Long materialId) {
        ErpBatchScope scope = erpBatchScopePort.resolve(List.of(materialId), null);
        List<String> erpBatchNos = scope.isQueried() && scope.bucketsOf(materialId) != null
                ? scope.bucketsOf(materialId).stream().map(ErpBatchScope.ErpBatchBucket::getBatchNo).toList()
                : List.of();
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("materialId", materialId);
        result.put("queried", scope.isQueried());
        result.put("describe", scope.describe());
        result.put("erpBatchNos", erpBatchNos);
        result.put("noBucketBatchNos", service.list(com.baomidou.mybatisplus.core.toolkit.Wrappers
                        .<Batch>lambdaQuery()
                        .eq(Batch::getMaterialId, materialId)
                        .eq(Batch::getErpBucket, Batch.ERP_BUCKET_NO)
                        .ne(Batch::getStatus, Batch.STATUS_VOID))
                .stream().map(Batch::getBatchNo).toList());
        return Result.ok(result);
    }

    @GetMapping("/{id}")
    public Result<Batch> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    /**
     * 把手工批次认领为 ERP 批次（M112）：同名冲突只有人能判定是否同一批。
     * 权限同上，不加注解——这是发料人员在选批弹窗里就地处理冲突的动作。
     */
    @PostMapping("/{id}/adopt-erp")
    public Result<BatchCandidate> adoptErp(@PathVariable Long id) {
        return Result.ok(mirrorService.adopt(id));
    }

    @GetMapping("/by-no/{batchNo}")
    public Result<Batch> getByNo(@PathVariable String batchNo) {
        return Result.ok(service.getByBatchNo(batchNo));
    }

    @PostMapping
    public Result<Batch> create(@Valid @RequestBody BatchCreateRequest request) {
        return Result.ok(service.create(request));
    }

    @PostMapping("/{id}/lock")
    public Result<Void> lock(@PathVariable Long id) {
        service.lock(id);
        return Result.ok();
    }

    @PostMapping("/{id}/unlock")
    public Result<Void> unlock(@PathVariable Long id) {
        service.unlock(id);
        return Result.ok();
    }

    @PostMapping("/{id}/expire")
    public Result<Void> expire(@PathVariable Long id) {
        service.expire(id);
        return Result.ok();
    }

    /** 投料消耗：扣减批次剩余数量并写谱系边 */
    @PostMapping("/consume")
    public Result<GenealogyEdge> consume(@Valid @RequestBody ConsumeRequest request) {
        return Result.ok(service.consume(request));
    }

    /** 产出成品批次：创建 PRODUCT 批次并写投入→产出的谱系边 */
    @PostMapping("/produce")
    public Result<Batch> produce(@RequestBody ProduceRequest request) {
        return Result.ok(service.produce(request.getMaterialCode(), request.getQty(),
                request.getWorkOrderId(), request.getInputBatchIds()));
    }
}
