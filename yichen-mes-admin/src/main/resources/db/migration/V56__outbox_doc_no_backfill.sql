-- M107：历史 Outbox 事件补 doc_no（M106 遗留）
-- M106 起事件写入点会落 doc_no（工单号 / 领料单号 / 退料单号），在此之前写入的事件 doc_no 为空，
-- 导致「MES ↔ ERP 出入库对账」把这些已成功推送的历史单报成「缺事件」。
--
-- 三条约束（见 docs/material-cost-gap-design.md §7）：
--   1. 必须 DO 块逐行 + EXCEPTION：payload 是 TEXT，`payload::jsonb` 遇到非法 JSON 会抛错让整个迁移失败；
--   2. length(v) <= 32：doc_no 是 VARCHAR(32)，超长会 value too long；
--   3. 只补 NULL，已有值不动（否则会覆盖 M106 之后写入的正确值）。
DO $$
DECLARE
    r RECORD;
    v TEXT;
BEGIN
    FOR r IN SELECT id, payload FROM sys_outbox WHERE doc_no IS NULL AND payload IS NOT NULL LOOP
        BEGIN
            v := COALESCE((r.payload::jsonb) ->> 'issueDocNo',     -- MATERIAL_ISSUED / MATERIAL_RETURNED
                          (r.payload::jsonb) ->> 'docNo',          -- WO_COMPLETED
                          (r.payload::jsonb) ->> 'workOrderDocNo'); -- INSPECTION_DECIDED
            IF v IS NOT NULL AND length(v) <= 32 THEN
                UPDATE sys_outbox SET doc_no = v WHERE id = r.id;
            END IF;
        EXCEPTION WHEN others THEN
            NULL;
        END;
    END LOOP;
END $$;

COMMENT ON COLUMN sys_outbox.doc_no IS '业务单号（M106 起写入；M107 的 V56 回填了历史事件）';
