package com.yichen.mes.openapi.client;

import lombok.Getter;

/**
 * 调用 ERP 开放接口失败。
 * retryable=false 表示参数错误、签名/权限错误、幂等冲突等重试也无法恢复的情况。
 */
@Getter
public class ErpCallException extends RuntimeException {

    private final int code;
    private final boolean retryable;

    public ErpCallException(int code, String message, boolean retryable) {
        super(message);
        this.code = code;
        this.retryable = retryable;
    }
}
