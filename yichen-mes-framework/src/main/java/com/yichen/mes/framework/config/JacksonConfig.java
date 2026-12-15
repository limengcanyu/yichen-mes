package com.yichen.mes.framework.config;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;

/**
 * Jackson 全局配置：超出 JS 安全整数范围的 Long 以字符串序列化。
 *
 * 雪花 ID 约 2.1e18，超过 Number.MAX_SAFE_INTEGER(9007199254740991)，前端 JSON.parse 会静默丢精度
 * （2132781514012794882 变成 2132781514012795000），导致按 ID 查改命中错误记录。
 * 但不能无脑全转字符串：分页 total、version、数量等小整数转成字符串会让
 * Element Plus 的 :total="number" 收到 string，出现 prop 类型告警且翻页计算失效。
 * 因此按值域区分：安全范围内仍输出数字，超出范围才输出字符串。
 * 反序列化无需处理，Jackson 会把字符串转回 Long。
 */
@Configuration
public class JacksonConfig {

    private static final long MAX_SAFE_INTEGER = 9007199254740991L;

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer longToStringCustomizer() {
        return builder -> builder
                .serializerByType(Long.class, SafeLongSerializer.INSTANCE)
                .serializerByType(Long.TYPE, SafeLongSerializer.INSTANCE);
    }

    static final class SafeLongSerializer extends StdSerializer<Long> {

        static final SafeLongSerializer INSTANCE = new SafeLongSerializer();

        private SafeLongSerializer() {
            super(Long.class);
        }

        @Override
        public void serialize(Long value, JsonGenerator gen, SerializerProvider provider) throws IOException {
            if (value > MAX_SAFE_INTEGER || value < -MAX_SAFE_INTEGER) {
                gen.writeString(value.toString());
            } else {
                gen.writeNumber(value);
            }
        }
    }
}
