package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;

/**
 * 设备点检模板（M39）：一台设备可有多套（班前 / 周末点检），项目在 {@link CheckItem}。
 *
 * <p>点检单生成时把项目名/判据快照进结果行，所以改模板不影响历史单据（设计 D3）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_check_template")
public class CheckTemplate extends BaseEntity {

    private Long equipmentId;

    /** 模板名称，如「班前点检」；同设备下不允许重名 */
    private String name;

    /** 默认班次（可空：不排班的厂一天一张） */
    private String shiftCode;

    // ---- 展示/随表单提交字段（不落库）----

    @TableField(exist = false)
    private String equipmentCode;

    @TableField(exist = false)
    private String equipmentName;

    /** 项目数（列表展示） */
    @TableField(exist = false)
    private Long itemCount;

    /** 点检项目（详情与新增/编辑整单提交时带） */
    @TableField(exist = false)
    private List<CheckItem> items;
}
