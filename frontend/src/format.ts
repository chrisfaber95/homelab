// Time and number texts of the pages (English since 2026-11-29; originally the Dutch output of the Python helpers in overview.py).

export const DAYS = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"] as const;

const pad = (n: number): string => String(n).padStart(2, "0");

interface Local {
  y: number;
  m: number;
  d: number;
  h: number;
  min: number;
  weekday: number; // 0 = Monday
}

const WEEKDAY: Record<string, number> = { Mon: 0, Tue: 1, Wed: 2, Thu: 3, Fri: 4, Sat: 5, Sun: 6 };

/** The date and time of an instant in a time zone (the inbox's JOB_TIMEZONE). */
export function localParts(date: Date, timeZone: string): Local {
  const parts = Object.fromEntries(
    new Intl.DateTimeFormat("en-US", {
      timeZone, hourCycle: "h23", weekday: "short", year: "numeric", month: "numeric", day: "numeric",
      hour: "numeric", minute: "numeric",
    }).formatToParts(date).map((p) => [p.type, p.value]),
  );
  return {
    y: Number(parts.year), m: Number(parts.month), d: Number(parts.day), h: Number(parts.hour),
    min: Number(parts.minute), weekday: WEEKDAY[parts.weekday ?? ""] ?? 0,
  };
}

export function clockTime(date: Date, timeZone: string): string {
  const l = localParts(date, timeZone);
  return `${pad(l.h)}:${pad(l.min)}`;
}

/** '16-11 07:00': the short date and time of the task lists. */
export function shortDate(date: Date, timeZone: string): string {
  const l = localParts(date, timeZone);
  return `${pad(l.d)}-${pad(l.m)} ${pad(l.h)}:${pad(l.min)}`;
}

/** 'today 07:00', 'tomorrow 07:00', 'yesterday 22:10', 'Wed 07:00'; within a week, otherwise with the date. */
export function dayTime(date: Date, timeZone: string, now: Date = new Date()): string {
  const l = localParts(date, timeZone);
  const n = localParts(now, timeZone);
  const delta = Math.round((Date.UTC(l.y, l.m - 1, l.d) - Date.UTC(n.y, n.m - 1, n.d)) / 86_400_000);
  const named: Record<number, string> = { 0: "today", 1: "tomorrow", [-1]: "yesterday" };
  const word = named[delta] ?? `${DAYS[l.weekday]}${Math.abs(delta) < 7 ? "" : ` ${pad(l.d)}-${pad(l.m)}`}`;
  return `${word} ${pad(l.h)}:${pad(l.min)}`;
}

export function minutesText(m: number): string {
  return m >= 60 ? `${Math.floor(m / 60)} h ${pad(m % 60)} min` : `${m} min`;
}

/** How long something has been running: '12 s', '5 min', '1 h 5 min'. */
export function elapsed(iso: string, now: number = Date.now()): string {
  const s = Math.max(0, Math.round((now - Date.parse(iso)) / 1000));
  if (s < 60) return `${s} s`;
  const m = Math.floor(s / 60);
  return m < 60 ? `${m} min` : `${Math.floor(m / 60)} h ${m % 60} min`;
}

/** Weekday and date of an ISO date ('2026-11-16') as the usage bars label them: 'Mon 16-11'. */
export function dayLabel(isoDate: string): { weekday: string; short: string } {
  const [y = 0, m = 1, d = 1] = isoDate.split("-").map(Number);
  const wd = (new Date(Date.UTC(y, m - 1, d)).getUTCDay() + 6) % 7;
  return { weekday: DAYS[wd] ?? "", short: `${DAYS[wd]} ${pad(d)}-${pad(m)}` };
}
