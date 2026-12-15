export function compactTimestampFormatter(locale?: string, timeZone?: string) {
  const dateFormat = new Intl.DateTimeFormat(locale, {
    timeZone, year: 'numeric', month: '2-digit', day: '2-digit',
  });
  const timeFormat = new Intl.DateTimeFormat(locale, {
    timeZone, hour: '2-digit', minute: '2-digit', second: '2-digit',
  });
  return (date: Date) => `${dateFormat.format(date)} ${timeFormat.format(date)}`;
}

const formatTimestamp = compactTimestampFormatter();
const isoInstant = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/;

export function LocalTimestamp({ value, fallback = null }: { value: unknown; fallback?: string | null }) {
  let date: Date;
  let original: string | undefined;
  if (typeof value === 'number' && Number.isSafeInteger(value)) {
    date = new Date(value); // Epoch milliseconds.
  } else if (typeof value === 'string' && isoInstant.test(value)) {
    original = value;
    // Date only needs millisecond precision for display; keep the exact value in the title.
    date = new Date(value.replace(/(\.\d{3})\d+/, '$1'));
  } else {
    return fallback;
  }
  if (!Number.isFinite(date.getTime())) { return fallback; }
  const iso = date.toISOString();
  return <time dateTime={iso} title={original ?? iso}>{formatTimestamp(date)}</time>;
}
