package com.yichen.mes.collector.security;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * nonce 防重放（1 期进程内实现）。
 * MES 目前没有 Redis 依赖，单实例够用；多实例部署必须换成 Redis（SETNX + TTL），
 * 否则重放请求可能落到另一台实例上。窗口与签名时间窗对齐（5 分钟）。
 */
@Component
public class NonceCache {

    private static final long WINDOW_MILLIS = 5 * 60 * 1000L;
    private static final int MAX_ENTRIES = 20_000;

    private final Map<String, Long> seen = new LinkedHashMap<>(1024, 0.75f, false);

    /** @return true 表示这个 nonce 是新的（首次出现） */
    public synchronized boolean tryUse(String key) {
        long now = Instant.now().toEpochMilli();
        seen.entrySet().removeIf(e -> now - e.getValue() > WINDOW_MILLIS);
        if (seen.containsKey(key)) {
            return false;
        }
        if (seen.size() >= MAX_ENTRIES) {
            seen.entrySet().removeIf(e -> now - e.getValue() > WINDOW_MILLIS);
            if (seen.size() >= MAX_ENTRIES) {
                seen.clear();
            }
        }
        seen.put(key, now);
        return true;
    }
}
