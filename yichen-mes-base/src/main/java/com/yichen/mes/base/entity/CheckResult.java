package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 点检结果行：项目名/判据/必检位是生成时的快照；NG 转维修任务后回写 {@code handledTaskId/No}。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_check_result")
public class CheckResult extends BaseEntity {

    private Long sheetId;

    private Long itemId;

    private Integer seq;

    /** 项目名快照 */
    private String itemName;

    /** 判据快照 */
    private String standard;

    private Boolean required;

    /** OK / NG / NA，null = 未填 */
    private String result;

    private Long handledTaskId;

    private String handledTaskNo;
}
