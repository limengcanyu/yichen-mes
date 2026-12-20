package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.SalesOpenItemView;
import com.yichen.mes.execution.dto.SalesPromiseRequest;
import com.yichen.mes.execution.service.SalesPromiseService;
import com.yichen.mes.execution.stock.SalesDemandLine;
import com.yichen.mes.execution.stock.SalesDemandPort;
import com.yichen.mes.execution.stock.SalesPromiseLine;
import com.yichen.mes.execution.stock.SalesPromiseResult;
import com.yichen.mes.execution.stock.SalesPromiseWritePort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 销售承诺实现（M28）。
 *
 * <p>三条与设计文档一致的口径：
 * <ol>
 *   <li><b>ERP 不可用要说出来</b>：拉待交行失败抛业务异常、写回失败原样抛出，绝不返回空列表/假成功
 *       ——页面若显示「没有待交行」，计划员会以为订单都交完了；</li>
 *   <li><b>物料没同步就不给算</b>：MES 全域的 {@code materialId} 就是 <b>ERP 物料 id</b>
 *       （{@code md_material.erp_material_id}，ATP/MRP 都按这个口径取库存与 BOM），
 *       所以这里直接把 ERP 的 id 透给页面；{@code mapped} 只表示「md_material 里有没有这条」，
 *       映射不上时页面禁用算交期按钮；</li>
 *   <li><b>幂等键按「分钟 + 内容指纹」生成</b>：同一次点击的自动重试落在同一分钟、同一内容 → 同一个键，
 *       ERP 侧直接回放首次结果；用户隔几分钟重提则视为一次新的承诺（日期本来就以最新为准）。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SalesPromiseServiceImpl implements SalesPromiseService {

    /** 与 ERP 契约一致：单次最多 50 行 */
    private static final int MAX_LINES = 50;

    private static final DateTimeFormatter MINUTE_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmm");

    private final SalesDemandPort salesDemandPort;
    private final SalesPromiseWritePort promiseWritePort;
    private final MaterialMapper materialMapper;

    @Override
    public List<SalesOpenItemView> openItems() {
        List<SalesDemandLine> lines = salesDemandPort.openSalesItems(null, null);
        if (lines == null) {
            throw new BusinessException(ErrorCode.ERP_UNAVAILABLE, "ERP 不可用，无法拉取待交销售行");
        }
        if (lines.isEmpty()) {
            return List.of();
        }
        Set<Long> erpIds = lines.stream().map(SalesDemandLine::getMaterialId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, Material> byErpId = new HashMap<>();
        if (!erpIds.isEmpty()) {
            for (Material m : materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                    .in(Material::getErpMaterialId, erpIds))) {
                byErpId.put(m.getErpMaterialId(), m);
            }
        }
        List<SalesOpenItemView> views = new ArrayList<>();
        for (SalesDemandLine line : lines) {
            SalesOpenItemView v = new SalesOpenItemView();
            v.setItemId(line.getItemId());
            v.setOrderNo(line.getOrderNo());
            v.setErpMaterialId(line.getMaterialId());
            Material material = line.getMaterialId() == null ? null : byErpId.get(line.getMaterialId());
            // 不换成 md_material.id：MES 全域 materialId = ERP 物料 id，页面要把它原样喂回 /atp/check，
            // 换成本地 id 会让 ATP 按错 id 查库存（真机表现：明明是够的库存，结论却是「窗口内给不出」）
            v.setMaterialId(line.getMaterialId());
            v.setMapped(material != null);
            v.setMaterialCode(line.getMaterialCode());
            v.setMaterialName(line.getMaterialName());
            v.setUnit(line.getUnit());
            v.setOpenQty(line.getOpenQty());
            v.setDeliveryDate(line.getDeliveryDate());
            v.setDateFallback(Boolean.TRUE.equals(line.getDateFallback()));
            v.setPromisedDate(line.getPromisedDate());
            views.add(v);
        }
        // 要求日升序、无日期靠后：计划员先看最紧的单
        views.sort(Comparator.comparing(SalesOpenItemView::getDeliveryDate,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(SalesOpenItemView::getOrderNo, Comparator.nullsLast(Comparator.naturalOrder())));
        return views;
    }

    @Override
    public SalesPromiseResult promise(SalesPromiseRequest request) {
        List<SalesPromiseRequest.Line> lines = validate(request);
        LocalDate today = LocalDate.now();
        for (int i = 0; i < lines.size(); i++) {
            SalesPromiseRequest.Line line = lines.get(i);
            if (line.getPromisedDate().isBefore(today)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + (i + 1) + " 行承诺日早于今天，不能承诺过去的日期");
            }
        }
        List<SalesPromiseLine> portLines = new ArrayList<>();
        for (SalesPromiseRequest.Line line : lines) {
            SalesPromiseLine pl = new SalesPromiseLine();
            pl.setItemId(line.getItemId());
            pl.setPromisedDate(line.getPromisedDate());
            portLines.add(pl);
        }
        String idemKey = idemKey(portLines);
        try {
            return promiseWritePort.write(idemKey, portLines);
        } catch (RuntimeException e) {
            // 写失败必须让页面看见：静默成功会让销售以为已经答复客户
            log.warn("销售承诺写回 ERP 失败（idemKey={}）：{}", idemKey, e.getMessage());
            throw e;
        }
    }

    /**
     * 幂等键：{@code MES-PROMISE-<分钟>-<内容指纹前 8 位>}。
     *
     * <p>指纹取「itemId=日期」按 id 排序后的 SHA-256：同一分钟内的自动重试完全相同，
     * 换内容就换键（否则 ERP 会按幂等冲突拒绝，而用户其实是想改承诺日）。
     */
    private String idemKey(List<SalesPromiseLine> lines) {
        String content = lines.stream()
                .sorted(Comparator.comparing(SalesPromiseLine::getItemId))
                .map(l -> l.getItemId() + "=" + l.getPromisedDate())
                .collect(Collectors.joining("&"));
        return "MES-PROMISE-" + LocalDateTime.now().format(MINUTE_FMT) + "-" + hash8(content);
    }

    private String hash8(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 8);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "生成幂等键失败");
        }
    }

    private List<SalesPromiseRequest.Line> validate(SalesPromiseRequest request) {
        if (request == null || request.getItems() == null || request.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "承诺行不能为空");
        }
        List<SalesPromiseRequest.Line> lines = request.getItems();
        if (lines.size() > MAX_LINES) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "单次最多承诺 " + MAX_LINES + " 行，当前 " + lines.size() + " 行");
        }
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < lines.size(); i++) {
            SalesPromiseRequest.Line line = lines.get(i);
            String where = "第 " + (i + 1) + " 行";
            if (line == null || line.getItemId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, where + "缺少 itemId");
            }
            if (line.getPromisedDate() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, where + "缺少承诺日");
            }
            if (!seen.add(line.getItemId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        where + "的销售明细 " + line.getItemId() + " 重复出现");
            }
        }
        return lines;
    }
}
