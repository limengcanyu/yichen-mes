package com.yichen.mes.base.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomDetail;
import com.yichen.mes.base.dto.BomExplodeLine;
import com.yichen.mes.base.dto.BomExplodeResult;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.dto.BomLineView;
import com.yichen.mes.base.dto.BomView;
import com.yichen.mes.base.entity.Bom;
import com.yichen.mes.base.entity.BomLine;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.Routing;
import com.yichen.mes.base.mapper.BomLineMapper;
import com.yichen.mes.base.mapper.BomMapper;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.base.service.RoutingService;
import com.yichen.mes.base.support.BomQty;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 制造 BOM 服务实现。
 * 事务约定：头行同事务写入；发布 = 校验 + 头行状态一起置 ACTIVE。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BomServiceImpl extends ServiceImpl<BomMapper, Bom> implements BomService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;

    private static final String DRAFT = "DRAFT";
    private static final String ACTIVE = "ACTIVE";
    private static final String ARCHIVED = "ARCHIVED";

    /** 展开深度上限：一期只做单层，这个限制是给将来多级展开兜底的 */
    private static final int MAX_DEPTH = 20;

    private final BomLineMapper lineMapper;
    private final MaterialMapper materialMapper;
    private final OperationMapper operationMapper;
    private final RoutingService routingService;

    @Override
    public IPage<BomView> page(long pageNum, long pageSize, String status, String keyword) {
        List<Long> hitProductIds = new ArrayList<>();
        if (StringUtils.hasText(keyword)) {
            String pattern = "%" + keyword.trim().toLowerCase() + "%";
            hitProductIds = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                            .apply("LOWER(code) LIKE {0} OR LOWER(name) LIKE {0}", pattern)
                            .last("LIMIT 100"))
                    .stream().map(Material::getErpMaterialId).collect(Collectors.toList());
        }
        List<Long> productIds = hitProductIds;
        IPage<Bom> raw = page(new Page<>(pageNum, Math.min(pageSize, 200)),
                Wrappers.<Bom>lambdaQuery()
                        .eq(StringUtils.hasText(status), Bom::getStatus, status)
                        .and(StringUtils.hasText(keyword), w -> {
                            // PostgreSQL 的 LIKE 区分大小写，现场习惯小写搜，统一转小写比较
                            String pattern = "%" + keyword.trim().toLowerCase() + "%";
                            w.apply("LOWER(code) LIKE {0}", pattern)
                                    .or().apply("LOWER(name) LIKE {0}", pattern);
                            if (!productIds.isEmpty()) {
                                w.or().in(Bom::getProductMaterialId, productIds);
                            }
                        })
                        .orderByDesc(Bom::getId));

        List<Bom> records = raw.getRecords();
        if (records.isEmpty()) {
            return new Page<>(raw.getCurrent(), raw.getSize(), raw.getTotal());
        }
        Set<Long> bomIds = records.stream().map(Bom::getId).collect(Collectors.toSet());
        Set<Long> productIdsAll = records.stream().map(Bom::getProductMaterialId).collect(Collectors.toSet());
        Map<Long, Material> materialMap = loadMaterials(productIdsAll);
        Map<Long, Integer> lineCounts = new HashMap<>();
        lineMapper.selectList(Wrappers.<BomLine>lambdaQuery().in(BomLine::getBomId, bomIds))
                .forEach(l -> lineCounts.merge(l.getBomId(), 1, Integer::sum));

        List<BomView> views = new ArrayList<>(records.size());
        for (Bom bom : records) {
            BomView v = new BomView();
            v.setId(bom.getId());
            v.setCode(bom.getCode());
            v.setName(bom.getName());
            v.setBomVersion(bom.getBomVersion());
            v.setProductMaterialId(bom.getProductMaterialId());
            v.setBaseQty(bom.getBaseQty());
            v.setStatus(bom.getStatus());
            v.setUpdatedTime(bom.getUpdatedTime());
            v.setLineCount(lineCounts.getOrDefault(bom.getId(), 0));
            Material product = materialMap.get(bom.getProductMaterialId());
            if (product != null) {
                v.setProductCode(product.getCode());
                v.setProductName(product.getName());
            }
            views.add(v);
        }
        Page<BomView> result = new Page<>(raw.getCurrent(), raw.getSize(), raw.getTotal());
        result.setRecords(views);
        return result;
    }

    @Override
    public BomDetail detail(Long id) {
        Bom header = mustGet(id);
        List<BomLine> lines = linesOf(id);
        Set<Long> ids = lines.stream().map(BomLine::getComponentMaterialId).collect(Collectors.toSet());
        ids.add(header.getProductMaterialId());
        Map<Long, Material> materialMap = loadMaterials(ids);

        // 工序名：一次取路线全部工序，按 seq 建映射（BOM 行数少，内存分组足够）
        Map<Integer, String> operationNames = new HashMap<>();
        if (header.getRoutingId() != null) {
            for (Operation op : operationMapper.selectList(Wrappers.<Operation>lambdaQuery()
                    .eq(Operation::getRoutingId, header.getRoutingId()))) {
                if (op.getSeq() != null) {
                    operationNames.put(op.getSeq(), op.getName());
                }
            }
        }

        List<BomLineView> views = new ArrayList<>(lines.size());
        for (BomLine line : lines) {
            BomLineView v = new BomLineView();
            v.setId(line.getId());
            v.setLineNo(line.getLineNo());
            v.setComponentMaterialId(line.getComponentMaterialId());
            v.setQtyPer(line.getQtyPer());
            v.setLossRate(line.getLossRate());
            v.setIsKey(line.getIsKey());
            v.setBackflush(Boolean.TRUE.equals(line.getBackflush()));
            v.setOperationSeq(line.getOperationSeq());
            if (line.getOperationSeq() != null) {
                v.setOperationName(operationNames.get(line.getOperationSeq()));
            }
            v.setStatus(line.getStatus());
            v.setUnit(line.getUnit());
            v.setRemark(line.getRemark());
            Material m = materialMap.get(line.getComponentMaterialId());
            if (m != null) {
                v.setMaterialCode(m.getCode());
                v.setMaterialName(m.getName());
                v.setUnit(m.getUnit());
            }
            views.add(v);
        }
        Material product = materialMap.get(header.getProductMaterialId());
        return new BomDetail(header,
                product == null ? null : product.getCode(),
                product == null ? null : product.getName(),
                product == null ? null : product.getUnit(),
                views);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BomDetail create(BomCreateRequest request) {
        assertHeader(request, true);
        Material product = mustMaterial(request.getProductMaterialId());

        Bom bom = new Bom();
        bom.setDocNo(nextDocNo());
        bom.setCode(request.getCode().trim());
        bom.setName(StringUtils.hasText(request.getName())
                ? request.getName().trim()
                : product.getName() + " " + request.getBomVersion().trim());
        bom.setBomVersion(request.getBomVersion().trim());
        bom.setProductMaterialId(request.getProductMaterialId());
        bom.setBaseQty(request.getBaseQty() == null ? BigDecimal.ONE : request.getBaseQty());
        bom.setRoutingId(request.getRoutingId());
        bom.setStatus(DRAFT);
        bom.setRemark(request.getRemark());
        try {
            save(bom);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "BOM 编号 " + bom.getCode() + " 的版本 " + bom.getBomVersion() + " 已存在");
        }

        saveLines(bom, request.getItems(), DRAFT);
        return detail(bom.getId());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BomDetail update(Long id, BomCreateRequest request) {
        Bom bom = mustGet(id);
        assertDraft(bom, "修改");
        if (request.getProductMaterialId() != null
                && !request.getProductMaterialId().equals(bom.getProductMaterialId())) {
            mustMaterial(request.getProductMaterialId());
            bom.setProductMaterialId(request.getProductMaterialId());
        }
        if (StringUtils.hasText(request.getName())) {
            bom.setName(request.getName().trim());
        }
        if (request.getBaseQty() != null) {
            if (request.getBaseQty().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "基准产出量必须大于 0");
            }
            bom.setBaseQty(request.getBaseQty());
        }
        bom.setRoutingId(request.getRoutingId());
        bom.setRemark(request.getRemark());
        updateById(bom);

        // items 传 null 视为只改头，不清空已有行；传空数组才是清空
        if (request.getItems() != null) {
            lineMapper.delete(Wrappers.<BomLine>lambdaQuery().eq(BomLine::getBomId, id));
            saveLines(bom, request.getItems(), DRAFT);
        }
        return detail(id);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void publish(Long id) {
        Bom bom = mustGet(id);
        assertDraft(bom, "发布");
        List<BomLine> lines = linesOf(id);
        if (lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "BOM 没有明细行，不能发布");
        }
        assertNoCycle(bom.getProductMaterialId(), lines);
        Bom active = findActiveByProduct(bom.getProductMaterialId());
        if (active != null) {
            throw new BusinessException(ErrorCode.BOM_ALREADY_ACTIVE,
                    "产品已有生效 BOM：" + active.getCode() + " / " + active.getBomVersion() + "，请先归档");
        }

        bom.setStatus(ACTIVE);
        try {
            updateById(bom);
        } catch (DuplicateKeyException e) {
            // 并发发布：库层部分唯一索引兜底
            throw new BusinessException(ErrorCode.BOM_ALREADY_ACTIVE, "该产品已有生效 BOM（并发发布被拒）");
        }
        lineMapper.update(null, Wrappers.<BomLine>lambdaUpdate()
                .eq(BomLine::getBomId, id).set(BomLine::getStatus, ACTIVE));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void archive(Long id) {
        Bom bom = mustGet(id);
        if (!ACTIVE.equals(bom.getStatus())) {
            throw new BusinessException(ErrorCode.BOM_STATUS_ERROR,
                    "BOM " + bom.getCode() + " 当前状态 " + bom.getStatus() + "，只有生效 BOM 可归档");
        }
        bom.setStatus(ARCHIVED);
        updateById(bom);
        lineMapper.update(null, Wrappers.<BomLine>lambdaUpdate()
                .eq(BomLine::getBomId, id).set(BomLine::getStatus, ARCHIVED));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BomDetail copy(Long id, String bomVersion) {
        Bom source = mustGet(id);
        List<BomLine> sourceLines = linesOf(id);

        Bom copy = new Bom();
        copy.setDocNo(nextDocNo());
        copy.setCode(source.getCode());
        copy.setName(source.getName());
        copy.setBomVersion(StringUtils.hasText(bomVersion) ? bomVersion.trim() : nextVersion(source.getBomVersion()));
        copy.setProductMaterialId(source.getProductMaterialId());
        copy.setBaseQty(source.getBaseQty());
        copy.setRoutingId(source.getRoutingId());
        copy.setStatus(DRAFT);
        copy.setRemark(source.getRemark());
        try {
            save(copy);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "BOM 编号 " + copy.getCode() + " 的版本 " + copy.getBomVersion() + " 已存在");
        }

        for (BomLine src : sourceLines) {
            BomLine line = new BomLine();
            line.setBomId(copy.getId());
            line.setLineNo(src.getLineNo());
            line.setComponentMaterialId(src.getComponentMaterialId());
            line.setQtyPer(src.getQtyPer());
            line.setLossRate(src.getLossRate());
            line.setIsKey(src.getIsKey());
            line.setBackflush(Boolean.TRUE.equals(src.getBackflush()));
            line.setUnit(src.getUnit());
            line.setStatus(DRAFT);
            line.setRemark(src.getRemark());
            lineMapper.insert(line);
        }
        return detail(copy.getId());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteDraft(Long id) {
        Bom bom = mustGet(id);
        assertDraft(bom, "删除");
        removeById(id);
        lineMapper.delete(Wrappers.<BomLine>lambdaQuery().eq(BomLine::getBomId, id));
    }

    @Override
    public Bom findActiveByProduct(Long productMaterialId) {
        if (productMaterialId == null) {
            return null;
        }
        return getOne(Wrappers.<Bom>lambdaQuery()
                .eq(Bom::getProductMaterialId, productMaterialId)
                .eq(Bom::getStatus, ACTIVE)
                .last("LIMIT 1"), false);
    }

    @Override
    public BomExplodeResult explode(Long bomId, BigDecimal qty) {
        Bom bom = mustGet(bomId);
        BigDecimal rootQty = (qty == null || qty.compareTo(BigDecimal.ZERO) <= 0)
                ? BigDecimal.ONE : qty;
        Material root = materialMapper.selectOne(Wrappers.<Material>lambdaQuery()
                .eq(Material::getErpMaterialId, bom.getProductMaterialId()).last("LIMIT 1"));

        BomExplodeResult result = new BomExplodeResult();
        result.setBomId(bom.getId());
        result.setCode(bom.getCode());
        result.setBomVersion(bom.getBomVersion());
        result.setRootMaterialId(bom.getProductMaterialId());
        result.setRootMaterialCode(root == null ? null : root.getCode());
        result.setRootMaterialName(root == null ? null : root.getName());
        result.setRootQty(rootQty);

        String rootCode = root == null ? String.valueOf(bom.getProductMaterialId()) : root.getCode();
        Set<Long> path = new LinkedHashSet<>();
        path.add(bom.getProductMaterialId());
        Map<Long, Bom> activeCache = new HashMap<>();
        Map<Long, Material> materialCache = new HashMap<>();
        if (root != null) {
            materialCache.put(root.getErpMaterialId(), root);
        }
        List<BomExplodeLine> lines = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        explodeLevel(bom, rootQty, 1, rootCode, path, lines, notes, activeCache, materialCache);

        result.setLines(lines);
        result.setMaxLevel(lines.stream().mapToInt(BomExplodeLine::getLevel).max().orElse(0));
        List<String> missingBom = lines.stream()
                .filter(l -> "BUY".equals(l.getMakeOrBuy()))
                .filter(l -> l.getMaterialName() != null)
                .map(BomExplodeLine::getMaterialCode)
                .distinct().limit(5).toList();
        if (!missingBom.isEmpty()) {
            notes.add("自制/采购按「是否有生效 BOM」判定，以下组件按采购处理：" + String.join("、", missingBom)
                    + "；若其中有自制半成品，请先为其建 BOM 再展开");
        }
        result.setNotes(notes);
        return result;
    }

    /** 逐层展开：level 从 1 开始（根产出本身不算一行） */
    private void explodeLevel(Bom parentBom, BigDecimal parentQty, int level, String parentPath,
                              Set<Long> path, List<BomExplodeLine> out, List<String> notes,
                              Map<Long, Bom> activeCache, Map<Long, Material> materialCache) {
        if (level > MAX_DEPTH) {
            throw new BusinessException(ErrorCode.BOM_CYCLE, "BOM 层级超过 " + MAX_DEPTH + " 层，疑似成环");
        }
        for (BomLine line : linesOf(parentBom.getId())) {
            Long componentId = line.getComponentMaterialId();
            if (path.contains(componentId)) {
                String code = materialCode(componentId, materialCache);
                throw new BusinessException(ErrorCode.BOM_CYCLE,
                        "BOM 成环：物料 " + code + " 在展开路径上重复出现");
            }
            BigDecimal demand = BomQty.demand(line.getQtyPer(), line.getLossRate(),
                    parentQty, parentBom.getBaseQty());
            Material material = material(componentId, materialCache);
            String code = material == null ? String.valueOf(componentId) : material.getCode();
            Bom child = activeOf(componentId, activeCache);
            Long routingId = child == null ? null : resolveRoutingId(child);

            BomExplodeLine row = new BomExplodeLine();
            row.setLevel(level);
            row.setPath(parentPath + " > " + code);
            row.setMaterialId(componentId);
            row.setMaterialCode(code);
            row.setMaterialName(material == null ? null : material.getName());
            row.setUnit(material == null ? line.getUnit() : material.getUnit());
            row.setQtyPer(line.getQtyPer());
            row.setLossRate(line.getLossRate());
            row.setDemandQty(demand);
            row.setMakeOrBuy(child == null ? "BUY" : "MAKE");
            row.setBomId(child == null ? null : child.getId());
            row.setRoutingId(routingId);
            row.setOperationSeq(line.getOperationSeq());
            out.add(row);

            if (child != null) {
                if (routingId == null) {
                    notes.add("自制件 " + code + " 没有可用工艺路线，展开时不会为它生成子工单，其下层需求暂不归属");
                }
                path.add(componentId);
                explodeLevel(child, demand, level + 1, row.getPath(), path, out, notes,
                        activeCache, materialCache);
                path.remove(componentId);
            }
        }
    }

    /** 自制件路线：BOM 绑定的优先（必须仍可用），否则按产品取 ACTIVE 路线 */
    private Long resolveRoutingId(Bom bom) {
        if (bom.getRoutingId() != null) {
            Routing bound = routingService.getById(bom.getRoutingId());
            if (bound != null && !"ARCHIVED".equals(bound.getStatus())) {
                return bound.getId();
            }
        }
        Routing routing = routingService.findActiveByProduct(bom.getProductMaterialId());
        return routing == null ? null : routing.getId();
    }

    private Bom activeOf(Long productMaterialId, Map<Long, Bom> cache) {
        return cache.computeIfAbsent(productMaterialId, this::findActiveByProduct);
    }

    private Material material(Long erpMaterialId, Map<Long, Material> cache) {
        if (!cache.containsKey(erpMaterialId)) {
            cache.put(erpMaterialId, materialMapper.selectOne(Wrappers.<Material>lambdaQuery()
                    .eq(Material::getErpMaterialId, erpMaterialId).last("LIMIT 1")));
        }
        return cache.get(erpMaterialId);
    }

    private String materialCode(Long erpMaterialId, Map<Long, Material> cache) {
        Material material = material(erpMaterialId, cache);
        return material == null ? String.valueOf(erpMaterialId) : material.getCode();
    }

    // ---------------------------------------------------------------- 内部

    private Bom mustGet(Long id) {
        Bom bom = getById(id);
        if (bom == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "BOM 不存在");
        }
        return bom;
    }

    private void assertDraft(Bom bom, String action) {
        if (!DRAFT.equals(bom.getStatus())) {
            throw new BusinessException(ErrorCode.BOM_STATUS_ERROR,
                    "BOM " + bom.getCode() + " 当前状态 " + bom.getStatus() + "，只有草稿可" + action);
        }
    }

    private void assertHeader(BomCreateRequest request, boolean creating) {
        if (request.getProductMaterialId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "必须指定产出物料");
        }
        if (request.getBaseQty() != null && request.getBaseQty().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "基准产出量必须大于 0");
        }
        if (creating) {
            if (!StringUtils.hasText(request.getCode())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "BOM 编号不能为空");
            }
            if (!StringUtils.hasText(request.getBomVersion())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "BOM 版本不能为空");
            }
        }
    }

    private Material mustMaterial(Long erpMaterialId) {
        Material material = materialMapper.selectOne(Wrappers.<Material>lambdaQuery()
                .eq(Material::getErpMaterialId, erpMaterialId).last("LIMIT 1"));
        if (material == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND,
                    "物料 " + erpMaterialId + " 不在 MES 物料缓存中，请先同步 ERP 物料");
        }
        return material;
    }

    private void saveLines(Bom bom, List<BomLineRequest> items, String status) {
        if (items == null || items.isEmpty()) {
            return; // 草稿允许先存头，发布时才校验非空
        }
        Set<Integer> routeSeqs = routeOperationSeqs(bom.getRoutingId());
        Set<Long> seen = new LinkedHashSet<>();
        int lineNo = 10;
        for (BomLineRequest item : items) {
            if (item.getComponentMaterialId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "BOM 行必须指定组件物料");
            }
            if (item.getComponentMaterialId().equals(bom.getProductMaterialId())) {
                throw new BusinessException(ErrorCode.BOM_CYCLE, "组件不能是产出物料自身");
            }
            if (!seen.add(item.getComponentMaterialId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "组件重复：物料 " + item.getComponentMaterialId() + " 已存在，用量请合并为一行");
            }
            if (item.getQtyPer() == null || item.getQtyPer().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "单位用量必须大于 0");
            }
            BigDecimal lossRate = item.getLossRate() == null ? BigDecimal.ZERO : item.getLossRate();
            if (lossRate.compareTo(BigDecimal.ZERO) < 0 || lossRate.compareTo(BigDecimal.ONE) >= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "损耗率必须在 0（含）到 1（不含）之间");
            }
            Integer operationSeq = item.getOperationSeq();
            if (operationSeq != null) {
                if (bom.getRoutingId() == null) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR,
                            "BOM 未引用工艺路线，不能指定投入工序（留空表示末工序投入）");
                }
                if (!routeSeqs.contains(operationSeq)) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR,
                            "投入工序 " + operationSeq + " 不在该 BOM 引用的工艺路线中");
                }
            }
            Material material = mustMaterial(item.getComponentMaterialId());

            BomLine line = new BomLine();
            line.setBomId(bom.getId());
            line.setLineNo(lineNo);
            lineNo += 10;
            line.setComponentMaterialId(item.getComponentMaterialId());
            line.setQtyPer(item.getQtyPer());
            line.setLossRate(lossRate);
            line.setIsKey(Boolean.TRUE.equals(item.getIsKey()));
            line.setBackflush(Boolean.TRUE.equals(item.getBackflush()));
            line.setOperationSeq(operationSeq);
            line.setUnit(material.getUnit());
            line.setStatus(status);
            line.setRemark(item.getRemark());
            lineMapper.insert(line);
        }
    }

    /**
     * 环检测：沿「组件自己的生效 BOM」向下走，一旦走回产出物料就拒绝。
     * 一期只展开单层，但这里按通用递归写，将来放开多级不用重写。
     */
    private void assertNoCycle(Long productMaterialId, List<BomLine> lines) {
        for (BomLine line : lines) {
            dfsForCycle(productMaterialId, line.getComponentMaterialId(), new HashSet<>(), 1);
        }
    }

    private void dfsForCycle(Long rootProductId, Long componentId, Set<Long> path, int depth) {
        if (componentId.equals(rootProductId)) {
            throw new BusinessException(ErrorCode.BOM_CYCLE,
                    "BOM 成环：物料 " + componentId + " 间接使用了产出物料自身");
        }
        if (depth > MAX_DEPTH) {
            throw new BusinessException(ErrorCode.BOM_CYCLE, "BOM 层级超过 " + MAX_DEPTH + " 层，疑似成环");
        }
        if (!path.add(componentId)) {
            throw new BusinessException(ErrorCode.BOM_CYCLE, "BOM 成环：物料 " + componentId + " 重复出现在展开路径上");
        }
        Bom child = findActiveByProduct(componentId);
        if (child != null) {
            for (BomLine l : linesOf(child.getId())) {
                dfsForCycle(rootProductId, l.getComponentMaterialId(), path, depth + 1);
            }
        }
        path.remove(componentId);
    }

    /** 路线已有的工序序号集合；无路线返回空集（调用方据此拒绝指定工序） */
    private Set<Integer> routeOperationSeqs(Long routingId) {
        if (routingId == null) {
            return Set.of();
        }
        return operationMapper.selectList(Wrappers.<Operation>lambdaQuery()
                        .eq(Operation::getRoutingId, routingId))
                .stream()
                .map(Operation::getSeq)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    private List<BomLine> linesOf(Long bomId) {
        return lineMapper.selectList(Wrappers.<BomLine>lambdaQuery()
                .eq(BomLine::getBomId, bomId).orderByAsc(BomLine::getLineNo));
    }

    private Map<Long, Material> loadMaterials(Set<Long> erpMaterialIds) {
        if (erpMaterialIds == null || erpMaterialIds.isEmpty()) {
            return Map.of();
        }
        return materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                        .in(Material::getErpMaterialId, erpMaterialIds))
                .stream().collect(Collectors.toMap(Material::getErpMaterialId, m -> m, (a, b) -> a));
    }

    private String nextDocNo() {
        String head = "BOM" + LocalDate.now().format(DATE);
        long count = count(Wrappers.<Bom>lambdaQuery().likeRight(Bom::getDocNo, head));
        return head + String.format("%04d", count + 1);
    }

    /** 版本号末位 +1：1.0 → 1.1，1.0.3 → 1.0.4，无数字则追加 .1 */
    private String nextVersion(String current) {
        if (!StringUtils.hasText(current)) {
            return "1.0";
        }
        int dot = current.lastIndexOf('.');
        if (dot < 0) {
            return current + ".1";
        }
        String tail = current.substring(dot + 1);
        try {
            return current.substring(0, dot + 1) + (Integer.parseInt(tail) + 1);
        } catch (NumberFormatException e) {
            return current + ".1";
        }
    }
}
