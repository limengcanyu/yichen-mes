package com.yichen.mes.collector.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 停机原因主数据（M35）：帕累托与损失瀑布的分类依据。
 *
 * <p>{@code code} 是稳定编码，状态区间只存它；建后不允许修改（历史区间靠它解释）。
 * {@code planned=true} 表示计划停机，从 OEE 可用时间里扣除。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("dev_stop_reason")
public class DevStopReason extends BaseEntity {

    private String code;

    private String name;

    /** 见 {@link com.yichen.mes.common.LossCategory} */
    private String lossCategory;

    /** TRUE=计划停机（保养/无订单/休息），不计入停机损失 */
    private Boolean planned;

    private Boolean enabled;

    private Integer sortNo;
}
