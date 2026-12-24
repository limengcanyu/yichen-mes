package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialScrapDetail;
import com.yichen.mes.execution.dto.MaterialScrapRequest;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.MaterialScrap;
import com.yichen.mes.execution.entity.MaterialScrapLine;
import com.yichen.mes.execution.entity.ScrapReasons;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.mapper.MaterialScrapLineMapper;
import com.yichen.mes.execution.mapper.MaterialScrapMapper;
import com.yichen.mes.execution.service.MaterialScrapService;
import com.yichen.mes.execution.statemachine.States;
import com.yichen.mes.execution.support.SerialIssueSupport;
import com.yichen.mes.execution.support.SerialNos;
import com.yichen.mes.execution.trace.MaterialConsumePort;
import com.yichen.mes.framework.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 生产报废实现（M20）：领出来的料坏了 → 记账为消耗。
 * <p>
 * 与退料的区别：退料把料退回可用库存（回补批次 + 推 ERP 入库），报废不回补、不推 ERP ——
 * 料在发料那一刻已经从批次与 ERP 原料仓扣走过一次，再记一次就是双扣。
 * 报废只做三件事：落单据、写 SCRAP 谱系边、累加 {@code wo_material_issue_line.scrapped_qty}。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MaterialScrapServiceImpl extends ServiceImpl<MaterialScrapMapper, MaterialScrap>
        implements MaterialScrapService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private static final String ISSUED = "ISSUED";
    private static final String SCRAPPED = "SCRAPPED";
    private static final String REVERSED = "REVERSED";

    private final MaterialIssueMapper issueMapper;
    private final MaterialIssueLineMapper issueLineMapper;
    private final MaterialScrapLineMapper scrapLineMapper;
    private final MaterialConsumePort consumePort;
    private final SerialIssueSupport serialIssueSupport;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public MaterialScrapDetail post(Long issueId, MaterialScrapRequest request) {
        MaterialIssue issue = issueId == null ? null : issueMapper.selectById(issueId);
        if (issue == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "领料单不存在");
        }
        if (!ISSUED.equals(issue.getStatus())) {
            throw new BusinessException(ErrorCode.MATERIAL_ISSUE_STATUS_ERROR,
                    "领料单 " + issue.getDocNo() + " 当前状态 " + issue.getStatus() + "，只有已发料才能报废");
        }
        if (request.getLines() == null || request.getLines().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "至少需要一行报废明细");
        }

        // 先整体校验（归属、数量、可报废量、原因、按号），任何一行不合法都不落任何副作用
        List<MaterialIssueLine> issueLines = new ArrayList<>();
        List<String> lineSerialNos = new ArrayList<>();
        // M67：同一张报废单里一个号只能报一次（跨行也算）
        Set<String> usedSerials = new LinkedHashSet<>();
        for (MaterialScrapRequest.Line line : request.getLines()) {
            MaterialIssueLine issueLine = line.getIssueLineId() == null
                    ? null : issueLineMapper.selectById(line.getIssueLineId());
            if (issueLine == null || !issueId.equals(issueLine.getIssueId())) {
                throw new BusinessException(ErrorCode.MATERIAL_SCRAP_EXCEEDED,
                        "报废行 " + line.getIssueLineId() + " 不属于领料单 " + issue.getDocNo());
            }
            if (!ISSUED.equals(issueLine.getStatus()) && !"PARTIAL_RETURNED".equals(issueLine.getStatus())
                    && !"RETURNED".equals(issueLine.getStatus())) {
                throw new BusinessException(ErrorCode.MATERIAL_SCRAP_EXCEEDED,
                        "领料行 " + issueLine.getLineNo() + " 未发放，不能报废");
            }
            // M67：序列号物料的报废必须点在具体号上，数量由号数决定
            String serialNos = serialIssueSupport.resolveForWriteOff(issueLine, line.getSerialNos(),
                    usedSerials, "报废");
            if (serialNos != null) {
                List<String> parsed = SerialNos.parse(serialNos);
                serialIssueSupport.assertCountMatch(parsed, line.getQty(), label(issueLine));
                line.setQty(BigDecimal.valueOf(parsed.size()));
            }
            BigDecimal qty = line.getQty();
            if (qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "报废数量必须大于 0");
            }
            BigDecimal available = available(issueLine);
            if (qty.compareTo(available) > 0) {
                throw new BusinessException(ErrorCode.MATERIAL_SCRAP_EXCEEDED,
                        "物料 " + label(issueLine) + " 可报废 " + plain(available) + "，本次报 " + plain(qty));
            }
            if (StringUtils.hasText(line.getReason()) && !ScrapReasons.isKnown(line.getReason())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "物料 " + label(issueLine) + " 的报废原因 " + line.getReason()
                                + " 不在可选范围（" + ScrapReasons.allowedText() + "）");
            }
            issueLines.add(issueLine);
            lineSerialNos.add(serialNos);
        }

        MaterialScrap header = new MaterialScrap();
        header.setDocNo(nextDocNo());
        header.setWorkOrderId(issue.getWorkOrderId());
        header.setWorkOrderDocNo(issue.getWorkOrderDocNo());
        header.setIssueId(issue.getId());
        header.setIssueDocNo(issue.getDocNo());
        header.setScrapTime(LocalDateTime.now());
        header.setScrappedBy(SecurityUtils.currentUserId());
        header.setStatus(SCRAPPED);
        header.setRemark(request.getRemark());
        save(header);

        List<MaterialScrapLine> saved = new ArrayList<>();
        int lineNo = 1;
        for (int i = 0; i < request.getLines().size(); i++) {
            MaterialScrapRequest.Line req = request.getLines().get(i);
            MaterialIssueLine issueLine = issueLines.get(i);
            String reason = StringUtils.hasText(req.getReason()) ? req.getReason() : ScrapReasons.OTHER;

            MaterialScrapLine line = new MaterialScrapLine();
            line.setScrapId(header.getId());
            line.setDocNo(header.getDocNo());
            line.setLineNo(lineNo++);
            line.setIssueLineId(issueLine.getId());
            line.setMaterialId(issueLine.getMaterialId());
            line.setMaterialCode(issueLine.getMaterialCode());
            line.setBatchId(issueLine.getBatchId());
            line.setSerialNos(lineSerialNos.get(i));
            line.setQty(req.getQty());
            line.setScrapReason(reason);
            line.setRemark(req.getRemark());
            // 只写谱系边：不动批次余量，也不推 ERP；序列号物料本地无批次桶（D3），不写边
            if (issueLine.getBatchId() != null && line.getSerialNos() == null) {
                String batchNo = consumePort.scrapForIssue(issueLine.getBatchId(), issueLine.getMaterialId(),
                        req.getQty(), issue.getWorkOrderId(), issueLine.getOperationTaskId(),
                        "报废 " + header.getDocNo() + " " + ScrapReasons.label(reason));
                line.setBatchNo(batchNo);
            }
            scrapLineMapper.insert(line);
            saved.add(line);

            // 条件更新兜并发：更新 0 行说明可报废额度被别的动作抢走
            if (issueLineMapper.addScrappedQty(issueLine.getId(), req.getQty()) == 0) {
                throw new BusinessException(ErrorCode.MATERIAL_SCRAP_EXCEEDED,
                        "物料 " + label(issueLine) + " 的可报废量已被其它单据占用，请刷新后重试");
            }
        }

        return detail(header.getId());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public MaterialScrapDetail reverse(Long scrapId) {
        MaterialScrap header = getById(scrapId);
        if (header == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "报废单不存在");
        }
        // States.assertTransition 对 from==to 是幂等放行，而重复冲销会二次减回已报废数量，
        // 必须在进状态机之前显式拒掉（与「已红冲不能再红冲」同口径）
        if (REVERSED.equals(header.getStatus())) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION,
                    "报废单 " + header.getDocNo() + " 已冲销，不能重复冲销");
        }
        States.assertTransition(States.MATERIAL_SCRAP, "报废单", header.getStatus(), REVERSED);

        List<MaterialScrapLine> lines = scrapLineMapper.selectList(Wrappers.<MaterialScrapLine>lambdaQuery()
                .eq(MaterialScrapLine::getScrapId, scrapId).orderByAsc(MaterialScrapLine::getLineNo));
        for (MaterialScrapLine line : lines) {
            if (line.getBatchId() != null && line.getSerialNos() == null) {
                consumePort.reverseScrapForIssue(line.getBatchId(), line.getMaterialId(), line.getQty(),
                        header.getWorkOrderId(), null, "报废冲销 " + header.getDocNo());
            }
            if (issueLineMapper.subtractScrappedQty(line.getIssueLineId(), line.getQty()) == 0) {
                throw new BusinessException(ErrorCode.MATERIAL_SCRAP_EXCEEDED,
                        "报废行 " + line.getLineNo() + " 的已报废数量已被其它单据改动，请刷新后重试");
            }
        }
        header.setStatus(REVERSED);
        updateById(header);
        return detail(scrapId);
    }

    @Override
    public List<MaterialScrap> listByIssue(Long issueId) {
        return list(Wrappers.<MaterialScrap>lambdaQuery()
                .eq(MaterialScrap::getIssueId, issueId)
                .orderByDesc(MaterialScrap::getId));
    }

    @Override
    public MaterialScrapDetail detail(Long id) {
        MaterialScrap header = getById(id);
        if (header == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "报废单不存在");
        }
        List<MaterialScrapLine> lines = scrapLineMapper.selectList(Wrappers.<MaterialScrapLine>lambdaQuery()
                .eq(MaterialScrapLine::getScrapId, id).orderByAsc(MaterialScrapLine::getLineNo));
        // 原因中文名不落库，读取时统一补（码表只有 ScrapReasons 一处）
        lines.forEach(line -> line.setScrapReasonLabel(ScrapReasons.label(line.getScrapReason())));
        return new MaterialScrapDetail(header, lines);
    }

    // ---------------------------------------------------------------- 内部

    /** 可报废量 = 已发 − 已退 − 已报废（与退料共用同一个池） */
    private BigDecimal available(MaterialIssueLine line) {
        BigDecimal issued = line.getIssueQty() == null ? BigDecimal.ZERO : line.getIssueQty();
        BigDecimal returned = line.getReturnedQty() == null ? BigDecimal.ZERO : line.getReturnedQty();
        BigDecimal scrapped = line.getScrappedQty() == null ? BigDecimal.ZERO : line.getScrappedQty();
        BigDecimal left = issued.subtract(returned).subtract(scrapped);
        return left.signum() > 0 ? left : BigDecimal.ZERO;
    }

    private String label(MaterialIssueLine line) {
        return StringUtils.hasText(line.getMaterialCode())
                ? line.getMaterialCode() : String.valueOf(line.getMaterialId());
    }

    private String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    /** 单号：SC + yyyyMMdd + 4 位当日序号 */
    private String nextDocNo() {
        String head = "SC" + LocalDate.now().format(DATE);
        long count = count(Wrappers.<MaterialScrap>lambdaQuery()
                .likeRight(MaterialScrap::getDocNo, head));
        return head + String.format("%04d", count + 1);
    }
}
