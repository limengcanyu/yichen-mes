package com.yichen.mes.execution.support;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.MaterialReturnLine;
import com.yichen.mes.execution.entity.MaterialScrapLine;
import com.yichen.mes.execution.mapper.MaterialReturnLineMapper;
import com.yichen.mes.execution.mapper.MaterialScrapLineMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 领料/退料/报废的序列号口径（M67）。
 *
 * <p>一个事实只在一处判断（设计 D7）：这里只做**格式、个数、归属**三件事，
 * 「这个号在不在库、能不能出」交给 ERP 出库时拦——MES 没有序列号库存（D2），
 * 预校验只能靠远程调用，而发料是事务内动作，两次远程调用会出现「校验通过、出库失败」的窗口。
 *
 * <p>与 M66 的 {@code WorkOrderSerialService} 的分工：那个管**产出端**（完工给号，号要全新），
 * 这里管**投入端**（发料给号，号要属于已领且未退未废的那批）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SerialIssueSupport {

    public static final String TRACKING_SERIAL = "SERIAL";

    private final MaterialMapper materialMapper;
    private final MaterialReturnLineMapper returnLineMapper;
    private final MaterialScrapLineMapper scrapLineMapper;

    /**
     * 物料追踪方式；镜像缺失返回 null（与 M66 同口径：查不到不当成 SERIAL，也不阻断）。
     *
     * <p><b>入参是 ERP 物料 id</b>（MES 全局用 {@code erp_material_id} 对齐 ERP），
     * 不是 {@code md_material} 的本地主键——按主键查会「查得到就错、查不到就放行」，
     * 这种 bug 在测试里最难看出来（坑见 M67 设计 §2）。
     */
    public String trackingOf(Long erpMaterialId) {
        if (erpMaterialId == null) {
            return null;
        }
        Material material = materialMapper.selectOne(Wrappers.<Material>lambdaQuery()
                .eq(Material::getErpMaterialId, erpMaterialId)
                .last("LIMIT 1"));
        return material == null ? null : material.getTracking();
    }

    public boolean isSerialManaged(Long materialId) {
        return TRACKING_SERIAL.equals(trackingOf(materialId));
    }

    /**
     * 发料行落库前的序列号收口。
     *
     * @return 归一化后的逗号串；非序列号物料返回 null（传了号只记 warn 不阻断，与 ERP 一致）
     */
    public String normalizeForIssue(Long materialId, String materialCode, String rawSerialNos) {
        List<String> parsed = SerialNos.parse(rawSerialNos);
        String tracking = trackingOf(materialId);
        if (!TRACKING_SERIAL.equals(tracking)) {
            if (!parsed.isEmpty()) {
                log.warn("物料 {} 的追踪方式为 {}，忽略发料行传入的 {} 个序列号",
                        StringUtils.hasText(materialCode) ? materialCode : materialId,
                        tracking == null ? "未知（镜像缺失）" : tracking, parsed.size());
            }
            return null;
        }
        if (parsed.isEmpty()) {
            throw new BusinessException(ErrorCode.SERIAL_REQUIRED,
                    "物料「" + label(materialId, materialCode) + "」按序列号管理，必须逐件指定序列号");
        }
        assertFormat(parsed);
        return SerialNos.join(parsed);
    }

    /**
     * 退料/报废的按号校验：号必须来自「该领料行已领、且未被退/废过」的池，
     * 并且本行这次给的数量必须与号数一致。
     *
     * <p>为什么必须校验「已领的号」：退一个没领过的号等于凭空造一件库存回 ERP（Q5）；
     * 报废一个没领过的号则是平白记一笔消耗，成本与实际都不对。
     *
     * @param usedInThisDoc 并入本次请求内的占用（同一张单里一号只能报一次）
     * @return 归一化后的逗号串
     */
    public String resolveForWriteOff(MaterialIssueLine issueLine, String rawSerialNos,
                                     Set<String> usedInThisDoc, String action) {
        List<String> parsed = SerialNos.parse(rawSerialNos);
        String code = label(issueLine.getMaterialId(), issueLine.getMaterialCode());
        if (!isSerialManaged(issueLine.getMaterialId())) {
            if (!parsed.isEmpty()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "物料「" + code + "」不按序列号管理，不要指定序列号");
            }
            return null;
        }
        if (parsed.isEmpty()) {
            throw new BusinessException(ErrorCode.SERIAL_REQUIRED,
                    "物料「" + code + "」按序列号管理，" + action + "必须逐件指定序列号");
        }
        assertFormat(parsed);

        Set<String> owned = new LinkedHashSet<>(SerialNos.parse(issueLine.getSerialNos()));
        if (owned.isEmpty()) {
            // M67 之前发的料没有记号：不能猜「哪几件」，只能让用户回去核对后重新发料
            throw new BusinessException(ErrorCode.SERIAL_INVALID,
                    "物料「" + code + "」所在领料行没有登记序列号（M67 之前发的料），"
                            + "无法按号" + action + "；请先红冲该领料单再重新发料选号");
        }
        owned.removeAll(returnedSerials(issueLine.getId()));
        owned.removeAll(scrappedSerials(issueLine.getId()));
        for (String serialNo : parsed) {
            if (!owned.contains(serialNo)) {
                throw new BusinessException(ErrorCode.SERIAL_INVALID,
                        "序列号「" + serialNo + "」不在物料「" + code + "」该领料行可" + action
                                + "的号里（已退或已报废的号不能再动）");
            }
            if (!usedInThisDoc.add(serialNo)) {
                throw new BusinessException(ErrorCode.SERIAL_DUPLICATED,
                        "序列号「" + serialNo + "」在本单内重复出现");
            }
        }
        return SerialNos.join(parsed);
    }

    /** 号码数与业务数量的一致性：序列号物料「件就是数」，两者不等一定是用户填错或串了行 */
    public void assertCountMatch(List<String> parsed, BigDecimal qty, String code) {
        BigDecimal count = BigDecimal.valueOf(parsed.size());
        if (qty == null || qty.compareTo(count) != 0) {
            throw new BusinessException(ErrorCode.SERIAL_QTY_MISMATCH,
                    "物料「" + code + "」按序列号管理：给了 " + parsed.size() + " 个号，"
                            + "数量却是 " + (qty == null ? "空" : qty.stripTrailingZeros().toPlainString()));
        }
    }

    /** 该领料行已退过的号 */
    private Set<String> returnedSerials(Long issueLineId) {
        return collect(returnLineMapper.selectList(Wrappers.<MaterialReturnLine>lambdaQuery()
                .eq(MaterialReturnLine::getIssueLineId, issueLineId)));
    }

    /** 该领料行已报废的号 */
    private Set<String> scrappedSerials(Long issueLineId) {
        return collect(scrapLineMapper.selectList(Wrappers.<MaterialScrapLine>lambdaQuery()
                .eq(MaterialScrapLine::getIssueLineId, issueLineId)));
    }

    private Set<String> collect(List<?> lines) {
        Set<String> result = new LinkedHashSet<>();
        for (Object line : lines) {
            String raw = line instanceof MaterialReturnLine r ? r.getSerialNos()
                    : line instanceof MaterialScrapLine s ? s.getSerialNos() : null;
            result.addAll(SerialNos.parse(raw));
        }
        return result;
    }

    private void assertFormat(List<String> parsed) {
        List<String> duplicates = SerialNos.duplicates(parsed);
        if (!duplicates.isEmpty()) {
            throw new BusinessException(ErrorCode.SERIAL_DUPLICATED,
                    "序列号「" + String.join("、", duplicates) + "」重复出现");
        }
        for (String serialNo : parsed) {
            if (serialNo.length() > SerialNos.MAX_LENGTH) {
                throw new BusinessException(ErrorCode.SERIAL_INVALID,
                        "序列号「" + abbreviate(serialNo) + "」超过 " + SerialNos.MAX_LENGTH + " 字符");
            }
        }
    }

    private String abbreviate(String value) {
        return value.length() <= 24 ? value : value.substring(0, 24) + "…";
    }

    private String label(Long materialId, String materialCode) {
        return StringUtils.hasText(materialCode) ? materialCode : String.valueOf(materialId);
    }

    /** 解析出的号清单（给调用方做数量/报错文案用） */
    public List<String> parse(String raw) {
        return new ArrayList<>(SerialNos.parse(raw));
    }
}
