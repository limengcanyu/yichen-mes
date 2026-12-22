package com.yichen.mes.collector.poll;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.api.identity.AnonymousProvider;
import org.eclipse.milo.opcua.sdk.client.api.identity.IdentityProvider;
import org.eclipse.milo.opcua.sdk.client.api.identity.UsernameProvider;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * OPC-UA 会话池：按通道复用 {@link OpcUaClient}。
 *
 * <p>为什么必须复用：OPC-UA 建连要走 TCP → Hello → OpenSecureChannel → CreateSession → ActivateSession，
 * 每 5 秒轮询都建一遍会把 PLC 的 session 数打满（S7-1500 默认上限 32）；Modbus 短连接没有这个问题。
 *
 * <p>失效策略：配置变了 / 读失败 / 通道删除或停用 / 空闲超 10 分钟，都关掉旧连接，下次 poll 自动重建。
 * 会话被设备踢掉（BadSessionClosed）很常见，靠上层「重建 + 本 poll 内重试一次」自愈。
 */
@Slf4j
@Component
public class OpcUaConnectionPool {

    private static final long IDLE_TTL_MS = 10 * 60 * 1000L;

    private final Map<Long, Entry> entries = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;

    public OpcUaConnectionPool(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    private static final class Entry {
        final OpcUaClient client;
        final String configKey;
        volatile long lastUsedAt = System.currentTimeMillis();

        Entry(OpcUaClient client, String configKey) {
            this.client = client;
            this.configKey = configKey;
        }
    }

    public OpcUaClient acquire(ChannelConfig cfg) throws Exception {
        Long channelId = cfg.channelId();
        if (channelId == null) {
            throw new IllegalStateException("OPC-UA 通道缺少 channelId，无法复用会话");
        }
        String key = configKey(cfg);
        Entry current = entries.get(channelId);
        if (current != null && current.configKey.equals(key)) {
            current.lastUsedAt = System.currentTimeMillis();
            return current.client;
        }
        synchronized (this) {
            current = entries.get(channelId);
            if (current != null && current.configKey.equals(key)) {
                current.lastUsedAt = System.currentTimeMillis();
                return current.client;
            }
            if (current != null) {
                close(channelId, current);
            }
            String endpointUrl = endpointUrl(cfg);
            long requestTimeout = cfg.timeoutMs() == null ? 2000 : cfg.timeoutMs();
            // 会话要比轮询周期活得久：至少 120s，且给到超时的 20 倍
            long sessionTimeout = Math.max(120_000L, requestTimeout * 20);
            IdentityProvider identity = identityOf(cfg.secret());
            OpcUaClient client = OpcUaClient.create(
                    endpointUrl,
                    endpoints -> endpoints.stream()
                            .filter(e -> SecurityPolicy.None.getUri().equals(e.getSecurityPolicyUri()))
                            .filter(e -> MessageSecurityMode.None == e.getSecurityMode())
                            .findFirst(),
                    builder -> builder
                            .setApplicationName(LocalizedText.english("yichen-mes-collector"))
                            .setApplicationUri("urn:yichen:mes:collector")
                            .setRequestTimeout(UInteger.valueOf(requestTimeout))
                            .setSessionTimeout(UInteger.valueOf(sessionTimeout))
                            .setIdentityProvider(identity)
                            .build());
            try {
                client.connect().get(Math.max(5000L, requestTimeout * 3), TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                safeDisconnect(client);
                throw e;
            }
            entries.put(channelId, new Entry(client, key));
            log.info("OPC-UA 连接已建立：channel={} endpoint={}", channelId, endpointUrl);
            return client;
        }
    }

    /** 关掉某个通道的连接（删除/停用/配置变更/读失败时调用），重复调用幂等 */
    public void invalidate(Long channelId) {
        if (channelId == null) {
            return;
        }
        Entry entry = entries.remove(channelId);
        if (entry != null) {
            close(channelId, entry);
        }
    }

    /** 回收长时间没被扫到的连接；保留 keepChannelId 这一条（本轮正在用） */
    public void closeIdleExcept(Long keepChannelId) {
        long now = System.currentTimeMillis();
        for (Map.Entry<Long, Entry> e : entries.entrySet()) {
            if (e.getKey().equals(keepChannelId)) {
                continue;
            }
            if (now - e.getValue().lastUsedAt > IDLE_TTL_MS) {
                if (entries.remove(e.getKey(), e.getValue())) {
                    close(e.getKey(), e.getValue());
                }
            }
        }
    }

    /** 测试与运维观测用 */
    public int size() {
        return entries.size();
    }

    @PreDestroy
    public void closeAll() {
        for (Long id : entries.keySet()) {
            invalidate(id);
        }
    }

    // ------------------------------------------------------------------ 内部

    private void close(Long channelId, Entry entry) {
        log.info("OPC-UA 连接关闭：channel={} endpoint={}", channelId, entry.configKey);
        safeDisconnect(entry.client);
    }

    private void safeDisconnect(OpcUaClient client) {
        if (client == null) {
            return;
        }
        try {
            client.disconnect().get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("OPC-UA 断开时忽略异常：{}", e.getMessage());
        }
        try {
            client.getStackClient().disconnect().get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("OPC-UA 栈断开时忽略异常：{}", e.getMessage());
        }
    }

    private String endpointUrl(ChannelConfig cfg) {
        String host = cfg.host() == null ? "" : cfg.host().trim();
        int port = cfg.port() == null ? 4840 : cfg.port();
        String url = "opc.tcp://" + host + ":" + port;
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private String configKey(ChannelConfig cfg) {
        return endpointUrl(cfg) + "|" + (cfg.secret() == null ? "" : Integer.toHexString(cfg.secret().hashCode()))
                + "|" + cfg.timeoutMs();
    }

    /**
     * 凭据 JSON：{"user":"ops","password":"..."}；空 = 匿名。
     * 保存时由 {@code CollectorChannelServiceImpl} 校验过格式，这里仍兜底成匿名而不是炸掉整条通道。
     */
    private IdentityProvider identityOf(String secret) {
        if (secret == null || secret.isBlank()) {
            return new AnonymousProvider();
        }
        try {
            JsonNode node = objectMapper.readTree(secret);
            String user = node.path("user").asText(null);
            String password = node.path("password").asText("");
            if (user == null || user.isBlank()) {
                return new AnonymousProvider();
            }
            return new UsernameProvider(user, password);
        } catch (Exception e) {
            log.warn("OPC-UA 凭据解析失败，按匿名连接：{}", e.getMessage());
            return new AnonymousProvider();
        }
    }
}
