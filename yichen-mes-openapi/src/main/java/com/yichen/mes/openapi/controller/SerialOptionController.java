package com.yichen.mes.openapi.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.dto.ErpSerialDto;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 可选序列号代理（M67）：前端不直连 ERP，ERP 的 appKey/secret 只在服务端（与库存、成本同一条路）。
 *
 * <p>权限给「领料」与「批次追溯」两个入口共用：选号弹窗在发料/退料/报废页，追溯页也要看号清单。
 */
@RestController
@RequestMapping("/api/v1/base/serials")
@RequiredArgsConstructor
public class SerialOptionController {

    private final ErpOpenApiClient client;

    @GetMapping("/available")
    @PreAuthorize("hasAnyAuthority('exe:material:issue','tra:batch')")
    public Result<List<ErpSerialDto>> available(@RequestParam Long materialId,
                                                @RequestParam(required = false) Long warehouseId,
                                                @RequestParam(required = false) String keyword) {
        return Result.ok(client.fetchSerials(materialId, warehouseId, keyword));
    }
}
