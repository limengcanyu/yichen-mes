package com.yichen.mes.execution.support;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 序列号清单解析与拼接（M66）。
 *
 * <p>与 ERP {@code com.yichen.common.util.SerialNos} 保持同一口径：逗号、分号、顿号、换行、制表都当分隔符——
 * 用户从 Excel 复制一列粘进来（换行）、从 ERP 页面对比着抄（逗号）、键盘手敲（分号）都要能认。
 *
 * <p>不在这里做「个数是否等于完工数量」的判断：那是业务规则，放在 {@link SerialGuard}；
 * 这里只负责「把一串脏字符变成干净的号列表」。
 */
public final class SerialNos {

    /** 单号上限：与 ERP {@code BATCH_MAX_LENGTH}（inv_stock.batch_no）一致 */
    public static final int MAX_LENGTH = 64;

    private static final String SEPARATOR_REGEX = "[\\s,;，；、]+";

    private SerialNos() {
    }

    /**
     * 解析成序列号列表，保持输入顺序、去掉首尾空白与空项。
     *
     * <p><b>不去重</b>：重复是错误，要在校验里报「序列号 X 重复出现」，
     * 这里悄悄去重会让「填了 3 个但其中两个一样」变成「只填了 2 个」，用户看不懂为什么数量不对。
     */
    public static List<String> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String part : raw.split(SEPARATOR_REGEX)) {
            String s = part.trim();
            if (!s.isEmpty()) {
                result.add(s);
            }
        }
        return result;
    }

    /** 拼接成逗号分隔串（送 outbox 用）；空列表返回 null，让 payload 里不出现空字符串字段 */
    public static String join(List<String> serialNos) {
        if (serialNos == null || serialNos.isEmpty()) {
            return null;
        }
        return String.join(",", serialNos);
    }

    /** 找出重复出现的号（保持首次出现顺序），用于错误文案 */
    public static List<String> duplicates(List<String> serialNos) {
        Set<String> seen = new LinkedHashSet<>();
        Set<String> dup = new LinkedHashSet<>();
        for (String s : serialNos) {
            if (!seen.add(s)) {
                dup.add(s);
            }
        }
        return new ArrayList<>(dup);
    }
}
