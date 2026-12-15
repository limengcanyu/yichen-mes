package com.yichen.mes.system.service.impl;

import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.system.entity.SysUser;
import com.yichen.mes.system.mapper.SysUserMapper;
import com.yichen.mes.system.service.SysUserService;
import org.springframework.stereotype.Service;

@Service
public class SysUserServiceImpl extends ServiceImpl<SysUserMapper, SysUser> implements SysUserService {

    @Override
    public SysUser getByUsername(String username) {
        // 登录时无租户上下文，临时忽略租户拦截查询用户
        IgnoreStrategy ignore = IgnoreStrategy.builder().tenantLine(true).build();
        InterceptorIgnoreHelper.handle(ignore);
        try {
            return baseMapper.selectByUsername(username);
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }
}
