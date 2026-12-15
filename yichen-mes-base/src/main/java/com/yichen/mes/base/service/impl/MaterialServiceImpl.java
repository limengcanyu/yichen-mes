package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.base.service.MaterialService;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class MaterialServiceImpl extends ServiceImpl<MaterialMapper, Material> implements MaterialService {

    @Override
    public IPage<Material> search(String keyword, long pageNum, long pageSize) {
        LambdaQueryWrapper<Material> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            // PostgreSQL 的 LIKE 区分大小写，现场习惯小写搜编码，这里统一转小写比较
            String pattern = "%" + keyword.trim().toLowerCase() + "%";
            w.and(q -> q.apply("LOWER(code) LIKE {0}", pattern)
                    .or().apply("LOWER(name) LIKE {0}", pattern)
                    .or().apply("LOWER(spec) LIKE {0}", pattern));
        }
        w.orderByAsc(Material::getCode);
        return page(new Page<>(pageNum, Math.min(pageSize, 200)), w);
    }
}
