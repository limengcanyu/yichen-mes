package com.yichen.mes.collector.dto;

import com.yichen.mes.collector.entity.CollectorDevice;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 新建/重置密钥的返回：明文密钥只出现这一次 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DeviceWithSecret {

    private CollectorDevice device;

    private String appKey;

    private String secret;
}
