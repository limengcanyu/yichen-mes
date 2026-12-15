package com.yichen.mes.trace.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.entity.GenealogyEdge;
import com.yichen.mes.trace.mapper.BatchMapper;
import com.yichen.mes.trace.mapper.GenealogyEdgeMapper;
import com.yichen.mes.trace.service.TraceService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 追溯服务实现：基于谱系边做 BFS 正反向遍历。
 * 为防止脏数据成环导致死循环，遍历时记录 visited 集合。
 */
@Service
@RequiredArgsConstructor
public class TraceServiceImpl implements TraceService {

    private final GenealogyEdgeMapper edgeMapper;
    private final BatchMapper batchMapper;

    @Override
    public List<Map<String, Object>> forward(Long batchId) {
        mustExist(batchId);
        return bfs(batchId, true);
    }

    @Override
    public List<Map<String, Object>> backward(Long batchId) {
        mustExist(batchId);
        return bfs(batchId, false);
    }

    @Override
    public Map<String, Object> graph(Long batchId) {
        mustExist(batchId);
        // 收集中心节点 + 上下游各一层以上的全部可达节点
        Set<Long> nodeIds = new LinkedHashSet<>();
        nodeIds.add(batchId);
        List<GenealogyEdge> allEdges = edgeMapper.selectList(Wrappers.emptyWrapper());
        collectNeighbors(batchId, allEdges, true, nodeIds);
        collectNeighbors(batchId, allEdges, false, nodeIds);

        // 仅保留两端都在 nodeIds 内的边
        List<Map<String, Object>> edges = allEdges.stream()
                .filter(e -> (e.getInputBatchId() != null && nodeIds.contains(e.getInputBatchId()))
                        && (e.getOutputBatchId() != null && nodeIds.contains(e.getOutputBatchId())))
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", e.getId());
                    m.put("source", e.getInputBatchId());
                    m.put("target", e.getOutputBatchId());
                    m.put("qty", e.getQty());
                    m.put("edgeType", e.getEdgeType());
                    m.put("occurredAt", e.getOccurredAt());
                    return m;
                }).collect(Collectors.toList());

        List<Map<String, Object>> nodes = nodeIds.stream().map(id -> {
            Batch b = batchMapper.selectById(id);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("batchNo", b == null ? null : b.getBatchNo());
            m.put("materialCode", b == null ? null : b.getMaterialCode());
            m.put("batchType", b == null ? null : b.getBatchType());
            m.put("qty", b == null ? null : b.getQty());
            m.put("status", b == null ? null : b.getStatus());
            return m;
        }).collect(Collectors.toList());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nodes", nodes);
        result.put("edges", edges);
        return result;
    }

    /** BFS 遍历：forward=true 沿 output 方向（投入→产出），false 沿 input 方向（产出→投入） */
    private List<Map<String, Object>> bfs(Long startId, boolean forward) {
        List<GenealogyEdge> edges = edgeMapper.selectList(Wrappers.emptyWrapper());
        Set<Long> visited = new LinkedHashSet<>();
        Deque<Long> queue = new ArrayDeque<>();
        queue.add(startId);
        visited.add(startId);
        List<Map<String, Object>> result = new ArrayList<>();

        while (!queue.isEmpty()) {
            Long current = queue.poll();
            List<GenealogyEdge> matched = edges.stream().filter(e ->
                    forward ? current.equals(e.getInputBatchId()) : current.equals(e.getOutputBatchId())
            ).collect(Collectors.toList());
            for (GenealogyEdge e : matched) {
                Long next = forward ? e.getOutputBatchId() : e.getInputBatchId();
                if (next == null || !visited.add(next)) {
                    continue;
                }
                Batch batch = batchMapper.selectById(next);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("batchId", next);
                m.put("batchNo", batch == null ? null : batch.getBatchNo());
                m.put("materialCode", batch == null ? null : batch.getMaterialCode());
                m.put("batchType", batch == null ? null : batch.getBatchType());
                m.put("qty", e.getQty());
                m.put("edgeType", e.getEdgeType());
                m.put("occurredAt", e.getOccurredAt());
                result.add(m);
                queue.add(next);
            }
        }
        return result;
    }

    private void collectNeighbors(Long startId, List<GenealogyEdge> edges, boolean forward, Set<Long> nodeIds) {
        Deque<Long> queue = new ArrayDeque<>();
        queue.add(startId);
        Set<Long> visited = new HashSet<>(nodeIds);
        while (!queue.isEmpty()) {
            Long current = queue.poll();
            for (GenealogyEdge e : edges) {
                Long next = forward ? (current.equals(e.getInputBatchId()) ? e.getOutputBatchId() : null)
                        : (current.equals(e.getOutputBatchId()) ? e.getInputBatchId() : null);
                if (next != null && visited.add(next)) {
                    nodeIds.add(next);
                    queue.add(next);
                }
            }
        }
    }

    private void mustExist(Long batchId) {
        if (batchId == null || batchMapper.selectById(batchId) == null) {
            throw new BusinessException(ErrorCode.BATCH_NOT_FOUND);
        }
    }
}
