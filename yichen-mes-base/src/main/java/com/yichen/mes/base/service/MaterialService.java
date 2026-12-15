package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.entity.Material;

/**
 * 物料缓存查询：只读，写入只允许由 ERP 同步任务完成。
 */
public interface MaterialService extends IService<Material> {

    IPage<Material> search(String keyword, long pageNum, long pageSize);
}
