package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 生产报废单头（M20）：一次过账，无草稿。
 * 只记「车间这批料报废了」，不动批次台账余量、不推 ERP —— 料在发料时已经从二者扣过一次。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_material_scrap")
public class MaterialScrap extends BaseEntity {

    private Long workOrderId;

    private String workOrderDocNo;

    private Long issueId;

    private String issueDocNo;

    private LocalDateTime scrapTime;

    private Long scrappedBy;

    /** SCRAPPED / REVERSED */
    private String status;
}
