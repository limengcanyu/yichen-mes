package com.yichen.mes.collector.poll;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 协议分发：新增协议只要多一个 {@link CollectorProtocolClient} Bean */
@Slf4j
@Component
public class ProtocolRegistry {

    private final Map<String, CollectorProtocolClient> clients = new LinkedHashMap<>();

    public ProtocolRegistry(List<CollectorProtocolClient> beans) {
        for (CollectorProtocolClient client : beans) {
            clients.put(client.protocol().toUpperCase(), client);
        }
        log.info("采集协议已注册：{}", clients.keySet());
    }

    public CollectorProtocolClient require(String protocol) {
        CollectorProtocolClient client = protocol == null ? null : clients.get(protocol.toUpperCase());
        if (client == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "不支持的采集协议：" + protocol + "（已注册 " + clients.keySet() + "）");
        }
        return client;
    }
}
