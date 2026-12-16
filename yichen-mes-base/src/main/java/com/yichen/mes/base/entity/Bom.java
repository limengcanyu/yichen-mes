package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 制造 BOM 头（版本化）。状态见 docs/bom-design.md：DRAFT / ACTIVE / ARCHIVED。
 * 同一产品只允许一个 ACTIVE（库层部分唯一索引 + Service 校验）。
 * 组件物料引用 ERP base_material.id，不落本地物料自增 ID。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_bom")
public class Bom extends BaseEntity {

    private String code;

    private String name;

    /** BOM 版本号，如 1.0（与乐观锁 version 区分） */
    private String bomVersion;

    /** 产出物料（ERP material id） */
    private Long productMaterialId;

    /** 基准产出量，用量按“每 1 个基准产出”口径 */
    private BigDecimal baseQty;

    /** 可选：绑定工艺路线 */
    private Long routingId;
}
