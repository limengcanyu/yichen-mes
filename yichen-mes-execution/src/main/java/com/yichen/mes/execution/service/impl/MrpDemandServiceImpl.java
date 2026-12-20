package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MrpDemandConsumption;
import com.yichen.mes.execution.dto.MrpDemandRequest;
import com.yichen.mes.execution.dto.MrpDemandView;
import com.yichen.mes.execution.entity.MrpDemand;
import com.yichen.mes.execution.mapper.MrpDemandMapper;
import com.yichen.mes.execution.service.ForecastConsumeCalculator;
import com.yichen.mes.execution.service.MrpConsumeSettings;
import com.yichen.mes.execution.service.MrpDemandService;
import com.yichen.mes.execution.stock.SalesDemandLine;
import com.yichen.mes.execution.stock.SalesDemandPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 需求池实现（M25）。
 *
 * <p>状态机：{@code DRAFT → ACTIVE → CANCELLED}；改单只在 {@code DRAFT}，删除只在 {@code DRAFT}
 * （作废留痕，删除只对尚未参与计算的草稿开放——与 ERP 单据的「作废 / 删除」两层口径一致）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MrpDemandServiceImpl implements MrpDemandService {

    private static final DateTimeFormatter DOC_DATE = DateTimeFormatter.BASIC_ISO_DATE;

    private static final Set<String> TYPES = Set.of(MrpDemand.TYPE_FORECAST, MrpDemand.TYPE_INDEPENDENT);

    private final MrpDemandMapper demandMapper;
    private final MaterialMapper materialMapper;
    private final SalesDemandPort salesDemandPort;
    private final MrpConsumeSettings consumeSettings;

    @Override
    public IPage<MrpDemandView> page(long pageNum, long pageSize, String demandType, String status,
                                     String keyword, LocalDate from, LocalDate to) {
        LambdaQueryWrapper<MrpDemand> query = Wrappers.<MrpDemand>lambdaQuery()
                .eq(StringUtils.hasText(demandType), MrpDemand::getDemandType, demandType)
                .eq(StringUtils.hasText(status), MrpDemand::getStatus, status)
                .ge(from != null, MrpDemand::getDemandDate, from)
                .le(to != null, MrpDemand::getDemandDate, to);

        if (StringUtils.hasText(keyword)) {
            String kw = keyword.trim();
            List<Long> materialIds = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                            .select(Material::getErpMaterialId)
                            .and(w -> w.like(Material::getCode, kw).or().like(Material::getName, kw)))
                    .stream().map(Material::getErpMaterialId).filter(Objects::nonNull).distinct().toList();
            // 「单号 like」与「物料命中」是或关系：物料一个都没命中时不能直接返回空页
            query.and(w -> {
                w.like(MrpDemand::getDocNo, kw);
                if (!materialIds.isEmpty()) {
                    w.or().in(MrpDemand::getMaterialId, materialIds);
                }
            });
        }
        query.orderByDesc(MrpDemand::getDemandDate).orderByDesc(MrpDemand::getId);

        IPage<MrpDemand> page = demandMapper.selectPage(new Page<>(pageNum, pageSize), query);
        List<MrpDemand> records = page.getRecords();
        Map<Long, Material> materials = loadMaterials(records.stream().map(MrpDemand::getMaterialId).toList());

        Page<MrpDemandView> view = new Page<>(page.getCurrent(), page.getSize(), page.getTotal());
        view.setRecords(records.stream().map(d -> toView(d, materials.get(d.getMaterialId()))).toList());
        return view;
    }

    @Override
    @Transactional
    public MrpDemandView create(MrpDemandRequest request) {
        String type = request.getDemandType();
        if (!TYPES.contains(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "需求类型必须是 FORECAST 或 INDEPENDENT");
        }
        validateFields(request);

        MrpDemand demand = new MrpDemand();
        demand.setDocNo(nextDocNo(type));
        demand.setDemandType(type);
        demand.setMaterialId(request.getMaterialId());
        demand.setDemandDate(request.getDemandDate());
        demand.setQuantity(request.getQuantity());
        demand.setStatus(MrpDemand.STATUS_DRAFT);
        demand.setRemark(request.getRemark());
        demandMapper.insert(demand);
        return toView(demand, loadMaterials(List.of(demand.getMaterialId())).get(demand.getMaterialId()));
    }

    @Override
    @Transactional
    public MrpDemandView update(Long id, MrpDemandRequest request) {
        MrpDemand demand = require(id);
        if (!MrpDemand.STATUS_DRAFT.equals(demand.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    "需求单 " + demand.getDocNo() + " 当前是" + statusLabel(demand.getStatus())
                            + "，只有草稿才能修改；已生效请先作废再新建");
        }
        // 类型与单号前缀绑定（FC/IR），改了就是另一张单
        if (StringUtils.hasText(request.getDemandType())
                && !request.getDemandType().equals(demand.getDemandType())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "需求类型不可修改，请作废后重新新建");
        }
        validateFields(request);

        demand.setMaterialId(request.getMaterialId());
        demand.setDemandDate(request.getDemandDate());
        demand.setQuantity(request.getQuantity());
        demand.setRemark(request.getRemark());
        demandMapper.updateById(demand);
        return toView(demand, loadMaterials(List.of(demand.getMaterialId())).get(demand.getMaterialId()));
    }

    @Override
    @Transactional
    public void activate(Long id) {
        MrpDemand demand = require(id);
        if (!MrpDemand.STATUS_DRAFT.equals(demand.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    "需求单 " + demand.getDocNo() + " 当前是" + statusLabel(demand.getStatus())
                            + "，只有草稿才能生效");
        }
        demand.setStatus(MrpDemand.STATUS_ACTIVE);
        demandMapper.updateById(demand);
    }

    @Override
    @Transactional
    public void cancel(Long id) {
        MrpDemand demand = require(id);
        if (MrpDemand.STATUS_CANCELLED.equals(demand.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    "需求单 " + demand.getDocNo() + " 已作废，请勿重复作废");
        }
        demand.setStatus(MrpDemand.STATUS_CANCELLED);
        demandMapper.updateById(demand);
    }

    @Override
    @Transactional
    public void delete(Long id) {
        MrpDemand demand = require(id);
        if (!MrpDemand.STATUS_DRAFT.equals(demand.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    "需求单 " + demand.getDocNo() + " 当前是" + statusLabel(demand.getStatus())
                            + "，只有草稿才能删除；已生效请作废");
        }
        demandMapper.deleteById(id);
    }

    @Override
    public MrpDemandConsumption consumption(Long id) {
        MrpDemand demand = require(id);
        MrpDemandConsumption view = new MrpDemandConsumption();
        view.setId(demand.getId());
        view.setDocNo(demand.getDocNo());
        view.setMaterialId(demand.getMaterialId());
        view.setDemandDate(demand.getDemandDate());
        view.setQuantity(demand.getQuantity());
        view.setConsumeDays(consumeSettings.getConsumeDays());

        Material material = loadMaterials(List.of(demand.getMaterialId())).get(demand.getMaterialId());
        if (material != null) {
            view.setMaterialCode(material.getCode());
            view.setMaterialName(material.getName());
        }

        // 独立需求不参与冲销：直接「全额进入需求」
        if (!MrpDemand.TYPE_FORECAST.equals(demand.getDemandType())) {
            view.setConsumedQty(BigDecimal.ZERO);
            view.setRemainingQty(demand.getQuantity());
            return view;
        }

        int window = consumeSettings.getConsumeDays();
        LocalDate start = demand.getDemandDate().minusDays(window);
        LocalDate end = demand.getDemandDate().plusDays(window);

        // 同物料、同窗口内的全部生效预测一起参与匹配：只算本条会把别的预测应被吃掉的量算给它
        List<MrpDemand> peers = demandMapper.selectList(Wrappers.<MrpDemand>lambdaQuery()
                .eq(MrpDemand::getDemandType, MrpDemand.TYPE_FORECAST)
                .eq(MrpDemand::getStatus, MrpDemand.STATUS_ACTIVE)
                .eq(MrpDemand::getMaterialId, demand.getMaterialId())
                .between(MrpDemand::getDemandDate, start, end));
        List<ForecastConsumeCalculator.Forecast> forecasts = new ArrayList<>(peers.size());
        for (MrpDemand peer : peers) {
            forecasts.add(new ForecastConsumeCalculator.Forecast(peer.getId(), peer.getMaterialId(),
                    peer.getDemandDate(), peer.getQuantity()));
        }

        List<SalesDemandLine> sales = salesDemandPort.openSalesItems(start, end);
        if (sales == null) {
            // 销售数据未知不能显示成「未被冲销」，否则计划员会以为预测全剩
            view.setErpMissing(true);
            view.setConsumedQty(null);
            view.setRemainingQty(null);
            return view;
        }
        List<ForecastConsumeCalculator.Sale> saleLines = new ArrayList<>(sales.size());
        for (SalesDemandLine line : sales) {
            saleLines.add(new ForecastConsumeCalculator.Sale(line.getOrderNo(), line.getMaterialId(),
                    line.getDeliveryDate(), line.getOpenQty()));
        }

        Map<Long, ForecastConsumeCalculator.Consumed> result =
                ForecastConsumeCalculator.consume(forecasts, saleLines, window);
        ForecastConsumeCalculator.Consumed own = result.get(demand.getId());
        if (own == null) {
            // 理论上不会出现（本行一定在 peers 里）；兜底按「未沖销」，不抛错挡住页面
            own = new ForecastConsumeCalculator.Consumed(BigDecimal.ZERO, demand.getQuantity(), List.of());
        }
        view.setConsumedQty(own.consumed());
        view.setRemainingQty(own.remaining());
        for (ForecastConsumeCalculator.Hit hit : own.hits()) {
            MrpDemandConsumption.Hit h = new MrpDemandConsumption.Hit();
            h.setOrderNo(hit.orderNo());
            h.setDemandDate(hit.date());
            h.setQty(hit.qty());
            view.getHits().add(h);
        }
        return view;
    }

    // ---------------- 内部 ----------------

    private void validateFields(MrpDemandRequest request) {
        if (request.getMaterialId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择物料");
        }
        if (request.getDemandDate() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "需求日不能为空");
        }
        if (request.getQuantity() == null || request.getQuantity().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "需求数量必须大于 0");
        }
        Long exists = materialMapper.selectCount(Wrappers.<Material>lambdaQuery()
                .eq(Material::getErpMaterialId, request.getMaterialId()));
        if (exists == null || exists == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "物料不存在或尚未同步到 MES，请先同步物料主数据");
        }
    }

    private MrpDemand require(Long id) {
        MrpDemand demand = demandMapper.selectById(id);
        if (demand == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "需求单不存在");
        }
        return demand;
    }

    /** 单号：FC/IR + yyyyMMdd + '-' + 3 位起流水。走自定义 selectMaxDocNo（含已删行，避免重号撞唯一索引） */
    private String nextDocNo(String type) {
        String prefix = (MrpDemand.TYPE_FORECAST.equals(type) ? "FC" : "IR")
                + LocalDate.now().format(DOC_DATE) + "-";
        String max = demandMapper.selectMaxDocNo(prefix);
        int seq = 1;
        if (StringUtils.hasText(max)) {
            String tail = max.substring(prefix.length());
            try {
                seq = Integer.parseInt(tail.trim()) + 1;
            } catch (NumberFormatException e) {
                log.warn("需求单号尾号无法解析，从 1 重新计数：{}", max);
            }
        }
        return prefix + String.format("%03d", seq);
    }

    private Map<Long, Material> loadMaterials(List<Long> materialIds) {
        List<Long> ids = materialIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<Material> rows = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .in(Material::getErpMaterialId, ids));
        Map<Long, Material> map = new HashMap<>();
        for (Material m : rows) {
            if (m.getErpMaterialId() != null) {
                map.put(m.getErpMaterialId(), m);
            }
        }
        return map;
    }

    private MrpDemandView toView(MrpDemand demand, Material material) {
        MrpDemandView view = new MrpDemandView();
        view.setId(demand.getId());
        view.setDocNo(demand.getDocNo());
        view.setDemandType(demand.getDemandType());
        view.setMaterialId(demand.getMaterialId());
        view.setDemandDate(demand.getDemandDate());
        view.setQuantity(demand.getQuantity());
        view.setStatus(demand.getStatus());
        view.setRemark(demand.getRemark());
        view.setExternalNo(demand.getExternalNo());
        if (material != null) {
            view.setMaterialCode(material.getCode());
            view.setMaterialName(material.getName());
            view.setUnit(material.getUnit());
        } else {
            view.setMaterialCode("#" + demand.getMaterialId());
        }
        return view;
    }

    private static String statusLabel(String status) {
        if (status == null) {
            return "未知状态";
        }
        return switch (status) {
            case MrpDemand.STATUS_DRAFT -> "草稿";
            case MrpDemand.STATUS_ACTIVE -> "生效";
            case MrpDemand.STATUS_CANCELLED -> "已作废";
            default -> status;
        };
    }
}
