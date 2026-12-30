package com.yichen.mes.openapi.adapter;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.SubcontractDispatch;
import com.yichen.mes.execution.mapper.SubcontractDispatchMapper;
import com.yichen.mes.execution.subcontract.SubcontractPendingPort;
import com.yichen.mes.execution.subcontract.SubcontractReturnablePort;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.execution.subcontract.SubcontractPending;
import com.yichen.mes.openapi.dto.ErpSubcontractStatusDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 委外待发量端口实现：查 ERP 委外单（M119 起查询接口带组件明细），把组件剩余待发量交给执行域。
 *
 * <p><b>标识要换一手</b>：页面上让人填的是 ERP 委外单号（{@code SC202612-010}，ERP 的 bizNo），
 * 而 ERP 的查询接口只按 {@code externalNos} 过滤，那个值是我们下发时传的 {@code SCD...}。
 * 直接拿 SC 号当 externalNos 查会「查不到 → 空 Map → 跳过校验」（真机第一版就是这样，
 * 超发 10 件照样发出去、被 ERP 异步拒掉，留下 MES 已发/ERP 未发的差额）。这里先按台账把 bizNo 翻成 externalNo。</p>
 *
 * <p>失败分级：集成未启用 / 单查不到 → 返回空 Map（调用方跳过校验，由 ERP 发料接口兜底）；
 * ERP 调用失败 → 抛 {@code 10005}，让用户重试而不是放行（放行会先扣本地批次）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SubcontractPendingPortImpl implements SubcontractPendingPort, SubcontractReturnablePort {

    private final ErpOpenApiClient client;

    private final ErpIntegrationProperties properties;

    private final SubcontractDispatchMapper dispatchMapper;

    @Override
    public SubcontractPending pendingOf(String subcontractNo) {
        return index(subcontractNo, true);
    }

    @Override
    public SubcontractPending returnableOf(String subcontractNo) {
        return index(subcontractNo, false);
    }

    /** @param pending true=取待发量（发料前置） false=取可退量（退料前置） */
    private SubcontractPending index(String subcontractNo, boolean pending) {
        Map<Long, BigDecimal> byId = new LinkedHashMap<>();
        Map<String, BigDecimal> byCode = new LinkedHashMap<>();
        if (!properties.isEnabled() || subcontractNo == null || subcontractNo.isBlank()) {
            return SubcontractPending.EMPTY;
        }
        String externalNo = externalNoOf(subcontractNo);
        List<ErpSubcontractStatusDto> list;
        try {
            list = client.fetchSubcontracts(List.of(externalNo));
        } catch (ErpCallException e) {
            // 读不到就不放行：否则本地批次先扣、ERP 再拒，两边库存对不上（真机踩过）
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "读取 ERP 委外单待发量失败：" + e.getMessage());
        }
        if (list == null || list.isEmpty()) {
            log.warn("ERP 按 externalNo={}（页面单号 {}）查不到委外单，跳过委外发料前置校验",
                    externalNo, subcontractNo);
            return SubcontractPending.EMPTY;
        }
        for (ErpSubcontractStatusDto.Item item : list.get(0).getItems()) {
            if (item.getComponents() == null) {
                continue;
            }
            for (ErpSubcontractStatusDto.Component component : item.getComponents()) {
                BigDecimal qty = pending ? nz(component.getPendingQty()) : nz(component.getReturnableQty());
                if (component.getMaterialId() != null) {
                    byId.merge(component.getMaterialId(), qty, BigDecimal::add);
                }
                // M121：页面领料明细带的是 MES 的 materialId，按 id 查不到时调用方要用编码兜底
                if (component.getMaterialCode() != null && !component.getMaterialCode().isBlank()) {
                    byCode.merge(component.getMaterialCode(), qty, BigDecimal::add);
                }
            }
        }
        return new SubcontractPending(byId, byCode);
    }

    /**
     * 页面填的 ERP 单号（bizNo）→ 下发时传给 ERP 的 externalNo。
     *
     * <p>台账里查不到就原样返回：委外单可能是别人在 ERP 直接建的，换不到不算错。</p>
     */
    private String externalNoOf(String bizNo) {
        SubcontractDispatch dispatch = dispatchMapper.selectOne(Wrappers.<SubcontractDispatch>lambdaQuery()
                .eq(SubcontractDispatch::getErpBizNo, bizNo)
                .orderByDesc(SubcontractDispatch::getId)
                .last("LIMIT 1"));
        if (dispatch == null || dispatch.getDocNo() == null || dispatch.getDocNo().isBlank()) {
            return bizNo;
        }
        return dispatch.getDocNo();
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
