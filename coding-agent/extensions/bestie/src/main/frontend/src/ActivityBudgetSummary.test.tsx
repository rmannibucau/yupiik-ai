import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { configureWebTransport } from '@shared/api/transport';
import { ManagementPage } from './BestiePages';

let container: HTMLDivElement;
let root: Root;
beforeEach(() => {
  (globalThis as Record<string, unknown>).IS_REACT_ACT_ENVIRONMENT = true;
  container = document.createElement('div');
  document.body.append(container);
  root = createRoot(container);
});
afterEach(async () => {
  await act(async () => root.unmount());
  container.remove();
  configureWebTransport();
  vi.restoreAllMocks();
});

async function display(budgets: Record<string, unknown>) {
  const transport = vi.fn(async (_input: unknown, init?: RequestInit) => {
    expect(init?.method).not.toBe('POST');
    return new Response(JSON.stringify({ page: 'activity', revision: '7', status: 'partial', message: 'Observations only', actions: [], rows: [{
      id: 'activity', revision: '7', title: 'Activity', actions: [], fields: { budgets, refreshIntervalMillis: 60000 },
    }] }));
  });
  const before = JSON.stringify(budgets);
  configureWebTransport(transport as typeof fetch);
  await act(async () => root.render(<ManagementPage page="activity" />));
  await act(async () => { await Promise.resolve(); });
  expect(JSON.stringify(budgets)).toBe(before);
  expect(transport).toHaveBeenCalledTimes(1);
  const section = container.querySelector<HTMLDetailsElement>('[aria-label="Budget and schedule observations"]')!;
  expect(section.open).toBe(false);
  expect([...section.querySelectorAll('details')].every(detail => !detail.open)).toBe(true);
  return section;
}

it('renders recorded budgets, qualifiers and pending metadata without computing unknown next occurrences', async () => {
  const metric = { consumed: 3, reserved: 5, uncertain: 5, ceiling: 20, remaining: 12, status: 'recorded-accounting-not-spending-permission' };
  const section = await display({ status: 'partial', sampledAt: '2026-12-02T00:00:00Z', revision: 7, configurationRevision: 'config-r2',
    configuredMaxWorkerSlots: 1, workerLimitStatus: 'configured-not-runtime-acknowledged',
    learning: { status: 'last-recorded', day: '2026-12-02', timezone: 'UTC', requests: metric, micros: metric,
      tokens: { status: 'unknown', reasons: ['UNQUALIFIED-token-usage-and-remaining-unknown'] }, tokenQualification: 'UNQUALIFIED',
      assessmentReceipts: { status: 'last-recorded', recordedReceipts: 4, asOf: '2026-12-01T23:00:00Z', backlog: null,
        freshness: 'unknown-current-context-not-revalidated', capacityBlocked: null, reasons: ['no-source-discovery-on-activity-refresh'] } },
    tasks: { status: 'last-recorded', requests: metric, inputTokens: metric, outputTokens: metric },
    schedules: { status: 'partial', revision: 7, activeWorkerSlots: 1, nextTaskOccurrence: null, nextLearningOccurrence: null,
      records: [{ id: '<img src=x>', kind: 'learning', pendingOccurrence: 'pending-hour', pendingInstant: '2026-12-02T01:00:00Z', coalesced: true }],
      learningCadence: { status: 'last-recorded-cadence-not-scheduled-occurrence', nextEligible: '2026-12-02T02:00:00Z' } },
  });
  const request = [...section.querySelectorAll('tr')].find(row => row.querySelector('th')?.textContent === 'Learning requests')!;
  expect([...request.querySelectorAll('dd')].slice(0, 5).map(cell => cell.textContent)).toEqual(['3', '5', '5', '20', '12']);
  const tokens = [...section.querySelectorAll('tr')].find(row => row.querySelector('th')?.textContent === 'Learning tokens')!;
  expect([...tokens.querySelectorAll('dd')].slice(0, 5).map(cell => cell.textContent)).toEqual(Array(5).fill('unknown'));
  expect(section.textContent).toContain('backlog unknown');
  expect(section.textContent).toContain('Learning assessment receipts: last-recorded; receipts 4; last assessed 2026-12-01T23:00:00Z');
  expect(section.textContent).toContain('Next task forecast: unknown; status unknown; reasons unknown');
  expect(section.textContent).toContain('Next learning forecast: unknown; status unknown; reasons unknown');
  expect(section.textContent).toContain('pending-hour');
  expect(section.textContent).toContain('Cadence eligibility is not a committed scheduled occurrence');
  expect(section.textContent).toContain('Uncertain (included in reserved)');
  expect(section.querySelector('img')).toBeNull();
});

it('shows estimated token targets rather than hard reservation headroom', async () => {
  const section = await display({ tasks: { status: 'last-recorded', runs: [{ runId: 'estimated', estimatedTokenBudget: true,
    requestsWithoutObservedUsage: 2, inputTokens: { observed: 110, target: 100 }, outputTokens: { observed: 10, target: 50 } }] } });
  expect(section.textContent).toContain('Estimated token targets are not hard ceilings. Requests without observed usage: 2. No monetary reservation.');
  expect(section.textContent).toContain('inputTokens: observed 110; target 100.');
  expect(section.textContent).not.toContain('inputTokens: consumed');
});

it('keeps unavailable accounting and concurrency unknown rather than showing zero availability', async () => {
  const section = await display({ status: 'partial', learning: { status: 'unknown', reasons: ['metadata-unavailable'] },
    tasks: { status: 'unknown', reasons: ['home-daily-policy-not-pinned'] }, schedules: { status: 'unknown' } });
  expect(section.textContent).toContain('active unknown');
  expect(section.textContent).toContain('metadata-unavailable');
  expect(section.textContent).toContain('home-daily-policy-not-pinned');
  expect(section.textContent).toContain('Unknown is not zero or available capacity');
  expect(section.textContent).toContain('Learning accounting unavailable.');
  expect(section.textContent).toContain('Task accounting unavailable.');
  expect(section.textContent).toContain('Schedule observations unavailable.');
  expect(section.querySelector('table')).toBeNull();
});

it('renders bounded selection and cumulative progress separately from receipts with stale evidence disclaimers', async () => {
  const section = await display({ learning: { status: 'partial',
    assessment: { status: 'last-recorded', phase: 'execution-ended', asOf: '2026-12-02T00:00:00Z', staleAfter: '2026-12-02T00:05:00Z',
      freshness: 'stale', timeFresh: false, revisionFresh: false, revision: 12, sampledRevision: 7, recordedRevision: 8, authorizationRevision: 'auth-r2',
      discoveredSources: 2, discoveryIssues: 0, chunkingFailures: 0, boundedChunks: 10, inspectedChunks: 4, assessedChunks: 1,
      confirmedUnassessedChunks: 3, savedResponseChunks: 1, reconciliationRequiredChunks: 0, selectionLimit: 2, selectedChunks: 2,
      uninspectedChunks: 6, stagedChunks: 2, newlyAssessedChunks: 1, dispatchedRequests: 1, preparationFailures: 0, stagingFailures: 0,
      capacityReason: 'selection-limit-uninspected', reasons: ['source-and-authorization-not-revalidated'] },
    assessmentReceipts: { status: 'last-recorded', recordedReceipts: 19, asOf: '2026-12-01T23:00:00Z', freshness: 'unknown-current-context-not-revalidated' },
  } });
  const progress = section.querySelector('[aria-label="Last-recorded learning selection and progress"]')!;
  const counts = Object.fromEntries([...progress.querySelectorAll('dl > div')].map(item => [item.querySelector('dt')!.textContent, item.querySelector('dd')!.textContent]));
  expect(counts).toMatchObject({ 'Selected chunks': '2', 'Uninspected chunks (state unknown)': '6', 'Staged chunks': '2',
    'Newly assessed chunks': '1', 'Dispatched requests': '1', 'Confirmed unassessed chunks': '3' });
  expect(progress.textContent).toContain('phase execution-ended; as of 2026-12-02T00:00:00Z; stale after 2026-12-02T00:05:00Z; freshness stale; time fresh false; revision fresh false');
  expect(progress.textContent).toContain('Observation revision 12; sampled revision 7; recorded revision 8; authorization revision auth-r2');
  expect(progress.textContent).toContain('Capacity reason: selection-limit-uninspected');
  expect(progress.textContent).toContain('not live backlog or admission permission');
  expect(progress.textContent).toContain('do not prove unassessed work or global backlog');
  expect(progress.textContent).toContain('Time and revision freshness do not revalidate sources or authorization');
  expect(section.textContent).toContain('receipts 19; last assessed 2026-12-01T23:00:00Z');
  expect(progress.textContent).not.toContain('receipts 19');
});

it('renders forecast statuses and reasons as text while keeping pending occurrences separate', async () => {
  const malicious = '<img src=x onerror="alert(1)"><script>alert(2)</script>';
  const section = await display({ learning: { status: 'partial', assessment: { status: 'unknown', capacityReason: malicious, reasons: [malicious] } },
    schedules: { status: 'partial', nextTaskOccurrence: '2026-12-03T00:00:00Z', nextTaskStatus: 'calculated-not-dispatch-authority', nextTaskReasons: [malicious],
      nextLearningOccurrence: null, nextLearningStatus: 'unknown', nextLearningReasons: ['learning-disabled'],
      records: [{ id: 'task-1', kind: 'task', pendingOccurrence: 'older-pending', pendingInstant: '2026-12-01T00:00:00Z', status: 'last-recorded',
        nextOccurrence: '2026-12-03T00:00:00Z', nextOccurrenceStatus: 'calculated-not-dispatch-authority', nextOccurrenceReasons: [malicious] }] },
  });
  expect(section.textContent).toContain(`Capacity reason: ${malicious}`);
  expect(section.textContent).toContain(`Next task forecast: 2026-12-03T00:00:00Z; status calculated-not-dispatch-authority; reasons ${malicious}`);
  expect(section.textContent).toContain('Next learning forecast: unknown; status unknown; reasons learning-disabled');
  const pending = section.querySelector('[aria-label="Pending schedule records and separate forecasts"]')!;
  expect(pending.textContent).toContain('pending older-pending at 2026-12-01T00:00:00Z');
  expect(pending.textContent).toContain(`Separate next forecast: 2026-12-03T00:00:00Z; status calculated-not-dispatch-authority; reasons ${malicious}`);
  expect(section.textContent).toContain('Forecasts are not dispatch permission; pending occurrences are separate');
  expect(section.querySelector('img, script')).toBeNull();
});

it('explains bounded per-source progress without claiming queued work is retained', async () => {
  const malicious = '<img src=x onerror="alert(1)">';
  const section = await display({ learning: { status: 'partial', sources: {
    status: 'last-recorded', asOf: '2026-12-03T00:00:00Z', staleAfter: '2026-12-03T00:05:00Z',
    freshness: 'stale', recordedRevision: 42, omittedItems: 2,
    items: [
      { sourceId: 'busy-source', state: 'waiting-for-stable-source', reason: 'stable-grace-not-met', lastProgressAt: '2026-12-03T00:00:00Z', revisionUnknownReason: 'stable-read-unavailable' },
      { sourceId: malicious, contentRevision: 'observed-r2', assessmentKey: 'chunk-2', state: 'queued', reason: malicious },
      { sourceId: 'empty-source', contentRevision: 'observed-r3', assessmentKey: 'chunk-3', state: 'assessed-no-change' },
    ],
  } } });
  const sources = section.querySelector('[aria-label="Last-recorded source freshness"]')!;
  expect(sources.textContent).toContain('freshness stale; recorded revision 42; omitted observation items 2');
  const rows = [...sources.querySelectorAll('tbody tr')].map(row => [...row.querySelectorAll('th, dd')].map(cell => cell.textContent));
  expect(rows[0]).toEqual(['busy-source', 'waiting-for-stable-source', 'stable-grace-not-met', '2026-12-03T00:00:00Z', 'unknown', 'unknown', 'stable-read-unavailable']);
  expect(rows[1]).toEqual([malicious, 'queued', malicious, 'unknown', 'observed-r2', 'chunk-2', 'unknown']);
  expect(rows[2]?.slice(0, 2)).toEqual(['empty-source', 'assessed-no-change']);
  expect(sources.querySelectorAll('thead th')).toHaveLength(2);
  expect(sources.textContent).toContain('Queued, staged or assessing work is not successful retention');
  expect(sources.textContent).toContain('15-minute grace');
  expect(sources.textContent).toContain('an unrelated active prompt keeps its existing pin');
  expect(sources.querySelector('img, script')).toBeNull();
  const remember = [...sources.querySelectorAll('button')].find(button => button.textContent === 'Open Knowledge for explicit remember')!;
  await act(async () => remember.click());
  expect(container.querySelector('h1')?.textContent).toBe('Knowledge');
});

it('keeps absent source evidence unknown and bounds the displayed source list', async () => {
  const unknown = await display({ learning: { status: 'partial', sources: { status: 'unknown', reasons: ['source-observation-unavailable'] } } });
  expect(unknown.querySelector('[aria-label="Last-recorded source freshness"]')?.textContent).toContain('as of unknown; stale after unknown; freshness unknown');
  expect(unknown.querySelector('[aria-label="Last-recorded source freshness"] tbody tr')).toBeNull();
  await act(async () => root.unmount());
  root = createRoot(container);
  const bounded = await display({ learning: { status: 'partial', sources: { items: Array.from({ length: 33 }, (_, index) => ({ sourceId: `source-${index}`, state: 'assessing' })) } } });
  expect(bounded.querySelectorAll('[aria-label="Last-recorded source freshness"] tbody tr')).toHaveLength(32);
});
