package com.yichen.mes.openapi.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.UUID;

/**
 * ERP 开放平台客户端：负责签名、发送与统一响应解包。
 *
 * 只做传输与错误分类，不含业务语义；业务映射在 {@code outbox} 包里。
 * 不重试：重试策略由 Outbox 投递器统一控制（避免两层重试叠加放大流量）。
 */
@Slf4j
@Component
public class ErpOpenApiClient {

    /** 完工入库（ERP V16 写接口） */
    static final String INBOUND_PATH = "/api/v1/open/v1/inventory/inbound";

    /** 领料出库（ERP V16 写接口） */
    static final String OUTBOUND_PATH = "/api/v1/open/v1/inventory/outbound";

    private final ErpIntegrationProperties properties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public ErpOpenApiClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getTimeoutMs());
        factory.setReadTimeout(properties.getTimeoutMs());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /** 工单完工入库 */
    public StockWriteResponse inbound(StockWriteRequest request) {
        JsonNode data = post(INBOUND_PATH, request);
        if (data == null || data.isNull()) {
            return new StockWriteResponse();
        }
        try {
            return objectMapper.treeToValue(data, StockWriteResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 响应解析失败：" + e.getMessage(), false);
        }
    }

    /** 领料出库 */
    public StockWriteResponse outbound(StockWriteRequest request) {
        JsonNode data = post(OUTBOUND_PATH, request);
        if (data == null || data.isNull()) {
            return new StockWriteResponse();
        }
        try {
            return objectMapper.treeToValue(data, StockWriteResponse.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "ERP 响应解析失败：" + e.getMessage(), false);
        }
    }

    private JsonNode post(String path, Object body) {
        if (!StringUtils.hasText(properties.getAppKey()) || !StringUtils.hasText(properties.getAppSecret())) {
            throw new ErpCallException(-1, "未配置 ERP 开放平台凭据（YICHEN_MES_ERP_APP_KEY/SECRET）", false);
        }
        byte[] payload;
        try {
            payload = objectMapper.writeValueAsBytes(body);
        } catch (Exception e) {
            throw new ErpCallException(-1, "请求体序列化失败：" + e.getMessage(), false);
        }

        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String signature = ErpSignatures.sign(properties.getAppSecret(), "POST", path, "",
                timestamp, nonce, payload);
        String url = baseUrl() + path;

        try {
            ResponseEntity<String> response = restClient.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-App-Key", properties.getAppKey())
                    .header("X-Timestamp", timestamp)
                    .header("X-Nonce", nonce)
                    .header("X-Signature", signature)
                    .body(payload)
                    .retrieve()
                    .toEntity(String.class);
            return unwrap(response.getBody());
        } catch (RestClientResponseException e) {
            JsonNode node = tryParse(e.getResponseBodyAsString());
            int code = node != null && node.hasNonNull("code") ? node.get("code").asInt() : e.getStatusCode().value();
            String message = node != null && node.hasNonNull("message")
                    ? node.get("message").asText()
                    : e.getStatusText();
            throw new ErpCallException(code, "ERP 返回错误：" + message,
                    e.getStatusCode().is5xxServerError() || retryableCode(code));
        } catch (ResourceAccessException e) {
            throw new ErpCallException(-1, "无法连接 ERP（" + url + "）：" + e.getMessage(), true);
        } catch (RestClientException e) {
            throw new ErpCallException(-1, "调用 ERP 失败：" + e.getMessage(), true);
        }
    }

    /** 解包 {code, message, data}，code != 0 抛错 */
    private JsonNode unwrap(String body) {
        JsonNode node = tryParse(body);
        if (node == null) {
            throw new ErpCallException(-1, "ERP 响应非 JSON：" + abbreviate(body), false);
        }
        int code = node.path("code").asInt(-1);
        if (code != 0) {
            throw new ErpCallException(code, "ERP 业务错误：" + node.path("message").asText(""),
                    retryableCode(code));
        }
        return node.get("data");
    }

    private JsonNode tryParse(String body) {
        if (!StringUtils.hasText(body)) {
            return null;
        }
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 业务码可重试判定（HTTP 状态码另行判断）：
     * - 40002：相同幂等键正在处理中，稍后重试即可；
     * - 10005：ERP 系统内部错误，通常是瞬时问题。
     * 其余（10001 参数错误、30001 库存不足、40001 幂等冲突等）重试无意义。
     * 注意：业务码是五位数字，不能与 HTTP 状态码比较大小。
     */
    private boolean retryableCode(int code) {
        return code == 40002 || code == 10005;
    }

    private String baseUrl() {
        String url = properties.getBaseUrl() == null ? "" : properties.getBaseUrl().trim();
        if (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private String abbreviate(String body) {
        if (body == null) {
            return "";
        }
        return body.length() <= 200 ? body : body.substring(0, 200) + "...";
    }
}
