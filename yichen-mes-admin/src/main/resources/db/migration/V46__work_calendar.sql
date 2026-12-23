-- M36-A 工作日历二期：多班次 + 节假日例外
-- 只建表、不灌数据：既有日历继续走 base_calendar.day_start/day_minutes 的兜底单班，
-- 升级后 APS/RCCP 结果逐位不变（见 docs/work-calendar-design.md D11）。

CREATE TABLE base_calendar_shift (
  id           BIGINT PRIMARY KEY,
  tenant_id    BIGINT NOT NULL DEFAULT 0,
  doc_no       VARCHAR(32),
  version      INTEGER DEFAULT 0,
  status       VARCHAR(16) DEFAULT 'ENABLED',
  calendar_id  BIGINT NOT NULL,
  seq          INTEGER NOT NULL DEFAULT 1,
  code         VARCHAR(32) NOT NULL,
  name         VARCHAR(64),
  start_time   CHAR(5) NOT NULL,
  minutes      INTEGER NOT NULL,
  enabled      BOOLEAN NOT NULL DEFAULT TRUE,
  created_by   BIGINT,
  created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by   BIGINT,
  updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted      BOOLEAN DEFAULT FALSE,
  remark       VARCHAR(500),
  CONSTRAINT ck_cal_shift_minutes CHECK (minutes BETWEEN 1 AND 1440)
);
CREATE INDEX idx_cal_shift_calendar ON base_calendar_shift(calendar_id);

COMMENT ON TABLE base_calendar_shift IS '工作日历班次（一天可多班；start_time + minutes，允许跨夜）';
COMMENT ON COLUMN base_calendar_shift.minutes IS '班次时长（分钟），1..1440；start+minutes 可越过 24:00 表示跨夜班';

CREATE TABLE base_calendar_exception (
  id                  BIGINT PRIMARY KEY,
  tenant_id           BIGINT NOT NULL DEFAULT 0,
  doc_no              VARCHAR(32),
  version             INTEGER DEFAULT 0,
  status              VARCHAR(16) DEFAULT 'ENABLED',
  calendar_id         BIGINT NOT NULL,
  exception_date      DATE NOT NULL,
  type                VARCHAR(8) NOT NULL,
  override_start_time CHAR(5),
  work_minutes        INTEGER,
  created_by          BIGINT,
  created_time        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_by          BIGINT,
  updated_time        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  deleted             BOOLEAN DEFAULT FALSE,
  remark              VARCHAR(200),
  CONSTRAINT ck_cal_exc_type CHECK (type IN ('OFF','ON')),
  CONSTRAINT ck_cal_exc_minutes CHECK (work_minutes IS NULL OR work_minutes BETWEEN 1 AND 1440)
);
CREATE UNIQUE INDEX uk_cal_exc_date ON base_calendar_exception(tenant_id, calendar_id, exception_date)
  WHERE deleted = FALSE;
CREATE INDEX idx_cal_exc_calendar ON base_calendar_exception(calendar_id, exception_date);

COMMENT ON TABLE base_calendar_exception IS '工作日历日期例外（OFF=停班，ON=上班；ON 可用 override_start_time/work_minutes 表达半日班）';
