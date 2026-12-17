package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.execution.dto.MaterialScrapDetail;
import com.yichen.mes.execution.dto.MaterialScrapRequest;
import com.yichen.mes.execution.entity.MaterialScrap;

import java.util.List;

/** 生产报废（M20）：按领料行报报废，只记账不动库存 */
public interface MaterialScrapService extends IService<MaterialScrap> {

    /** 报废过账：一次过账，无草稿 */
    MaterialScrapDetail post(Long issueId, MaterialScrapRequest request);

    /** 报废冲销（对标 SAP 552）：置 REVERSED 并减回已报废数量 */
    MaterialScrapDetail reverse(Long scrapId);

    /** 某张领料单的报废记录 */
    List<MaterialScrap> listByIssue(Long issueId);

    /** 报废单详情：头 + 行（行补原因中文） */
    MaterialScrapDetail detail(Long id);
}
