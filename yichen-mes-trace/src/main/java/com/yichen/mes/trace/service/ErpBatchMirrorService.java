package com.yichen.mes.trace.service;

import com.yichen.mes.trace.dto.BatchCandidate;
import com.yichen.mes.trace.dto.BatchCandidateView;

/**
 * ERP 批次按需镜像（M112）：领料选批时候选清单的数据源。
 *
 * <p>设计意图与三条硬规则见 {@code docs/erp-batch-mirror-design.md}：
 * <ol>
 *   <li>ERP 是库存真值：镜像批次的 {@code remainingQty} 是快照，<b>不参与充足性拦截</b>；</li>
 *   <li>ERP 不可达不报错：返回本地存量并标 {@code stale}（查不到就放行留痕）；</li>
 *   <li>只镜像真实批次桶，{@code DEFAULT} 永远不代表一个批次。</li>
 * </ol>
 */
public interface ErpBatchMirrorService {

    /**
     * 取某物料在某仓的选批候选：先按需拉 ERP 并同步进本地批次台账，再与本地手工批次合并返回。
     *
     * <p>FEFO 排序（先到期先出、无到期日排最后、同组按批号），ERP 行在前、手工行在后。
     */
    BatchCandidateView listForIssue(Long materialId, Long warehouseId);

    /**
     * 把手工作批次「认领」为 ERP 批次（同名冲突的人工解法）。
     *
     * <p>为什么必须由人触发：M111 的出库降级回写会用 ERP 批号建本地手工行，于是同名冲突在真机是常态；
     * 自动认领会把「这条谱系属于谁」这件事实悄悄改掉。认领前会先向 ERP 核实该批号确实存在——
     * 否则人可以把任意手工批次标成 ERP，等于让 {@code source} 这个字段失去意义。
     *
     * <p>只改来源语义与快照值（来源/余量/效期/状态/同步时刻），<b>不动 {@code qty} 与谱系</b>。
     */
    BatchCandidate adopt(Long batchId);
}
