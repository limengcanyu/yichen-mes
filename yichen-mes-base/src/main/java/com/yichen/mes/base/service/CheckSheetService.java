package com.yichen.mes.base.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.base.dto.CheckResultInput;
import com.yichen.mes.base.entity.CheckSheet;

import java.time.LocalDate;
import java.util.List;

/**
 * 设备点检单（M39）：从模板生成 → 录结果 → 提交（单向）→ NG 转维修任务。
 *
 * <p>点检不中断生产，不写设备状态与停机区间；NG 的闭环是把 M38 的 {@code CORRECTIVE} 任务转出来。
 */
public interface CheckSheetService extends IService<CheckSheet> {

    /**
     * @param only {@code NG_UNHANDLED} = 只看「已提交、有 NG、还有 NG 行未转任务」的单
     */
    IPage<CheckSheet> page(long pageNum, long pageSize, String status, Long equipmentId, String only);

    /** 详情：带结果行（按 seq 升序） */
    CheckSheet detail(Long id);

    /** 按模板生成点检单：项目快照进结果行，状态 DRAFT */
    CheckSheet generate(Long templateId, LocalDate checkDate, String shiftCode);

    /** 保存结果（仅 DRAFT）：只改 result / remark */
    void saveResults(Long id, List<CheckResultInput> rows);

    /** 提交：必检项必须已填、NG 必须写备注，算 ng_count 后置 SUBMITTED（不可改） */
    void submit(Long id);

    /** 删除：仅 DRAFT 可删（删后同一天同一班次可以重新生成） */
    void delete(Long id);

    /** NG 行转维修任务（M38 CORRECTIVE），回写 handled_task_*；同一行只能转一次 */
    Long convertToTask(Long sheetId, Long resultId);
}
