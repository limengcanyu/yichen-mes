package com.yichen.mes.controller;

import com.yichen.mes.common.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 启动健康检查（M0 验收：一条命令启动后访问 /api/v1/health 返回 OK）
 */
@RestController
@RequestMapping("/api/v1")
public class HealthController {

    @GetMapping("/health")
    public Result<Map<String, Object>> health() {
        return Result.ok(Map.of(
                "status", "UP",
                "service", "yichen-mes",
                "time", LocalDateTime.now().toString()
        ));
    }
}
