package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 领料退料单头（按行部分退）。一次过账：建单即生效，status 固定 RETURNED。
 * 与整单红冲互斥：本单存在退料记录时，原领料单不允许 reverse。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_material_return")
public class MaterialReturn extends BaseEntity {

    private Long workOrderId;

    private String workOrderDocNo;

    /** 原领料单 */
    private Long issueId;

    private String issueDocNo;

    private LocalDateTime returnTime;

    private Long returnedBy;

    /** RETURNED（一次过账，无草稿） */
    private String status;
}
