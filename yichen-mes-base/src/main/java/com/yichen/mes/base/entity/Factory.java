package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 厂区
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_factory")
public class Factory extends BaseEntity {
    private String code;
    private String name;
    private String address;
}
