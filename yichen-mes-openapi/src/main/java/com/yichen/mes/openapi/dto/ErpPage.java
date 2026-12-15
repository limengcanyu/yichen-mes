package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * ERP 开放平台分页结构（OpenPage）。
 * 注意 ERP 全局把 Long 序列化成字符串，Jackson 会自动把 "12" 转回 long，无需手工处理。
 */
@Data
public class ErpPage<T> {

    private List<T> records = new ArrayList<>();

    private long total;

    private long pageNum;

    private long pageSize;
}
