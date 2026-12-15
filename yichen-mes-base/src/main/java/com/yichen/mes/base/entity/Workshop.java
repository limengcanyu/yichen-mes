package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 车间
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_workshop")
public class Workshop extends BaseEntity {
    private Long factoryId;
    private String code;
    private String name;
    private Long parentId;
}
