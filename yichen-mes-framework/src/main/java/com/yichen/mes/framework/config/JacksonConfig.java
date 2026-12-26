package com.yichen.mes.framework.config;

import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Jackson 全局配置：所有 Long 一律以字符串序列化（与 yichen-erp 完全一致）。
 *
 * <p>为什么必须一律字符串：雪花 ID 约 2.1e18，超过 Number.MAX_SAFE_INTEGER(9007199254740991)，
 * 前端 JSON.parse 会静默丢精度（…882 变成 …000），按 ID 查改命中错误记录。
 *
 * <p>为什么不能「小整数仍输出数字」（本类 M68 之前的行为）：那会让同一个 {@code id} 字段
 * 在运行时有<b>两种类型</b>——雪花 id 是 string，Flyway 种子行（如 {@code sys_role.id=1}）是 number。
 * 前端 api 层不可能用一套类型描述它，写 {@code id: number} 对种子行成立、对业务单据静默失准，
 * 且任何 {@code row.id === 1} 之类的判断在两种数据上结论相反。
 *
 * <p>改成一律字符串后需要确认的三类字段（均已核对）：
 * <ul>
 *   <li>{@code BaseEntity.version} 是 {@code Integer}，不经过本序列化器，乐观锁不受影响；</li>
 *   <li>金额与数量是 {@code BigDecimal}，同样不受影响；</li>
 *   <li>MyBatis-Plus 分页 {@code total/current/size/pages} 是 {@code long}，会变成字符串，
 *       前端在赋值处统一 {@code Number(data.total)}（M68 已把两处裸赋值补上）。</li>
 * </ul>
 */
@Configuration
public class JacksonConfig {

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer longToStringCustomizer() {
        return builder -> builder
                .serializerByType(Long.class, ToStringSerializer.instance)
                .serializerByType(Long.TYPE, ToStringSerializer.instance);
    }
}
