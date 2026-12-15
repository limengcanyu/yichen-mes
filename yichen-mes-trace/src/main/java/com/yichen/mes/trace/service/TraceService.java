package com.yichen.mes.trace.service;

import java.util.List;
import java.util.Map;

/** 追溯服务：正向（投入→成品）、反向（成品→投入）、谱系图 */
public interface TraceService {

    /** 正向追溯：从原料批次出发，找到所有下游产出批次 */
    List<Map<String, Object>> forward(Long batchId);

    /** 反向追溯：从成品批次出发，找到所有上游投入批次 */
    List<Map<String, Object>> backward(Long batchId);

    /** 谱系图：返回以指定批次为中心的 nodes + edges（D3 可用结构） */
    Map<String, Object> graph(Long batchId);
}
