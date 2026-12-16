package com.yichen.mes.collector.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.collector.crypto.SecretCipher;
import com.yichen.mes.collector.dto.CollectorDeviceRequest;
import com.yichen.mes.collector.dto.DeviceWithSecret;
import com.yichen.mes.collector.entity.CollectorDevice;
import com.yichen.mes.collector.mapper.CollectorDeviceMapper;
import com.yichen.mes.collector.service.CollectorDeviceService;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

@Service
@RequiredArgsConstructor
public class CollectorDeviceServiceImpl extends ServiceImpl<CollectorDeviceMapper, CollectorDevice>
        implements CollectorDeviceService {

    private final SecretCipher secretCipher;

    @Override
    public List<CollectorDevice> listMine() {
        return list(Wrappers.<CollectorDevice>lambdaQuery()
                .eq(CollectorDevice::getTenantId, TenantContext.getTenantId())
                .orderByDesc(CollectorDevice::getId));
    }

    @Override
    public DeviceWithSecret create(CollectorDeviceRequest request) {
        if (request.getEquipmentId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "必须绑定设备");
        }
        CollectorDevice device = new CollectorDevice();
        apply(device, request);
        device.setAppKey(secretCipher.newAppKey());
        String secret = secretCipher.newSecret();
        device.setSecretEnc(secretCipher.encrypt(secret));
        device.setTenantId(TenantContext.getTenantId());
        device.setStatus(StringUtils.hasText(request.getStatus()) ? request.getStatus() : "ENABLED");
        save(device);
        return new DeviceWithSecret(device, device.getAppKey(), secret);
    }

    @Override
    public CollectorDevice update(Long id, CollectorDeviceRequest request) {
        CollectorDevice device = require(id);
        apply(device, request);
        if (StringUtils.hasText(request.getStatus())) {
            device.setStatus(request.getStatus());
        }
        if (StringUtils.hasText(request.getName())) {
            device.setRemark(request.getRemark());
        }
        updateById(device);
        return device;
    }

    @Override
    public DeviceWithSecret resetSecret(Long id) {
        CollectorDevice device = require(id);
        String secret = secretCipher.newSecret();
        device.setSecretEnc(secretCipher.encrypt(secret));
        updateById(device);
        return new DeviceWithSecret(device, device.getAppKey(), secret);
    }

    @Override
    public void changeStatus(Long id, String status) {
        if (!"ENABLED".equals(status) && !"DISABLED".equals(status)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "状态只能是 ENABLED 或 DISABLED");
        }
        CollectorDevice device = require(id);
        device.setStatus(status);
        updateById(device);
    }

    @Override
    public void remove(Long id) {
        require(id);
        removeById(id);
    }

    @Override
    public CollectorDevice findByAppKey(String appKey) {
        // 认证阶段还没有租户上下文，必须跨租户查
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            return getOne(Wrappers.<CollectorDevice>lambdaQuery()
                    .eq(CollectorDevice::getAppKey, appKey)
                    .last("limit 1"), false);
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }

    private CollectorDevice require(Long id) {
        CollectorDevice device = getOne(Wrappers.<CollectorDevice>lambdaQuery()
                .eq(CollectorDevice::getId, id)
                .eq(CollectorDevice::getTenantId, TenantContext.getTenantId()));
        if (device == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备接入配置不存在");
        }
        return device;
    }

    private void apply(CollectorDevice device, CollectorDeviceRequest request) {
        if (request.getEquipmentId() != null) {
            device.setEquipmentId(request.getEquipmentId());
        }
        device.setStationId(request.getStationId());
        device.setBatchSize(request.getBatchSize() == null ? 10 : Math.max(1, request.getBatchSize()));
        device.setFlushSeconds(request.getFlushSeconds() == null ? 60 : Math.max(5, request.getFlushSeconds()));
        if (StringUtils.hasText(request.getName())) {
            device.setDocNo(device.getDocNo() == null ? request.getName() : device.getDocNo());
        }
    }
}
