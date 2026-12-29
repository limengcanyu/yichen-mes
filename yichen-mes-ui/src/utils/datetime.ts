/**
 * 日期时间展示统一口径。
 *
 * 后端 LocalDateTime 直出形如 `2026-12-17T20:12:20.645277`，
 * 直接绑到表格列会带出 `T`、微秒并在窄列里折行。列表统一截到秒或分钟；
 * 不做时区转换——后端返回的是本地时间字面量，与历史各页 fmtTime 行为一致。
 */

/** 日期时间：默认截到秒（yyyy-MM-dd HH:mm:ss）；withSeconds=false 截到分钟。空值显示占位符。 */
export function formatDateTime(
  value?: string | number | Date | null,
  withSeconds = true,
  placeholder = '-'
): string {
  if (value === null || value === undefined || value === '') return placeholder
  const text = value instanceof Date ? toLocalText(value) : String(value)
  return text.replace('T', ' ').slice(0, withSeconds ? 19 : 16)
}

/** 纯日期：取 yyyy-MM-dd（兼容误传带时间的串）。 */
export function formatDate(
  value?: string | number | Date | null,
  placeholder = '-'
): string {
  if (value === null || value === undefined || value === '') return placeholder
  const text = value instanceof Date ? toLocalText(value) : String(value)
  return text.slice(0, 10)
}

function toLocalText(d: Date): string {
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ` +
    `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}
