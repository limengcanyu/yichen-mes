package com.yichen.mes.openapi.masterdata;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpMaterialDto;
import com.yichen.mes.openapi.dto.ErpPage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 物料主数据增量同步：ERP 是唯一权威，MES 只落只读快照。
 *
 * 设计要点：
 * 1. 按 erp_updated_time 水位增量拉取，首次全量；
 * 2. 一页一个事务，页内失败整页回滚、水位不前移，下次从同一水位重试；
 * 3. 翻页使用固定水位（不能边拉边前移，否则偏移会把记录漏掉）；
 * 4. ERP 逻辑删除的记录，本地同步逻辑删除；
 * 5. 定时任务线程没有租户上下文，这里显式按配置的租户同步并在 finally 清理。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MaterialSyncService {

    /** ERP 开放接口单页上限 200，超出会被截断 */
    public static final int PAGE_SIZE = 200;

    /** 单次同步最大翻页数，防御 ERP 侧异常导致无限翻页 */
    private static final int MAX_PAGES = 50;

    private final ErpOpenApiClient client;
    private final MaterialMapper materialMapper;
    private final ErpIntegrationProperties properties;
    private final PlatformTransactionManager transactionManager;

    private final AtomicReference<MaterialSyncResult> lastResult = new AtomicReference<>();

    public MaterialSyncResult getLastResult() {
        return lastResult.get();
    }

    public MaterialSyncResult syncOnce() {
        long start = System.currentTimeMillis();
        MaterialSyncResult result = new MaterialSyncResult();
        if (!properties.isEnabled() || !properties.isMaterialSyncEnabled()) {
            result.setSkipped(true);
            result.setMessage(properties.isEnabled()
                    ? "物料同步已关闭（yichen.mes.erp.material-sync-enabled=false）"
                    : "ERP 集成未启用（yichen.mes.erp.enabled=false）");
            finish(result, start);
            return result;
        }

        Long previousTenant = TenantContext.getTenantId();
        try {
            TenantContext.setTenantId(properties.getSyncTenantId());
            doSync(result);
        } finally {
            if (previousTenant == null) {
                TenantContext.clear();
            } else {
                TenantContext.setTenantId(previousTenant);
            }
        }
        finish(result, start);
        return result;
    }

    private void doSync(MaterialSyncResult result) {
        LocalDateTime watermark = latestWatermark();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        long pageNum = 1;
        int pages = 0;
        while (pages++ < MAX_PAGES) {
            ErpPage<ErpMaterialDto> page = client.fetchMaterials(pageNum, PAGE_SIZE, watermark);
            List<ErpMaterialDto> records = page.getRecords();
            if (records == null || records.isEmpty()) {
                break;
            }
            result.setFetched(result.getFetched() + records.size());
            tx.executeWithoutResult(status -> upsert(records, result));
            boolean lastPage = records.size() < PAGE_SIZE
                    || (long) result.getFetched() >= page.getTotal();
            if (lastPage) {
                break;
            }
            pageNum++;
        }
        LocalDateTime after = latestWatermark();
        result.setWatermark(after == null ? null : after.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
    }

    private void upsert(List<ErpMaterialDto> records, MaterialSyncResult result) {
        LocalDateTime now = LocalDateTime.now();
        for (ErpMaterialDto dto : records) {
            if (dto.getId() == null) {
                continue;
            }
            Material existing = materialMapper.selectOne(new LambdaQueryWrapper<Material>()
                    .eq(Material::getErpMaterialId, dto.getId()));
            if (Boolean.TRUE.equals(dto.getDeleted())) {
                if (existing != null) {
                    materialMapper.deleteById(existing);
                    result.setRemoved(result.getRemoved() + 1);
                }
                continue;
            }
            if (existing == null) {
                Material m = new Material();
                m.setErpMaterialId(dto.getId());
                copy(dto, m, now);
                materialMapper.insert(m);
                result.setInserted(result.getInserted() + 1);
            } else {
                copy(dto, existing, now);
                materialMapper.updateById(existing);
                result.setUpdated(result.getUpdated() + 1);
            }
        }
    }

    private void copy(ErpMaterialDto dto, Material target, LocalDateTime now) {
        target.setCode(dto.getCode());
        target.setName(dto.getName());
        target.setCategory(dto.getCategory());
        target.setUnit(dto.getUnit());
        target.setSpec(dto.getSpec());
        target.setPurchasePrice(dto.getPurchasePrice());
        target.setSalePrice(dto.getSalePrice());
        target.setSafetyStock(dto.getSafetyStock() == null ? BigDecimal.ZERO : dto.getSafetyStock());
        // 批量参数 null 归 0（M115）：列 NOT NULL，且「改成不设」必须能真的写入 0（ERP 坑 16 同源）
        target.setMinOrderQty(dto.getMinOrderQty() == null ? BigDecimal.ZERO : dto.getMinOrderQty());
        target.setOrderMultiple(dto.getOrderMultiple() == null ? BigDecimal.ZERO : dto.getOrderMultiple());
        // 生产两参同样 null 归 0（M117）：与采购两参各管一边，不能借用对方的默认值
        target.setMinProductionQty(dto.getMinProductionQty() == null ? BigDecimal.ZERO : dto.getMinProductionQty());
        target.setProductionRounding(dto.getProductionRounding() == null ? BigDecimal.ZERO : dto.getProductionRounding());
        // 提前期 null 归 0：列 NOT NULL，且 updateById 跳过 null 会让清空操作失效、旧值残留
        target.setLeadTimeDays(dto.getLeadTimeDays() == null ? 0 : dto.getLeadTimeDays());
        // 追踪方式 null 归 NONE：列 NOT NULL，且 updateById 跳过 null 会让「改回 NONE」失效（ERP 坑 16 同源）
        target.setTracking(dto.getTracking() == null ? "NONE" : dto.getTracking());
        target.setErpUpdatedTime(dto.getUpdatedTime());
        target.setSyncTime(now);
    }

    /** 本地水位：已落库的最大 ERP 更新时间；为空表示全量首拉 */
    private LocalDateTime latestWatermark() {
        Material latest = materialMapper.selectOne(new LambdaQueryWrapper<Material>()
                .select(Material::getErpUpdatedTime)
                .isNotNull(Material::getErpUpdatedTime)
                .orderByDesc(Material::getErpUpdatedTime)
                .last("limit 1"));
        return latest == null ? null : latest.getErpUpdatedTime();
    }

    private void finish(MaterialSyncResult result, long start) {
        result.setDurationMs(System.currentTimeMillis() - start);
        result.setFinishedAt(LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        lastResult.set(result);
        if (result.isSkipped()) {
            log.debug("物料同步跳过：{}", result.getMessage());
        } else {
            log.info("物料同步完成：拉取 {} 条，新增 {}，更新 {}，删除 {}，耗时 {}ms",
                    result.getFetched(), result.getInserted(), result.getUpdated(),
                    result.getRemoved(), result.getDurationMs());
        }
    }
}
