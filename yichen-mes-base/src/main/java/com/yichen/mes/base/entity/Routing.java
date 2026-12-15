package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 工艺路线头（版本化）
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_routing")
public class Routing extends BaseEntity {
    private String code;
    private String name;
    /** 版本号，如 1.0（与乐观锁 version 区分） */
    private String routeVersion;
    /** 产出物料 ID（引用 ERP base_material.id） */
    private Long productMaterialId;
    /** DRAFT / ACTIVE / ARCHIVED */
    private String status;
}
