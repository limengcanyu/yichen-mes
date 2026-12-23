package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.entity.CheckTemplate;

import java.util.List;

/**
 * 设备点检模板（M39）：模板 + 项目整单维护；停用后不能再生成点检单。
 */
public interface CheckTemplateService extends IService<CheckTemplate> {

    IPage<CheckTemplate> page(long pageNum, long pageSize, Long equipmentId, String status, String keyword);

    /** 详情：带项目（按 seq 升序）与设备编码/名称 */
    CheckTemplate detail(Long id);

    CheckTemplate create(CheckTemplate template);

    /** 整单替换项目：旧行逻辑删除、新行按 seq 写入（已生成的点检单不受影响，取的是快照） */
    void update(Long id, CheckTemplate template);

    void delete(Long id);

    /** 某设备「启用中」的模板（生成点检单时的下拉） */
    List<CheckTemplate> enabledList(Long equipmentId);
}
