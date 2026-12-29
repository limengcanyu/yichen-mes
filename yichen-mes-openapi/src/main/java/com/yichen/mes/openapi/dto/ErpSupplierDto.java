package com.yichen.mes.openapi.dto;

import lombok.Data;

/**
 * ERP 供应商简表（M118，对应 ERP {@code GET /open/v1/base/suppliers} 的 records 元素）。
 *
 * <p>只读投影：MES 不建供应商镜像（设计 D2），工序页下拉每次按关键词实时拉。
 * 只取展示与保存需要的字段，其余 ERP 字段不映射。
 */
@Data
public class ErpSupplierDto {

    private Long id;

    private String code;

    private String name;

    private String contact;

    private String phone;

    private String status;
}
