import type { SessionActivity } from '../api/useSessionsActivity';

const labels = {
  APPROVAL: 'Approval needed',
  QUESTION: 'Question pending',
  WAITING: 'Waiting',
  WORKING: 'Working',
};

export function SessionActivityBadge({ activity, showMessage = false }: { activity?: SessionActivity; showMessage?: boolean }) {
  if (!activity) { return null; }
  const label = labels[activity.state];
  const detail = activity.message && activity.message !== label ? `${label}: ${activity.message}` : label;
  const needsInput = activity.state === 'APPROVAL' || activity.state === 'QUESTION';
  return <span className="min-w-0 truncate rounded border px-1 text-[11px]"
    style={{ color: needsInput ? 'var(--yca-warning)' : 'var(--yca-accent)' }} title={detail}>
    {showMessage ? detail : label}
  </span>;
}
