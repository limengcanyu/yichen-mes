package com.yichen.mes.common;

import lombok.Getter;

/**
 * 错误码分段：
 * 10000-19999 通用 / 20000-29999 平台 / 30000-39999 业务 / 40000+ 集成
 */
@Getter
public enum ErrorCode {

    SUCCESS(0, "success"),

    PARAM_ERROR(10001, "参数错误"),
    NOT_LOGIN(10002, "未登录"),
    NO_PERMISSION(10003, "无权限"),
    NOT_FOUND(10004, "资源不存在"),
    SYSTEM_ERROR(10005, "系统错误"),

    USER_NOT_FOUND(20001, "用户不存在"),
    PASSWORD_ERROR(20002, "密码错误"),

    // 业务段预留给各模块，示例：
    WORK_ORDER_STATUS_ERROR(30001, "工单状态不允许该操作"),
    INSUFFICIENT_MATERIAL(30002, "物料不足"),
    ILLEGAL_TRANSITION(30003, "非法状态迁移"),
    OPERATION_SEQ_ERROR(30004, "前序工序未完成，不可开工"),
    QTY_OVERFLOW(30005, "累计报工数量超出计划数量"),
    TASK_STATUS_ERROR(30006, "工序任务状态不允许该操作"),
    ROUTING_UNUSABLE(30007, "工艺路线版本不可用（已归档或不存在）"),
    REPORT_ALREADY_CONFIRMED(30008, "报工单已确认，不可修改，请走冲销流程"),
    TASK_INCOMPLETE(30009, "工序数量未报完，不可完工"),
    ORDER_INCOMPLETE(30010, "存在未完工的工序任务，不可完工"),
    EXCEPTION_REQUIRED(30011, "必须先登记异常事件"),
    EXCEPTION_NOT_CLOSED(30012, "关联异常事件未关闭，不可恢复"),
    BATCH_STATUS_ERROR(30013, "批次状态不允许该操作"),
    BATCH_QTY_ERROR(30014, "批次数量不足或超出范围"),
    BATCH_CYCLE(30015, "谱系关系成环，禁止写入"),
    BATCH_NOT_FOUND(30016, "批次不存在"),
    INSPECTION_REQUIRED(30017, "关键工序检验未通过，不可完工"),
    INSPECTION_ITEM_MISSING(30018, "检验项未全部记录，不可判定"),
    INSPECTION_JUDGE_ERROR(30019, "检验判定错误：NG 项必须判 FAIL"),
    INSPECTION_CONCESSION_ERROR(30020, "让步接收需审批人和原因"),
    INSPECTION_REVIEW_ERROR(30021, "审核人不可与检验人相同"),
    NCR_REWORK_REINSPECT_REQUIRED(30022, "返工品必须有复检合格单才可关闭"),
    NCR_STATUS_ERROR(30023, "NCR 状态不允许该操作"),
    NCR_NOT_FOUND(30024, "NCR 不存在"),
    MATERIAL_ISSUE_STATUS_ERROR(30025, "领料单状态不允许该操作"),
    MATERIAL_ISSUE_OVER_REQUIRED(30026, "累计发料超出需求量"),
    MATERIAL_BATCH_MISMATCH(30027, "批次与物料不匹配"),
    OUTBOX_RETRY_REJECTED(30028, "该事件状态不允许重投"),
    BOM_ALREADY_ACTIVE(30029, "该产品已有生效 BOM，请先归档旧版本"),
    BOM_CYCLE(30030, "BOM 结构成环"),
    BOM_STATUS_ERROR(30031, "BOM 状态不允许该操作"),
    MATERIAL_SHORTAGE(30032, "物料不齐套，缺料时不能下达"),
    BACKFLUSH_FAILED(30033, "倒冲失败，请检查 BOM 与批次库存"),
    BACKFLUSH_NO_GAP(30036, "该倒冲流水没有可补的缺口"),
    BACKFLUSH_GAP_ON_COMPLETE(30039, "存在未清倒冲缺口，不可完工"),
    MATERIAL_RETURN_EXCEEDED(30034, "退料数量超出可退量"),
    MATERIAL_RETURN_CONFLICT(30035, "该领料单已有退料记录，不能整单红冲"),
    MATERIAL_SCRAP_EXCEEDED(30040, "报废数量超出可报废量"),
    APS_PLAN_STATUS_ERROR(30041, "排程方案状态不允许该操作"),
    STOP_REASON_IN_USE(30042, "停机原因已被停机记录引用，请改为停用"),
    COLLECTOR_AUTH_FAILED(30037, "采集设备认证失败"),
    COLLECTOR_SIGNAL_INVALID(30038, "采集信号不合法"),

    // M66 序列号采集（完工入库带号）
    SERIAL_REQUIRED(30043, "按序列号管理的物料必须逐台给号"),
    SERIAL_QTY_MISMATCH(30044, "序列号个数与完工数量不一致"),
    SERIAL_DUPLICATED(30045, "序列号重复"),
    SERIAL_INVALID(30046, "序列号非法"),
    BACKFLUSH_SERIAL_NOT_SUPPORTED(30047, "按序列号管理的物料不支持倒冲"),
    OUTBOX_REVOKE_REJECTED(30048, "该事件不允许撤销本地单据"),
    BATCH_VOID_REJECTED(30049, "该批次不允许停用"),
    BATCH_ERP_BUCKET_MISSING(30050, "批次在 ERP 无此批号桶，请改选 ERP 批次"),

    ERP_UNAVAILABLE(40001, "ERP 不可用"),
    ERP_AUTH_FAILED(40002, "ERP 认证失败"),
    ERP_DATA_NOT_FOUND(40003, "ERP 数据不存在");

    private final int code;
    private final String message;

    ErrorCode(int code, String message) {
        this.code = code;
        this.message = message;
    }
}
