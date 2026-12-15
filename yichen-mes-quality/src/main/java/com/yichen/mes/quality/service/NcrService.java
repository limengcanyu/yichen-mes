package com.yichen.mes.quality.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.quality.dto.NcrCreateRequest;
import com.yichen.mes.quality.entity.Ncr;

import java.util.List;

/** NCR 不合格品服务 */
public interface NcrService extends IService<Ncr> {

    /** 创建 NCR（OPEN） */
    Ncr create(NcrCreateRequest request);

    /** 提交评审：OPEN → REVIEWING */
    void review(Long id);

    /** 退回补充：REVIEWING → OPEN（意见必填，存 remark） */
    void reject(Long id, String opinion);

    /** 评审通过：REVIEWING → PROCESSING（处置方式必填） */
    void process(Long id, String disposition, String reviewerId);

    /** 处置完成：PROCESSING → CLOSED。REWORK 必须有复检 PASS 单；关闭后生成返工工序任务 */
    void close(Long id, String result);

    /** 关联复检检验单（REWORK 关闭前必须 PASS） */
    void linkReinspection(Long id, Long inspectionOrderId);

    /** 获取 NCR 详情 */
    Ncr get(Long id);
}
