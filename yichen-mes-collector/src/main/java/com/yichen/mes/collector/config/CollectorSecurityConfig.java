package com.yichen.mes.collector.config;

import com.yichen.mes.collector.security.CollectorAuthFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * 采集接口走独立的 @Order(1) 过滤链：设备用 HMAC，不走 JWT。
 * 主链（framework/SecurityConfig，@Order 缺省最低）里该路径必须 permitAll，
 * 否则请求会在主链被 401 拦掉、永远进不到这条链 —— 与 ERP 开放平台同一个坑。
 */
@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class CollectorSecurityConfig {

    private final CollectorAuthFilter collectorAuthFilter;

    /**
     * Filter 作为 @Component 会被 Spring Boot 自动注册成全局 Servlet Filter，
     * 那样连管理端 JWT 请求也会被 HMAC 拦。这里显式关掉自动注册，只在上面这条链里生效。
     */
    @Bean
    public FilterRegistrationBean<CollectorAuthFilter> collectorAuthFilterRegistration(CollectorAuthFilter filter) {
        FilterRegistrationBean<CollectorAuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    @Order(1)
    public SecurityFilterChain collectorFilterChain(HttpSecurity http) throws Exception {
        http
                .securityMatcher("/api/v1/openapi/collector/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterBefore(collectorAuthFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
