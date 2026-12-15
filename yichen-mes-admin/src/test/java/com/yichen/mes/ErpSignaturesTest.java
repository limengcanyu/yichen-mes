package com.yichen.mes;

import com.yichen.mes.openapi.client.ErpSignatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * 签名算法单元测试：用公开标准向量锁定 SHA-256 / HMAC-SHA256，
 * 再锁定签名串的拼接格式（与 ERP OpenApiSignatureFilter 对齐）。
 */
class ErpSignaturesTest {

    @Test
    @DisplayName("SHA-256 与 HMAC-SHA256 对齐标准向量")
    void hashVectors() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                ErpSignatures.sha256Hex("abc".getBytes(StandardCharsets.UTF_8)));
        assertEquals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8",
                ErpSignatures.hmacSha256Hex("key", "The quick brown fox jumps over the lazy dog"));
    }

    @Test
    @DisplayName("签名串为 METHOD\\nPATH\\nQUERY\\nTS\\nNONCE\\nSHA256(BODY)")
    void stringToSignFormat() {
        byte[] body = "{\"idempotencyKey\":\"WO:WO1:FIN\"}".getBytes(StandardCharsets.UTF_8);
        String expected = "POST\n/api/v1/open/v1/inventory/inbound\n\n1700000000000\nnonce123\n"
                + ErpSignatures.sha256Hex(body);
        assertEquals(expected, ErpSignatures.stringToSign("POST",
                "/api/v1/open/v1/inventory/inbound", "", "1700000000000", "nonce123", body));
    }

    @Test
    @DisplayName("请求体变化会改变签名，避免篡改")
    void bodyAffectsSignature() {
        String ts = "1700000000000";
        String nonce = "nonce123";
        String a = ErpSignatures.sign("secret", "POST", "/api/v1/open/v1/inventory/inbound", "", ts, nonce,
                "{\"quantity\":10}".getBytes(StandardCharsets.UTF_8));
        String b = ErpSignatures.sign("secret", "POST", "/api/v1/open/v1/inventory/inbound", "", ts, nonce,
                "{\"quantity\":11}".getBytes(StandardCharsets.UTF_8));
        assertNotEquals(a, b);
        assertEquals(64, a.length());
    }
}
