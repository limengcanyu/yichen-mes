package com.yichen.mes.collector.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.collector.crypto.SecretCipher;
import com.yichen.mes.collector.entity.CollectorDevice;
import com.yichen.mes.collector.service.CollectorDeviceService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 设备 HMAC 认证。签名串 = timestamp + "\n" + nonce + "\n" + body，
 * 换行参与签名，可同时防篡改与防参数重排歧义。
 * 每个请求结束必须清租户上下文，否则线程复用会把租户带到下一个请求。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CollectorAuthFilter extends OncePerRequestFilter {

    public static final String ATTR_DEVICE = "collectorDevice";
    private static final long WINDOW_MILLIS = 5 * 60 * 1000L;

    private final CollectorDeviceService deviceService;
    private final SecretCipher secretCipher;
    private final NonceCache nonceCache;
    private final ObjectMapper objectMapper;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        CachedBodyRequest cached = new CachedBodyRequest(request, request.getInputStream().readAllBytes());
        String appKey = request.getHeader("X-Collector-Key");
        String timestamp = request.getHeader("X-Collector-Timestamp");
        String nonce = request.getHeader("X-Collector-Nonce");
        String sign = request.getHeader("X-Collector-Sign");

        if (isBlank(appKey) || isBlank(timestamp) || isBlank(nonce) || isBlank(sign)) {
            reject(response, "缺少 X-Collector-Key/Timestamp/Nonce/Sign");
            return;
        }
        CollectorDevice device = deviceService.findByAppKey(appKey);
        if (device == null) {
            reject(response, "设备未注册");
            return;
        }
        if (!"ENABLED".equals(device.getStatus())) {
            reject(response, "设备已停用");
            return;
        }
        long ts;
        try {
            ts = Long.parseLong(timestamp);
        } catch (NumberFormatException e) {
            reject(response, "时间戳必须是毫秒数");
            return;
        }
        if (Math.abs(System.currentTimeMillis() - ts) > WINDOW_MILLIS) {
            reject(response, "时间戳超出 ±5 分钟窗口");
            return;
        }
        if (!nonceCache.tryUse(appKey + ":" + nonce)) {
            reject(response, "nonce 重放");
            return;
        }

        String expected;
        try {
            expected = hmac(secretCipher.decrypt(device.getSecretEnc()),
                    timestamp + "\n" + nonce + "\n" + new String(cached.getBody(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            reject(response, "签名计算失败");
            return;
        }
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                sign.toLowerCase().getBytes(StandardCharsets.UTF_8))) {
            reject(response, "签名不匹配");
            return;
        }

        TenantContext.setTenantId(device.getTenantId());
        request.setAttribute(ATTR_DEVICE, device);
        try {
            chain.doFilter(cached, response);
        } finally {
            TenantContext.clear();
        }
    }

    private String hmac(String secret, String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }

    private void reject(HttpServletResponse response, String message) throws IOException {
        response.setStatus(200);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(
                Result.fail(ErrorCode.COLLECTOR_AUTH_FAILED.getCode(), message)));
    }

    private boolean isBlank(String v) {
        return v == null || v.isBlank();
    }

    /** 供设备侧自测：给定密钥与请求要素算签名 */
    public static String sign(String secret, String timestamp, String nonce, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(
                (timestamp + "\n" + nonce + "\n" + body).getBytes(StandardCharsets.UTF_8)));
    }

    /** 预留：Base64 变体（部分老 PLC 网关只支持 Base64） */
    public static String signBase64(String secret, String timestamp, String nonce, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal(
                (timestamp + "\n" + nonce + "\n" + body).getBytes(StandardCharsets.UTF_8)));
    }
}
