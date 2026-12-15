package com.yichen.mes.system.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.system.entity.SysUser;

public interface SysUserService extends IService<SysUser> {

    /** 按用户名查询（用于登录） */
    SysUser getByUsername(String username);
}
