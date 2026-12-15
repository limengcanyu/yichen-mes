package com.yichen.mes.config;

import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.system.entity.SysUser;
import com.yichen.mes.system.entity.SysUserRole;
import com.yichen.mes.system.mapper.SysUserMapper;
import com.yichen.mes.system.mapper.SysUserRoleMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 启动时初始化默认管理员账号（密码从配置读取，禁止硬编码到仓库）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DataInitializer implements ApplicationRunner {

    private final SysUserMapper userMapper;
    private final SysUserRoleMapper userRoleMapper;
    private final PasswordEncoder passwordEncoder;

    @Value("${yichen.mes.admin.username:admin}")
    private String adminUsername;

    @Value("${yichen.mes.admin.password:}")
    private String adminPassword;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void run(ApplicationArguments args) {
        IgnoreStrategy ignore = IgnoreStrategy.builder().tenantLine(true).build();
        InterceptorIgnoreHelper.handle(ignore);
        try {
            if (userMapper.selectCount(Wrappers.<SysUser>lambdaQuery()
                    .eq(SysUser::getUsername, adminUsername)) > 0) {
                return;
            }
            String password = adminPassword;
            if (password == null || password.isBlank()) {
                // 未配置时生成随机密码并打印一次，提示用户修改
                password = "mes@" + Long.toHexString(System.currentTimeMillis());
                log.warn("未配置 yichen.mes.admin.password，已生成初始密码: {}", password);
            }
            SysUser admin = new SysUser();
            admin.setTenantId(1L);
            admin.setUsername(adminUsername);
            admin.setRealName("系统管理员");
            admin.setPassword(passwordEncoder.encode(password));
            admin.setStatus("ENABLED");
            admin.setVersion(0);
            admin.setDeleted(false);
            admin.setCreatedTime(LocalDateTime.now());
            admin.setUpdatedTime(LocalDateTime.now());
            userMapper.insert(admin);

            // 绑定超级管理员角色
            SysUserRole ur = new SysUserRole();
            ur.setUserId(admin.getId());
            ur.setRoleId(1L);
            ur.setCreatedTime(LocalDateTime.now());
            userRoleMapper.insert(ur);
            log.info("默认管理员已创建: {}", adminUsername);
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }
}
