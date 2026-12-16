package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.entity.Routing;

public interface RoutingService extends IService<Routing> {

    /** 产品的生效工艺路线，没有返回 null（多级展开给自制件找路线用） */
    Routing findActiveByProduct(Long productMaterialId);
}
