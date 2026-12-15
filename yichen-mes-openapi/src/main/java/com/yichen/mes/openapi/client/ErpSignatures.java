package com.yichen.mes.openapi.client;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * ERP 开放平台签名算法（与 yichen-erp OpenApiSignatureFilter 保持一致）。
 *
 * 签名串 = METHOD \n PATH \n CANONICAL_QUERY \n TIMESTAMP \n NONCE \n SHA256(BODY)
 * 其中 SHA256/HMAC 输出均为十六进制小写；时间戳为毫秒。
 * PATH 必须包含 /api/v1 前缀，且不要与 base-url 重复拼接。
 */
public final class ErpSignatures {

    private ErpSignatures() {
    }

    public static String sha256Hex(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    public static String hmacSha256Hex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 不可用", e);
        }
    }

    public static String stringToSign(String method, String path, String canonicalQuery,
                                      String timestamp, String nonce, byte[] body) {
        return method + "\n"
                + path + "\n"
                + canonicalQuery + "\n"
                + timestamp + "\n"
                + nonce + "\n"
                + sha256Hex(body);
    }

    public static String sign(String secret, String method, String path, String canonicalQuery,
                              String timestamp, String nonce, byte[] body) {
        return hmacSha256Hex(secret, stringToSign(method, path, canonicalQuery, timestamp, nonce, body));
    }
}
