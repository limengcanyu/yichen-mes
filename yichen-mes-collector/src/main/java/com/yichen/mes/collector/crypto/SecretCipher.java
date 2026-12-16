package com.yichen.mes.collector.crypto;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 设备密钥的对称加密（AES-GCM）。
 * 为什么不能哈希：HMAC 校验需要原文，哈希后无法还原。
 * 主密钥来自 YICHEN_MES_COLLECTOR_MASTER_SECRET，缺省用开发默认值（生产必须改，换了要重置全部设备密钥）。
 */
@Slf4j
@Component
public class SecretCipher {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public SecretCipher(@Value("${yichen.mes.collector.master-secret:yichen-mes-dev-collector-master}")
                        String masterSecret) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(masterSecret.getBytes(StandardCharsets.UTF_8));
            this.key = new SecretKeySpec(digest, "AES");
        } catch (Exception e) {
            throw new IllegalStateException("采集密钥初始化失败", e);
        }
        if ("yichen-mes-dev-collector-master".equals(masterSecret)) {
            log.warn("采集网关使用默认主密钥，生产务必设置 YICHEN_MES_COLLECTOR_MASTER_SECRET");
        }
    }

    public String encrypt(String plain) {
        try {
            byte[] iv = new byte[IV_LENGTH];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] cipherText = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + cipherText.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(cipherText, 0, out, iv.length, cipherText.length);
            return Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "设备密钥加密失败");
        }
    }

    public String decrypt(String encoded) {
        try {
            byte[] all = Base64.getDecoder().decode(encoded);
            byte[] iv = new byte[IV_LENGTH];
            System.arraycopy(all, 0, iv, 0, IV_LENGTH);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] plain = cipher.doFinal(all, IV_LENGTH, all.length - IV_LENGTH);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "设备密钥解密失败（主密钥可能已更换）");
        }
    }

    /** 生成随机秘钥串（32 字节 Base64URL） */
    public String newSecret() {
        byte[] buf = new byte[32];
        random.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    /** 生成 appKey：COLK + 24 位十六进制 */
    public String newAppKey() {
        byte[] buf = new byte[12];
        random.nextBytes(buf);
        StringBuilder sb = new StringBuilder("COLK");
        for (byte b : buf) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
