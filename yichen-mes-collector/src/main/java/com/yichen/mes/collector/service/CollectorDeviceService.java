package com.yichen.mes.collector.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.collector.dto.CollectorDeviceRequest;
import com.yichen.mes.collector.dto.DeviceWithSecret;
import com.yichen.mes.collector.entity.CollectorDevice;

import java.util.List;

/** 设备接入凭据管理（md_collector_device 在租户忽略清单里，必须显式按 tenant_id 过滤） */
public interface CollectorDeviceService extends IService<CollectorDevice> {

    /** 管理端列表（当前租户） */
    List<CollectorDevice> listMine();

    /** 新建并返回一次性明文密钥 */
    DeviceWithSecret create(CollectorDeviceRequest request);

    /** 修改接入配置（不含密钥） */
    CollectorDevice update(Long id, CollectorDeviceRequest request);

    /** 重置密钥，返回一次性明文 */
    DeviceWithSecret resetSecret(Long id);

    /** 启停 */
    void changeStatus(Long id, String status);

    /** 删除（逻辑删） */
    void remove(Long id);

    /** 认证阶段按 appKey 跨租户查（无租户上下文） */
    CollectorDevice findByAppKey(String appKey);
}
