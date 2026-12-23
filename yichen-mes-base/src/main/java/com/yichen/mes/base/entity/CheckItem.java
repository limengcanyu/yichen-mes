package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 点检项目：只存「检查什么 + 文字判据 + 方法」，不做数值上下限（设计 D2）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_check_item")
public class CheckItem extends BaseEntity {

    private Long templateId;

    /** 展示序号（模板内唯一，1 起） */
    private Integer seq;

    private String name;

    /** 判据文字，如「油位在上下刻线之间」 */
    private String standard;

    /** 目视 / 手感 / 听音 / 量具 */
    private String method;

    /** 必检：提交时必须有结果 */
    private Boolean required;
}
