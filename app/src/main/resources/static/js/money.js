// Rupee string -> integer paise WITHOUT floating point (<= 7 rupee digits stays far below 2^53). Server re-validates.
export function rupeesToPaise(input) {
  const m = /^(\d{1,7})(?:\.(\d{1,2}))?$/.exec(String(input).trim());
  if (!m) return null;
  return Number(m[1]) * 100 + Number((m[2] ?? '').padEnd(2, '0'));
}
