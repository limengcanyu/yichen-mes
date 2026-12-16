package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomDetail;
import com.yichen.mes.base.dto.BomExplodeResult;
import com.yichen.mes.base.dto.BomView;
import com.yichen.mes.base.entity.Bom;

import java.math.BigDecimal;

/**
 * 制造 BOM：主数据 + 版本状态机（DRAFT → ACTIVE → ARCHIVED）。
 */
public interface BomService extends IService<Bom> {

    IPage<BomView> page(long pageNum, long pageSize, String status, String keyword);

    BomDetail detail(Long id);

    BomDetail create(BomCreateRequest request);

    BomDetail update(Long id, BomCreateRequest request);

    void publish(Long id);

    void archive(Long id);

    /** 复制为新版本草稿；bomVersion 为空时按末位 +1 */
    BomDetail copy(Long id, String bomVersion);

    void deleteDraft(Long id);

    /** 产品的生效 BOM，没有返回 null（工单带出与领料建议用） */
    Bom findActiveByProduct(Long productMaterialId);

    /**
     * 多级展开：按 qty 个产出逐层算累计需求，只读、不改数据。
     * 自制件（有 ACTIVE BOM）继续下探，采购件为叶子；成环或超深抛 BOM_CYCLE。
     */
    BomExplodeResult explode(Long bomId, BigDecimal qty);
}
