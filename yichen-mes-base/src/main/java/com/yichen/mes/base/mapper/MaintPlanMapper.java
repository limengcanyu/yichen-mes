package com.yichen.mes.base.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.base.entity.MaintPlan;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface MaintPlanMapper extends BaseMapper<MaintPlan> {

    /**
     * 定时任务用：跨租户扫「开了自动生成的计划」落在哪些租户上（M42）。
     *
     * <p>为什么不用 {@code sys_tenant}：要处理的集合就是「有计划且开了自动生成的租户」，
     * 拿全量租户表来循环会白跑那些一台设备都没有的租户。
     * 调用方必须先 {@code InterceptorIgnoreHelper} 关掉租户条件，否则这里会被拼上当前 tenant_id。
     */
    @Select("SELECT DISTINCT tenant_id FROM base_maint_plan WHERE deleted = FALSE AND auto_generate = TRUE")
    List<Long> selectTenantsWithAutoGenerate();
}
