import { useEffect, useLayoutEffect, useRef, useState, type Dispatch, type ReactNode, type SetStateAction } from 'react';
import { read, readRunsByLogCorrelation, readEditDraft, mutate, ownerUnblock, reportLink, ManagementRejected, TaskRunRefused, type Action, type Command, type Page, type Result, type Row, type View } from './management';
import { containsRedaction, ManagementForm, objectInput, pickerLabel, type CreateFromPicker, type PickerKind } from './ManagementForm';
import { ConfigurationPairingInstructions, ConfigurationPickerEditor } from './ConfigurationPage';
import { SecretsPage } from './SecretsPage';
import { ReportUsersPage } from './ReportUsersPage';
import { ServicePage, type RestoreAdmissionsState } from './ServicePage';
import { ManagementReportPreview } from './ReportViewer';
import { knowledgeDraft } from './KnowledgeForm';
import { LocalTimestamp } from './LocalTimestamp';
import { managementIdentity as boundedIdentity } from './manageLocation';
import { assessTaskProject, type TaskProjectScope, workspaceInputError } from './taskWorkspace';
import './BestieOperations.css';

type Pending = { action: Action; command: Command; runInputJson?: string; rowId?: string; lockedTarget?: boolean; original?: Record<string, unknown> };
type RecoveryReceipt = { actionId: string; command: Command; result: Result; reviewStale?: boolean };
const exactLogCorrelationId = /^[0-9a-f]{64}$/;
const runMatchesFilter = (row: Row, search: string) => JSON.stringify(row, (key, value) =>
  key === 'logCorrelationId' ? undefined : value).toLowerCase().includes(search);
type UnblockPreview = { view: View; runId: string; generation: string; token: string; reason: string };
type CleanupCandidate = { id: string; generation: string; action: Action };
type CleanupPreview = { view: View; search: string; runs: CleanupCandidate[] };
const cleanupOutcomes = ['Released', 'Still held', 'No change', 'Refused', 'Unknown', 'Not attempted', 'Checking'] as const;
type CleanupResult = Pick<CleanupCandidate, 'id' | 'generation'> & {
  outcome: typeof cleanupOutcomes[number]; requestId?: string; detail?: string; blockers?: string[];
};
export type HeldCleanupState = [CleanupResult[] | undefined, Dispatch<SetStateAction<CleanupResult[] | undefined>>];
type Picker = { kind: PickerKind; select: (id: string) => void; savedId?: string };
type ConfigurationAccess = { capability?: string; onAccessLost: () => void };
export type ManagementFilters = { query: string; unreadOnly: boolean; attentionOnly: boolean; preview: boolean };
type ManagementRouting = { filters: ManagementFilters; updateFilters: (change: Partial<ManagementFilters>, replace?: boolean) => void };

const isDefinitionPage = (page: Page): page is 'tasks' | 'automations' => page === 'tasks' || page === 'automations';
const isOperationalPage = (page: Page) => page === 'activity' || page === 'runs' || page === 'inbox' || page === 'reports' || page === 'diagnostics';
const object = (item: unknown): Record<string, unknown> => item !== null && typeof item === 'object' && !Array.isArray(item) ? item as Record<string, unknown> : {};
const identity = (item: unknown) => typeof item === 'string' && boundedIdentity.test(item) ? item : undefined;
const runStatus = (status: unknown) => typeof status === 'string' ? status.toLowerCase().replace(/_/g, '-') : '';
const heldForRecovery = (fields: Record<string, unknown>) => fields.claimsHeld === true
  && runStatus(fields.status) === 'reconciliation-required';
const CHECK_RECOVERY = 'CHECK_RECOVERY';
const RECONCILE = 'RECONCILE';
const verifiedReleaseAction = (row: Row) => row.actions.find(action => action.id === RECONCILE && !action.paid && !action.input);
const ACKNOWLEDGE_EFFECTS = 'ACKNOWLEDGE_UNKNOWN_EFFECTS';
const acknowledgmentBlocker = 'custom-effects-acknowledgment-required';
const acknowledgmentBlockers = new Set([
  acknowledgmentBlocker, 'worker-effects-acknowledgment-required', 'pinned-recovery-policy-unavailable',
]);
const recoveryAction = (id: string) => id === CHECK_RECOVERY || id === RECONCILE || id === ACKNOWLEDGE_EFFECTS;
const runGeneration = (value: unknown) => typeof value === 'string' && /^(0|[1-9]\d{0,18})$/.test(value)
  && (value.length < 19 || value <= '9223372036854775807');
const recoveryBlockerCodes = (raw: unknown): string[] => Array.isArray(raw) ? raw.map((code: unknown) =>
  typeof code === 'string' && /^[a-z0-9][a-z0-9-]{0,127}$/.test(code) ? code : '') : [];

function exactRecoveryResult(command: Command, result: Result) {
  const { runId, generation } = result.data ?? {};
  return runId === command.target && (generation === command.targetRevision
    || (typeof generation === 'number' && Number.isSafeInteger(generation) && String(generation) === command.targetRevision));
}

function exactHeldRun(view: View, target: string, row: Row) {
  return ['available', 'observed'].includes(view.status) && (!target || target === row.id)
    && identity(row.id) && runGeneration(row.revision) && heldForRecovery(row.fields);
}

function eligibleAcknowledgment(row: Row, review: RecoveryReceipt | undefined) {
  if (!review || review.reviewStale || (review.actionId !== CHECK_RECOVERY && review.actionId !== RECONCILE) || review.result.status !== 'held'
    || review.command.target !== row.id || review.command.targetRevision !== row.revision) { return false; }
  const { blockers } = review.result.data ?? {};
  return exactRecoveryResult(review.command, review.result) && Array.isArray(blockers) && blockers.length > 0
      && blockers.every(code => acknowledgmentBlockers.has(code));
}
const editInputKey = (page: Page) => page === 'settings' ? 'overlay' : 'definition';
const isEditInput = (input: unknown, key: string): input is Record<string, unknown> => {
  const envelope = object(input);
  const value = envelope[key];
  return Object.keys(envelope).length === 1 && !!value && object(value) === value;
};
const preservesHidden = (page: Page, request: Pending) => request.action.id === 'SAVE'
  && (page === 'settings' || (isDefinitionPage(page) && request.lockedTarget));
const saveInput = (page: Page, request: Pending, data: Record<string, unknown>) =>
  preservesHidden(page, request) ? { ...data, preserveHidden: true } : data;
const definitionFromRow = (page: Page, fields: Record<string, unknown>) => {
  const definition = { ...fields };
  if (page === 'tasks') {
    delete definition.permitsIndependentRuns;
    delete definition.independentRunsIneligibilityReasons;
    delete definition.workspaceMode;
    delete definition.projectAliases;
    delete definition.projectMembershipUncertain;
  }
  if (page === 'automations') {
    delete definition.scheduleObservation;
    delete definition.scheduleForecast;
    delete definition.triggerDetails;
    delete definition.taskPermitsIndependentRuns;
  }
  return definition;
};
const descriptions: Partial<Record<Page, string>> = {
  tasks: 'Manage reusable task definitions. Saving a task does not run it.',
  automations: 'Manage schedules for existing tasks. Saving a definition does not activate a schedule.',
  settings: 'Inspect effective settings or replace the partial overlay. Saving does not change the current runtime.',
  runs: 'Inspect recorded runs and their diagnostics. Recorded state is not proof of worker termination.',
  inbox: 'Review items without marking them read or resolving attention.',
  knowledge: 'Inspect canonical knowledge and manage it through explicit actions.',
  reports: 'Browse unverified task output by task and run.',
  diagnostics: 'Inspect sanitized events for a specific run, not raw host logs.',
  activity: 'Monitor recorded activity, budgets and pending work.',
  'custom-tools': 'Inspect custom tool metadata for an execution policy. This does not grant tool access.',
};

function inboxAttention(fields: Record<string, unknown>): boolean | undefined {
  const value = object(fields.content).needsAttention;
  return typeof value === 'boolean' ? value : undefined;
}

export const pageLabel = (page: Page) => page === 'custom-tools' ? 'Custom tools' : page === 'report-users' ? 'Report users' : page[0].toUpperCase() + page.slice(1);

type ManagementPageProps = { page: Page; initialTarget?: string; onNavigate?: (page: Page, target?: string) => void;
  configurationAccess?: ConfigurationAccess; routing?: ManagementRouting; heldCleanup?: HeldCleanupState;
  restoreAdmissions?: RestoreAdmissionsState };

export function ManagementPage({ initialTarget = '', heldCleanup, ...props }: ManagementPageProps) {
  const localCleanup = useState<CleanupResult[]>();
  return <ManagementDestination key={`${props.page}/${initialTarget}`} {...props} initialTarget={initialTarget} heldCleanup={heldCleanup ?? localCleanup} />;
}

function ManagementDestination({ page, initialTarget, onNavigate, configurationAccess, routing, heldCleanup, restoreAdmissions }: ManagementPageProps & { initialTarget: string }) {
  const [destination, setDestination] = useState({ page, target: initialTarget });
  const navigate = onNavigate ?? ((next: Page, target = '') => setDestination({ page: next, target }));
  if (destination.page === 'secrets') { return <SecretsPage navigate={navigate} />; }
  if (destination.page === 'report-users') { return <ReportUsersPage navigate={navigate} />; }
  if (destination.page === 'service') { return <ServicePage restoreState={restoreAdmissions} />; }
  return <ManagementDetail key={`${destination.page}/${destination.target}`} page={destination.page} initialTarget={destination.target}
    navigate={navigate} configurationAccess={configurationAccess} routing={routing} heldCleanup={destination.page === 'runs' ? heldCleanup : undefined} />;
}

function ManagementDetail({ page, initialTarget, navigate, configurationAccess, taskCreation, routing, heldCleanup }: {
  page: Page; initialTarget: string; navigate: (page: Page, target?: string) => void; configurationAccess?: ConfigurationAccess;
  taskCreation?: { onSaved: (id: string) => void; onCancel: () => void }; routing?: ManagementRouting; heldCleanup?: HeldCleanupState;
}) {
  const [observedView, setView] = useState<View>();
  const [observedCorrelation, setObservedCorrelation] = useState('');
  const [error, setError] = useState('');
  const [message, setMessage] = useState<ReactNode>('');
  const [target, setTarget] = useState(initialTarget);
  const [diagnosticRun, setDiagnosticRun] = useState(initialTarget);
  const [policyDraft, setPolicyDraft] = useState(initialTarget);
  const [localFilters, setLocalFilters] = useState<ManagementFilters>({ query: '', unreadOnly: false, attentionOnly: false, preview: false });
  const { query, unreadOnly, attentionOnly, preview } = routing?.filters ?? localFilters;
  const updateFilters = (change: Partial<ManagementFilters>, replace?: boolean) => {
    if (routing) { routing.updateFilters(change, replace); }
    else { setLocalFilters(value => ({ ...value, ...change })); }
  };
  const setQuery = (query: string) => updateFilters({ query }, true);
  const [receipt, setReceipt] = useState<Record<string, unknown>>();
  const [recoveryResult, setRecoveryResult] = useState<RecoveryReceipt>();
  const [unblockPreview, setUnblockPreview] = useState<UnblockPreview>();
  const [unblockNotice, setUnblockNotice] = useState<{ text: string; unknown?: boolean }>();
  const [unblockVerified, setUnblockVerified] = useState(false);
  const [unblockAccepted, setUnblockAccepted] = useState(false);
  const unblockHeading = useRef<HTMLHeadingElement>(null);
  const unblockTrigger = useRef<HTMLButtonElement>(null);
  const [cleanupPreview, setCleanupPreview] = useState<CleanupPreview>();
  const [cleanupResults, setCleanupResults] = heldCleanup ?? [];
  const cleanupChecking = cleanupResults?.some(result => result.outcome === 'Checking') ?? false;
  const lastCleanupResults = useRef(cleanupResults);
  const cleanupMounted = useRef(false);
  const cleanupHeading = useRef<HTMLHeadingElement>(null);
  const [savedTask, setSavedTask] = useState<{ id: string; name: string }>();
  const [uncertain, setUncertain] = useState<Pending>();
  const [pending, setPending] = useState<Pending>();
  const [fullTasks, setFullTasks] = useState<{ revision: string; view?: View }>();
  const [loadingDraft, setLoadingDraft] = useState(false);
  const draftRequest = useRef<AbortController>(null);
  const [formError, setFormError] = useState('');
  const [input, setInput] = useState('{}');
  const [consent, setConsent] = useState(false);
  const [busy, setBusy] = useState(false);
  const [picker, setPicker] = useState<Picker>();
  const [pickerError, setPickerError] = useState('');
  const [choiceRefresh, setChoiceRefresh] = useState<string>();
  const rebaseRequest = useRef<AbortController>(null);
  const [rebasing, setRebasing] = useState(false);
  const pickerTrigger = useRef<HTMLButtonElement>(null);
  const pickerHeading = useRef<HTMLHeadingElement>(null);
  const generation = useRef(0);
  const submitting = useRef(false);
  const editorRef = useRef<HTMLElement>(null);
  const pageHeading = useRef<HTMLHeadingElement>(null);
  const actionTrigger = useRef<HTMLButtonElement>(null);
  const operational = isOperationalPage(page);
  const requestedRun = identity(diagnosticRun.trim());
  const search = (page === 'diagnostics' ? query.trim() : query).toLowerCase();
  const runsList = page === 'runs' && !target;
  const logField = runsList && query.trim().startsWith('run=');
  const candidate = logField ? query.trim().slice(4) : query.trim();
  const correlation = runsList && exactLogCorrelationId.test(candidate) ? candidate : '';
  const invalidLogField = logField && !correlation;
  const view = observedCorrelation === correlation ? observedView : undefined;
  const [refresh, setRefresh] = useState(0);
  useLayoutEffect(() => {
    cleanupMounted.current = true;
    return () => { cleanupMounted.current = false; };
  }, []);
  useEffect(() => {
    if (cleanupResults && cleanupResults !== lastCleanupResults.current && !cleanupChecking) {
      setView(undefined); setRefresh(value => value + 1);
    }
    lastCleanupResults.current = cleanupResults;
  }, [cleanupResults, cleanupChecking]);
  useEffect(() => {
    const controller = new AbortController();
    const current = ++generation.current;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let interval = 2000;
    setView(undefined); setPending(undefined); setLoadingDraft(false); setError('');
    setUnblockPreview(undefined); setUnblockNotice(undefined);
    const load = async () => {
      try {
        const value = correlation ? await readRunsByLogCorrelation(correlation, controller.signal)
          : await read(page, target, controller.signal);
        if (generation.current !== current) { return; }
        setObservedCorrelation(correlation);
        setView(value); setError('');
        const configured = value.rows.find(row => row.id === 'activity')?.fields.refreshIntervalMillis;
        if (typeof configured === 'number' && Number.isFinite(configured) && configured >= 1000 && configured <= 60000) { interval = configured; }
      } catch {
        if (generation.current === current) { setError('Management unavailable. Any retained observation is stale, not proof of idle or termination. No automatic action or model call was made.'); }
      } finally {
        // Schedule after settlement: a slow read never queues overlapping refreshes.
        if (page === 'activity' && generation.current === current) { timer = setTimeout(() => { void load(); }, interval); }
      }
    };
    void load();
    return () => {
      generation.current++; controller.abort(); clearTimeout(timer);
      draftRequest.current?.abort(); draftRequest.current = null;
    };
  }, [page, target, refresh, correlation]);

  const taskSaveRevision = page === 'tasks' && pending?.action.id === 'SAVE' ? pending.command.expectedRevision : undefined;
  useEffect(() => {
    setFullTasks(undefined);
    if (!target || taskSaveRevision === undefined) { return; }
    const controller = new AbortController();
    void read('tasks', '', controller.signal).then(result => {
      if (!controller.signal.aborted) {
        setFullTasks({ revision: taskSaveRevision, view: result.status === 'available' && result.revision === taskSaveRevision ? result : undefined });
      }
    }).catch(() => {
      if (!controller.signal.aborted) { setFullTasks({ revision: taskSaveRevision }); }
    });
    return () => controller.abort();
  }, [target, taskSaveRevision]);
  const taskList = target ? (fullTasks?.revision === taskSaveRevision ? fullTasks?.view : undefined)
    : (view?.revision === taskSaveRevision && view?.status === 'available' ? view : undefined);
  const taskScope: TaskProjectScope | undefined = taskSaveRevision !== undefined ? {
    rows: taskList?.rows,
    resolvedProjectIds: taskList?.resolvedProjectIds,
    loading: !!target && fullTasks?.revision !== taskSaveRevision,
    editedId: pending?.lockedTarget ? pending.rowId : undefined,
    original: pending?.lockedTarget ? pending.original : undefined,
  } : undefined;

  useEffect(() => {
    if (!pending || picker) { return; }
    if (pickerTrigger.current?.isConnected && !pickerTrigger.current.closest('details:not([open])')) { pickerTrigger.current.focus(); }
    else { editorRef.current?.focus(); }
    pickerTrigger.current = null;
  }, [pending?.command.requestId, picker]);
  useEffect(() => () => rebaseRequest.current?.abort(), []);
  useEffect(() => { if (picker) { pickerHeading.current?.focus(); } }, [picker?.kind, picker?.savedId]);
  useEffect(() => { if (operational && initialTarget) { pageHeading.current?.focus(); } }, [initialTarget, operational]);

  const recoveryActionsFor = (row: Row) => {
    if (page !== 'runs' || !view || !exactHeldRun(view, target, row)) { return []; }
    const check = row.actions.find(action => action.id === CHECK_RECOVERY && !action.paid && !action.input && !action.destructive);
    const review = verifiedReleaseAction(row);
    if (!check && !review) { return []; }
    const acknowledgment = eligibleAcknowledgment(row, recoveryResult)
      && row.actions.find(action => action.id === ACKNOWLEDGE_EFFECTS && !action.paid && !action.input);
    return [check, review, acknowledgment].filter((action): action is Action => !!action);
  };

  const select = async (action: Action, row?: Row, duplicate = false) => {
    if (!view || pending || draftRequest.current || busy || uncertain || cleanupPreview || cleanupChecking || unblockPreview || submitting.current) { return; }
    if (recoveryAction(action.id) && (!row || !recoveryActionsFor(row).includes(action))) { return; }
    setError(''); setMessage(''); setFormError(''); setConsent(false);
    const editable = action.id === 'SAVE' && isDefinitionPage(page);
    // The exact request remains stable on a failed/uncertain submission. Never auto-retry or mint a retry identity.
    const request: Pending = { action, rowId: row?.id, lockedTarget: !!row && !duplicate, original: editable && row ? row.fields : undefined, command: {
      target: duplicate ? '' : row?.id ?? (page === 'knowledge' ? 'new' : ''), expectedRevision: view.revision, targetRevision: duplicate ? view.revision : row?.revision ?? view.revision,
      requestId: crypto.randomUUID(), consent: false, input: {},
    } };
    if (action.id === CHECK_RECOVERY) { await dispatch(request); return; }
    if (preservesHidden(page, request) && (page === 'settings' || isDefinitionPage(page))) {
      const controller = new AbortController();
      draftRequest.current = controller;
      setLoadingDraft(true);
      try {
        const draft = await readEditDraft(page, request.command.target, controller.signal);
        if (controller.signal.aborted) { return; }
        if (draft.revision !== request.command.expectedRevision || draft.targetRevision !== request.command.targetRevision) {
          setError('The edit draft no longer matches the observed revision. Refresh before editing.'); return;
        }
        if (!isEditInput(draft.input, editInputKey(page)) || (page === 'tasks' && (containsRedaction(draft.input)
          || Object.hasOwn(object(draft.input.definition), 'workspace') || Object.hasOwn(object(draft.input.definition), 'workspaceMode')))) {
          throw new Error('Invalid edit draft');
        }
        setInput(JSON.stringify(draft.input, null, 2));
        setPending(request);
      } catch {
        if (!controller.signal.aborted) { setError('Could not load the saved edit draft. No editor was opened. Refresh or try editing again.'); }
      } finally {
        if (draftRequest.current === controller) { draftRequest.current = null; setLoadingDraft(false); }
      }
      return;
    }
    // Duplicates use only the ordinary observation, never the private edit draft.
    setInput(JSON.stringify(page === 'knowledge' ? knowledgeDraft(action.id) : editable
      ? { definition: duplicate && row && !containsRedaction(row.fields) ? definitionFromRow(page, row.fields) : {} }
      : action.id === 'RUN' ? { values: {} } : {}, null, 2));
    setPending(request);
  };
  const submit = async () => {
    if (!pending || picker || submitting.current || !consent) { return; }
    if (recoveryAction(pending.action.id)) {
      const { target: runId, targetRevision, expectedRevision } = pending.command;
      const row = view?.rows.find(item => item.id === runId && item.revision === targetRevision);
      if (!row || view?.revision !== expectedRevision || !recoveryActionsFor(row).includes(pending.action)) {
        setFormError('This recovery action is no longer available for the exact run. Cancel and refresh the observation.'); return;
      }
    }
    if ([...(editorRef.current?.querySelectorAll<HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement>('input, textarea, select') ?? [])].some(field => !field.checkValidity())) { setFormError('Correct invalid form sections before applying.'); return; }
    if (page !== 'settings' && !boundedIdentity.test(pending.command.target)) { setFormError('A bounded target identity is required.'); return; }
    if (isDefinitionPage(page) && pending.action.id === 'SAVE' && !pending.lockedTarget && view?.rows.some(row => row.id === pending.command.target)) {
      setFormError('This identity is already listed. Edit its definition instead, or choose another identity.'); return;
    }
    let data: Record<string, unknown>;
    try {
      data = objectInput(input);
      if (containsRedaction(data) && !(page !== 'tasks' && preservesHidden(page, pending))) {
        setFormError('Redacted values cannot be saved here. Supply a complete explicit definition or overlay.'); return;
      }
    } catch { setFormError('Input must be a JSON object.'); return; }
    if (pending.action.id === 'SAVE' && (isDefinitionPage(page) || page === 'settings')) {
      const key = editInputKey(page);
      if (!isEditInput(data, key)) {
        setFormError(`Supply a complete ${key} object inside the ${key} property.`); return;
      }
    }
    if (taskScope) {
      const definition = object(data.definition);
      const impact = assessTaskProject(definition, taskScope);
      if (impact.saveBlocked) { return; }
      const invalid = workspaceInputError(definition, taskScope.original);
      if (invalid) { setFormError(invalid); return; }
    }
    setFormError('');
    const command = { ...pending.command, consent: true, input: saveInput(page, pending, data) };
    await dispatch({ ...pending, command, runInputJson: pending.action.id === 'RUN' ? input : undefined });
  };
  const dispatch = async (request: Pending) => {
    if (submitting.current) { return; }
    actionTrigger.current = null;
    submitting.current = true; setBusy(true); setError('');
    setRecoveryResult(undefined);
    const reconciliation = page === 'runs' && recoveryAction(request.action.id);
    const checking = request.action.id === CHECK_RECOVERY;
    const taskRun = page === 'tasks' && request.action.id === 'RUN';
    try {
      const result = await mutate(page, request.action, request.command, request.runInputJson);
      if (taskRun && (!(result?.status === 'admitted' || result?.status === 'duplicate')
        || typeof result.message !== 'string' || !result.data || object(result.data) !== result.data)) {
        throw new Error('Invalid task run receipt');
      }
      const dispositions = ['held', 'unchanged', 'active', 'blocked-by-claims'];
      if (reconciliation && !(checking
        ? exactRecoveryResult(request.command, result) && [...dispositions, 'ready', 'released', 'unknown'].includes(result.status)
        : [...dispositions, 'recorded'].includes(result.status))) { throw new Error('Run recovery outcome could not be verified.'); }
      setReceipt({ requestId: request.command.requestId, ...result });
      if (reconciliation) {
        // Wait for a fresh advertisement before offering any follow-up action.
        setView(undefined);
        setRecoveryResult({ actionId: request.action.id, command: request.command, result });
      }
      if (page === 'tasks' && request.action.id === 'SAVE' && result.status === 'applied') {
        const definition = request.command.input.definition as Record<string, unknown> | undefined;
        const id = request.command.target;
        if (taskCreation) { taskCreation.onSaved(id); return; }
        setSavedTask({ id, name: typeof definition?.name === 'string' ? definition.name : id });
        if (!routing) { setQuery(''); setTarget(''); }
      }
      setMessage(reconciliation ? '' : `${result.status}: ${result.message}`); setPending(undefined); setUncertain(undefined); setRefresh(value => value + 1);
    } catch (failure) {
      if (taskRun) {
        const refused = failure instanceof TaskRunRefused;
        // A refusal of a resend does not resolve an earlier submission with a lost outcome.
        const initialRefusal = refused && uncertain?.command.requestId !== request.command.requestId;
        const unknown = 'Task run status is unknown. Refresh and inspect Runs and the action receipt before taking another action.';
        setError(initialRefusal ? `Run task request refused. ${failure.message}`
          : refused ? `The recovery submission was refused. ${failure.message} ${unknown}` : unknown);
        setReceipt({ requestId: request.command.requestId, ...(initialRefusal
          ? { status: 'refused', reasonCode: failure.reasonCode, message: failure.message }
          : { status: 'not-confirmed' }) });
        setUncertain(initialRefusal ? undefined : request);
        setPending(undefined);
        return;
      }
      const rejected = failure instanceof Error && failure.name === 'ManagementRejected';
      if (checking) {
        if (rejected) { setView(undefined); }
        setError(rejected ? failure.message : 'Recovery check could not be verified. No release was requested.');
        return;
      }
      setError(reconciliation && !rejected ? '' : failure instanceof Error ? failure.message : 'Status unknown. Reload and inspect receipts.');
      setReceipt({ requestId: request.command.requestId, status: 'not-confirmed' });
      if (reconciliation && rejected) { setView(undefined); }
      // Reconciliation has no replay-only receipt lookup: another check could release claims.
      setUncertain(rejected ? undefined : request);
      if (rejected && request.action.id === 'SAVE' && isDefinitionPage(page)) { setConsent(false); }
      else { setPending(undefined); }
    } finally {
      submitting.current = false; setBusy(false);
      if (operational) { pageHeading.current?.focus(); }
    }
  };
  const openPicker: CreateFromPicker = (kind, select, trigger) => {
    if (!pending || busy || submitting.current || picker || uncertain || (kind !== 'savedTask' && !configurationAccess?.capability)) { return; }
    pickerTrigger.current = trigger;
    setConsent(false); setPickerError(''); setPicker({ kind, select });
  };
  const cancelPicker = () => { setPicker(undefined); setPickerError(''); };
  const confirmPickerSave = (id: string) => setPicker(current => current && { ...current, savedId: id });
  const rebase = async () => {
    if (!pending || !picker?.savedId || rebaseRequest.current) { return; }
    const savedId = picker.savedId;
    const controller = new AbortController();
    rebaseRequest.current = controller;
    setRebasing(true); setPickerError('');
    try {
      const parentId = identity(pending.command.target);
      const [fresh, exact, choices] = await Promise.all([
        read(page, target, controller.signal),
        parentId && parentId !== target ? read(page, parentId, controller.signal) : undefined,
        picker.kind === 'savedTask' ? read('tasks', savedId, controller.signal) : read('task-choices', '', controller.signal),
      ]);
      if (controller.signal.aborted) { return; }
      if (fresh.status !== 'available' || choices.status !== 'available' || choices.revision !== fresh.revision
        || (exact && (exact.status !== 'available' || exact.revision !== fresh.revision))) {
        setPickerError('Could not verify a consistent current revision. Your draft has not been rebased.'); return;
      }
      const row = parentId ? (exact ?? fresh).rows.find(item => item.id === parentId) : undefined;
      const action = (pending.lockedTarget ? row?.actions : fresh.actions)?.find(item => item.id === 'SAVE' && item.input && !item.paid);
      if (!action || (pending.lockedTarget
        ? !row || row.revision !== pending.command.targetRevision || JSON.stringify(row.fields) !== JSON.stringify(pending.original)
        : !!row)) {
        setPickerError('The parent changed, its identity is now taken, or saving is no longer authorized. The draft has not been rebased.'); return;
      }
      const visible = picker.kind === 'savedTask' ? choices.rows.some(item => item.id === savedId && item.fields.status !== 'removed-by-overlay')
        : choices.rows.some(item => item.id === picker.kind && Array.isArray(item.fields.values) && item.fields.values.includes(savedId));
      if (!visible) { setPickerError('The saved reference is not in the current choices. Nothing was selected or rebased.'); return; }
      const requestId = crypto.randomUUID();
      setView(fresh);
      setPending({ ...pending, action, command: { ...pending.command, requestId, consent: false,
        expectedRevision: fresh.revision, targetRevision: row?.revision ?? fresh.revision } });
      picker.select(savedId);
      setChoiceRefresh(requestId); setConsent(false); cancelPicker();
    } catch {
      if (!controller.signal.aborted) { setPickerError('Could not check the current revision. Your draft has not been rebased.'); }
    } finally {
      if (rebaseRequest.current === controller) {
        rebaseRequest.current = null;
        if (!controller.signal.aborted) { setRebasing(false); }
      }
    }
  };
  const pickerEditor = picker && <section className="bestie-management-editor" aria-label="Create from picker">
    <h2 tabIndex={-1} ref={pickerHeading}>{picker.savedId ? 'Review parent draft revision' : `New ${pickerLabel(picker.kind)}`}</h2>
    {picker.savedId ? <>
      <p>Saved <strong>{picker.savedId}</strong>. To select it, check the latest configuration and explicitly rebase this draft. This does not save the parent. Review and authorize the parent separately.</p>
      {pickerError && <p role="alert">{pickerError}</p>}
      <button disabled={rebasing} onClick={() => void rebase()}>Rebase draft and select {picker.savedId}</button>
      <button disabled={rebasing} onClick={cancelPicker}>Back without rebasing</button>
    </> : picker.kind === 'savedTask'
      ? <ManagementDetail page="tasks" initialTarget="" navigate={navigate} configurationAccess={configurationAccess}
        taskCreation={{ onSaved: confirmPickerSave, onCancel: cancelPicker }} />
      : <ConfigurationPickerEditor capability={configurationAccess?.capability} onAccessLost={configurationAccess!.onAccessLost}
        creation={{ kind: picker.kind, onCancel: cancelPicker, onSaved: confirmPickerSave }} />}
  </section>;
  const filteringDisabled = busy || loadingDraft || !!pending || !!cleanupPreview || cleanupChecking;
  const disabled = filteringDisabled || !!uncertain || !!unblockPreview;
  const rows = view?.rows.filter(row => (!invalidLogField && (correlation ? row.fields.logCorrelationId === correlation
    : !search || (page === 'runs' ? runMatchesFilter(row, search) : JSON.stringify(row).toLowerCase().includes(search))))
    && (page !== 'inbox' || ((!unreadOnly || row.fields.unread === true) && (!attentionOnly || inboxAttention(row.fields) === true)))) ?? [];
  const unblockRow = page === 'runs' && target && view?.rows.length === 1 && rows.length === 1
    && rows[0].revision !== '0' && exactHeldRun(view, target, rows[0]) ? rows[0] : undefined;
  const currentUnblock = unblockPreview?.view === view && unblockPreview?.runId === unblockRow?.id
    && unblockPreview?.generation === unblockRow?.revision ? unblockPreview : undefined;
  useEffect(() => { if (currentUnblock) { unblockHeading.current?.focus(); } }, [currentUnblock]);

  const unblock = async (apply: boolean) => {
    if (!view || !unblockRow || filteringDisabled || uncertain || submitting.current || unblockNotice?.unknown
      || (apply ? !currentUnblock || !unblockVerified || !unblockAccepted : !!unblockPreview)) { return; }
    const observed = generation.current;
    const runId = unblockRow.id;
    const exactGeneration = unblockRow.revision;
    submitting.current = true;
    setBusy(true);
    setUnblockNotice(undefined);
    setUnblockVerified(false);
    setUnblockAccepted(false);
    if (apply) { setUnblockPreview(undefined); }
    try {
      const result = await ownerUnblock(runId, exactGeneration, apply ? currentUnblock!.token : undefined);
      if (observed !== generation.current) { return; }
      if (result.status === 'eligible') {
        setUnblockPreview({ view, runId, generation: exactGeneration, token: result.token, reason: result.reason });
      } else if (result.status === 'abandoned') {
        setRecoveryResult(undefined);
        setMessage(<>{`Run ${runId}, generation ${exactGeneration}: administratively abandoned and claims released. External effects remain UNKNOWN. The run was not replayed. Service admissions are separate and were not changed. If admissions are fenced, use Restore admissions as a separate step. Do not retry the abandoned run.`}{' '}
          <button onClick={() => navigate('service')}>Open Service</button></>);
        setRefresh(value => value + 1);
      } else {
        setUnblockNotice({ unknown: apply, text: apply
          ? `Abandonment not confirmed for run ${runId}, generation ${exactGeneration}: ${result.reason}. Refresh and inspect the exact run and audit record before taking further action. Do not retry the run.`
          : `Unblock preview blocked for run ${runId}, generation ${exactGeneration}: ${result.reason}. No abandonment was requested. Refresh and inspect diagnostics; if the hold persists, ask the service operator.` });
      }
    } catch {
      if (observed !== generation.current) { return; }
      setUnblockNotice(apply
        ? { unknown: true, text: `Unblock outcome unknown for run ${runId}, generation ${exactGeneration}. No request was retried. Refresh and inspect the exact run and audit record before taking further action. Do not retry the run.` }
        : { text: 'Could not preview Unblock run. No abandonment was requested. Refresh and inspect the run or ask the service operator.' });
    } finally {
      submitting.current = false;
      if (observed === generation.current) { setBusy(false); }
    }
  };
  const cleanupList = runsList && !correlation ? view : undefined;
  const visibleHeld = cleanupList ? rows.filter(row => heldForRecovery(row.fields)) : [];
  const cleanupRuns: CleanupCandidate[] = [];
  if (cleanupList && visibleHeld.length) {
    const seen = new Set<string>();
    const duplicates = new Set<string>();
    for (const row of cleanupList.rows) {
      if (seen.has(row.id)) { duplicates.add(row.id); }
      seen.add(row.id);
    }
    for (const row of visibleHeld) {
      const action = verifiedReleaseAction(row);
      if (action && !duplicates.has(row.id) && exactHeldRun(cleanupList, '', row)) {
        cleanupRuns.push({ id: row.id, generation: row.revision, action });
      }
    }
  }
  const cleanupUnknown = cleanupResults?.some(result => result.outcome === 'Unknown');
  const cleanupPreviewCurrent = cleanupPreview && cleanupPreview.view === cleanupList && cleanupPreview.search === search;
  useEffect(() => { if (cleanupPreview) { cleanupHeading.current?.focus(); } }, [cleanupPreview]);

  const cleanUpHeldRuns = async () => {
    if (!setCleanupResults || !cleanupPreview || !cleanupPreviewCurrent || submitting.current || pending || uncertain || cleanupChecking || cleanupUnknown) { return; }
    const { runs, view: previewView } = cleanupPreview;
    const current = generation.current;
    const results: CleanupResult[] = runs.map(({ id, generation }) => ({ id, generation, outcome: 'Not attempted' }));
    submitting.current = true;
    setCleanupPreview(undefined); setError(''); setMessage(''); setRecoveryResult(undefined);
    try {
      // The enclosing revision identifies the preview, not a global write fence. The controller checks each generation.
      for (const [index, run] of runs.entries()) {
        if (!cleanupMounted.current || generation.current !== current) { break; }
        const command: Command = { target: run.id, targetRevision: run.generation, expectedRevision: previewView.revision,
          requestId: crypto.randomUUID(), consent: true, input: {} };
        const summary = { id: run.id, generation: run.generation, requestId: command.requestId };
        results[index] = { ...summary, outcome: 'Checking' };
        setCleanupResults([...results]);
        let stop = false;
        try {
          const result = await mutate('runs', run.action, command);
          if (!result || !['held', 'unchanged', 'active', 'blocked-by-claims', 'recorded'].includes(result.status)
            || !exactRecoveryResult(command, result)) { throw new Error('Unverified recovery receipt'); }
          const blockers = recoveryBlockerCodes(result.data?.blockers)
            .filter(code => plainRecoveryReasons.has(code) || Object.hasOwn(recoveryBlockerGuidance, code));
          results[index] = { ...summary, blockers,
            outcome: result.status === 'recorded' ? 'Released' : result.status === 'held' ? 'Still held' : 'No change' };
        } catch (failure) {
          if (failure instanceof ManagementRejected) {
            stop = failure.status === 401 || failure.status === 403;
            const detail = stop ? 'Owner authorization was denied. Reconnect as the owner and inspect Runs before taking further action.'
              : failure.status === 409 || failure.status === 404 ? 'This exact run or generation is no longer available. Inspect the refreshed Runs view.'
                : 'The controller refused the request. Inspect run diagnostics or ask the service operator before taking further action.';
            results[index] = { ...summary, outcome: 'Refused', detail };
          } else {
            results[index] = { ...summary, outcome: 'Unknown',
              detail: 'The exact recovery outcome could not be verified. Inspect the refreshed run and its diagnostics, or ask the service operator. Do not retry or submit a replacement based on this response.' };
            stop = true;
          }
        }
        if (stop) { break; }
      }
    } finally {
      submitting.current = false;
      // Publish the in-flight request's result even if the submitting route was left.
      setCleanupResults([...results]);
      if (cleanupMounted.current && generation.current === current) {
        pageHeading.current?.focus();
      }
    }
  };
  const visibleRecoveryResult = recoveryResult && (!target || recoveryResult.command.target === target) ? recoveryResult : undefined;
  const recoveryResultRow = rows.find(row => row.id === visibleRecoveryResult?.command.target);
  const inspect = (id: string) => {
    if (routing && id !== target) { navigate(page, id); return; }
    if (id !== target) { setRecoveryResult(undefined); }
    setQuery(''); setTarget(id);
    if (page === 'diagnostics') { setDiagnosticRun(id); }
    if (operational) { pageHeading.current?.focus(); }
  };
  const recoveryNotice = visibleRecoveryResult && <RunRecoveryResult {...visibleRecoveryResult} inspect={inspect} disabled={disabled} />;
  const actionButton = (action: Action, row?: Row) => <button key={action.id} disabled={disabled}
    className={action.id === 'SAVE' || action.id === CHECK_RECOVERY || action.id === RECONCILE ? 'bestie-primary' : action.destructive ? 'bestie-danger' : undefined}
    onClick={event => { actionTrigger.current = event.currentTarget; void select(action, row); }}>{actionLabel(page, action, !!row)}{action.paid ? ' (paid)' : ''}</button>;
  const inline = pending?.action.id === 'SAVE' && (isDefinitionPage(page) || page === 'settings');
  const reviewingRecovery = page === 'runs' && pending?.action.id === 'RECONCILE';
  const acknowledgingEffects = page === 'runs' && pending?.action.id === 'ACKNOWLEDGE_UNKNOWN_EFFECTS';
  const heading = pending && (inline && pending.rowId && !pending.lockedTarget ? 'Duplicate with new identity' : actionLabel(page, pending.action, !!pending.rowId));
  let projectSaveBlocked = false;
  if (taskScope) {
    try {
      const impact = assessTaskProject(object(objectInput(input).definition), taskScope);
      projectSaveBlocked = impact.saveBlocked;
    } catch { /* Invalid JSON is handled at submission. */ }
  }
  const editor = pending && <section hidden={!!picker} ref={editorRef} tabIndex={-1}
      className="bestie-management-editor" aria-label={heading}>
      {pending.rowId ? <h3>{heading}</h3> : <h2>{heading}</h2>}
      {inline && <p>{page === 'settings' ? 'Replace the partial overlay, not the inherited base or the effective settings.'
        : preservesHidden(page, pending) ? 'Save keeps hidden fields. It does not run a task or activate a schedule.'
        : 'Save replaces the complete definition for this identity. It does not run a task or activate a schedule.'}</p>}
      {inline && page === 'tasks' && (configurationAccess?.capability
        ? <p>Use a reference’s Create button to add a missing definition. Preview and save it separately, then explicitly rebase this task draft to select it.</p>
        : <p>You can still select existing references or enter exact IDs. Creating an agent, project, execution policy, or data policy requires owner Configuration access.
          Save or copy any task edits you want to keep before logging out. <ConfigurationPairingInstructions /></p>)}
      {inline && page === 'tasks' && pending.lockedTarget ? <p role="note">The saved name, instructions, and other editable fields are prefilled. Hidden settings stay unchanged unless you explicitly switch a reusable workspace to Bestie-managed. Set new paths or edit other hidden settings in trusted local configuration.</p>
        : page !== 'tasks' && preservesHidden(page, pending) && <p role="note">Leave existing <code>{'<redacted>'}</code> values in place to keep them on save.</p>}
      {page === 'tasks' && pending.action.id === 'DELETE' && <p>Deleting this task also queues removal of its settled runs and owned reports, inbox items and transcripts, regardless of age. Active and protected data stays on hold.</p>}
      {page === 'reports' && <p>{pending.action.id === 'DELETE'
        ? 'Delete this exact report, its journal-dependent content and report projection copies. This does not cancel or terminate execution, retry delivery, or change learning outcomes.'
        : 'Privacy purge removes supported controlled report copies, but remains incomplete when running-process erasure or dependent projection participants are missing. It does not prove termination or erase external copies.'}</p>}
      <p>{pending.action.paid ? 'This explicit action can use paid models and tools.' : 'This action does not request a paid model call.'}</p>
      {reviewingRecovery ? <>
        <p>Run generation: <strong>{pending.command.targetRevision}</strong>.</p>
        <p>The controller checks its own evidence for this exact attempt. If the checks pass, the run is closed as failed and its claims are released. Otherwise, the claims stay held.</p>
        <p>This does not retry, resume, or start a run, and does not undo or verify external effects.</p>
        <p>A queued successor may start immediately after release.</p>
      </> : acknowledgingEffects ? <>
        <p>Run generation: <strong>{pending.command.targetRevision}</strong>.</p>
        <p>Use this only after checking the external system and reviewing the recovery findings. Prior effects may already have happened. A queued successor may start immediately and cause duplicate effects.</p>
        <p>If all other safeguards pass, Bestie records your owner acknowledgment and closes this exact run as failed without replay. Acknowledgment is not safety evidence and neither verifies nor undoes effects.</p>
      </> : pending.action.destructive && !inline && <p>Changes or deletes controlled data.</p>}
      {actionConsequences[pending.action.id] && <p>{actionConsequences[pending.action.id]}</p>}
      {page !== 'settings' && <label>{inline && !pending.lockedTarget ? 'New identity' : 'Target identity'}<input aria-label="Target identity" disabled={busy || pending.lockedTarget} value={pending.command.target}
        onChange={event => { setConsent(false); setPending({ ...pending, command: { ...pending.command, target: event.target.value } }); }} /></label>}
      {(pending.action.input || pending.action.id === 'RUN') && <fieldset disabled={busy || !!picker}><ManagementForm page={page} action={pending.action.id} text={input} discoverChoices rowFields={view?.rows.find(row => row.id === pending.rowId)?.fields} setText={value => { setInput(value); setConsent(false); setFormError(''); }}
        prefillCompaction={!pending.rowId && !busy && !picker}
        protectedTask={inline && page === 'tasks' && pending.lockedTarget ? pending.original : undefined}
        taskScope={taskScope}
        choiceRefresh={choiceRefresh} createFromPicker={inline && (page === 'automations' || (page === 'tasks' && configurationAccess?.capability)) ? openPicker : undefined} /></fieldset>}
      <details><summary>Request and revision details</summary><p>Revision {pending.command.expectedRevision}; target revision {pending.command.targetRevision}; request {pending.command.requestId}</p></details>
      {(pending.action.input || pending.action.id === 'RUN') && <details><summary>{inline ? 'Review replacement and exact input' : 'Review exact input'}</summary>
        {pending.original && <><h4>Before (observed definition)</h4><pre>{JSON.stringify(pending.original, null, 2)}</pre></>}
        <h4>After (exact proposed input)</h4><pre>{preservesHidden(page, pending) ? (() => {
          try { return JSON.stringify(saveInput(page, pending, objectInput(input)), null, 2); } catch { return input; }
        })() : input}</pre></details>}
      {formError && <p role="alert">{formError}</p>}
      <label><input type="checkbox" checked={consent} disabled={busy} onChange={event => setConsent(event.target.checked)} />{reviewingRecovery
        ? 'I authorize releasing this run’s claims only if the controller verifies the failed exit and cleanup.'
        : acknowledgingEffects ? 'I accept possible duplicate effects and immediate successor execution for this exact run and generation.'
        : 'I authorize this exact action and its displayed cost/data consequences.'}</label>
      <div className="bestie-actions">
        <button className={pending.action.destructive && !inline ? 'bestie-danger' : 'bestie-primary'} disabled={!consent || busy || projectSaveBlocked} onClick={() => { void submit(); }}>{submitLabel(page, pending.action)}</button>
        <button disabled={busy} onClick={() => setPending(undefined)}>Cancel without changes</button>
      </div>
    </section>;

  useEffect(() => {
    if (!pending && !busy && !loadingDraft && actionTrigger.current) {
      actionTrigger.current.focus();
      actionTrigger.current = null;
    }
  }, [pending, busy, loadingDraft]);

  if (taskCreation) {
    const createAction = view?.status === 'available' && view.actions.find(action => action.id === 'SAVE' && action.input && !action.paid);
    return <>
      <p>Saving this task does not run it or activate the automation.</p>
      {error && <p role="alert">{error}</p>}
      {!view && !error && <p role="status">Checking task creation authority...</p>}
      {view && !createAction && <p role="status">Task creation is not available for this owner.</p>}
      {createAction && !pending && !uncertain && actionButton(createAction)}
      {uncertain && <><p role="alert">The task save is not confirmed. Inspect or recover the exact request before selecting a task.</p>
        <button disabled={busy} onClick={() => { void dispatch(uncertain); }}>Recover exact request receipt</button></>}
      {editor}{pickerEditor}
      <button disabled={busy || !!picker} onClick={taskCreation.onCancel}>Back to parent draft</button>
    </>;
  }

  return <main className={`bestie-page bestie-management${operational ? ' bestie-operations' : ''}`}>
    <header className="bestie-management-header">
      <div><h1 ref={pageHeading} tabIndex={operational ? -1 : undefined}>{pageLabel(page)}</h1><p>{descriptions[page]}</p></div>
      <div className="bestie-actions" aria-label="Page actions">
        {view?.actions.filter(action => !recoveryAction(action.id)
          && (!target || !isDefinitionPage(page) || action.id !== 'SAVE')).map(action => actionButton(action))}
        {cleanupRuns.length > 0 && <button disabled={disabled || cleanupUnknown} onClick={() => {
          if (!cleanupList || submitting.current) { return; }
          setCleanupPreview({ view: cleanupList, search, runs: cleanupRuns });
        }}>Clean up held runs</button>}
        <button disabled={filteringDisabled} onClick={() => {
          // Keep the historical result, but require a new review before offering acknowledgment.
          setUnblockPreview(undefined);
          setRecoveryResult(current => current && { ...current, reviewStale: true });
          setRefresh(value => value + 1);
        }}>Refresh</button>
      </div>
    </header>
    {target && <div className={operational ? 'bestie-operation-scope' : undefined}>
      {operational && <span>{page === 'diagnostics' || page === 'runs' ? 'Run' : page === 'reports' ? 'Report' : 'Record'}: <strong>{target}</strong></span>}
      <button disabled={filteringDisabled} onClick={() => inspect('')}>{page === 'diagnostics' ? 'Clear run selection' : 'Back to complete bounded list'}</button>
    </div>}
    {error && <p role="alert">{error}</p>}{message && <p role="status">{message}</p>}
    {loadingDraft && <p role="status">Loading saved edit draft...</p>}
    {savedTask && <section className="bestie-card" aria-label="Saved task">
      <p>Saved task definition: <strong>{savedTask.name}</strong> ({savedTask.id}). This did not run the task.</p>
      <button disabled={filteringDisabled} onClick={() => inspect(savedTask.id)}>Open saved task</button>
    </section>}
    {cleanupResults && !target && <HeldCleanupResults results={cleanupResults} />}
    {cleanupPreview && <section className="bestie-management-editor" aria-label="Held-run cleanup preview">
      <h2 tabIndex={-1} ref={cleanupHeading}>Clean up held runs</h2>
      <p>{cleanupPreview.runs.length} exact runs in the loaded, bounded Runs list{cleanupPreview.search ? ' matching the current search' : ''}. Runs outside this list or search are not included. This is not a service-wide scan.</p>
      {cleanupPreviewCurrent && visibleHeld.length > cleanupPreview.runs.length && <p>{visibleHeld.length - cleanupPreview.runs.length} other visible held records are not eligible for this action.</p>}
      <ul>{cleanupPreview.runs.map(run => <li key={run.id}><code>{run.id}</code> / generation <strong>{run.generation}</strong></li>)}</ul>
      <p>The controller checks each listed generation in order. Only verified recovery can close a run as failed and release its claims. This does not acknowledge unknown effects, verify or undo external effects, or retry or resume a run.</p>
      <p>The service admission fence is unchanged. A queued successor may start after release if admission allows it; this action does not confirm that anything resumed.</p>
      {!cleanupPreviewCurrent && <p role="alert">The observation or search changed. Cancel and open a new preview; nothing was submitted.</p>}
      <div className="bestie-actions">
        <button className="bestie-primary" disabled={!cleanupPreviewCurrent} onClick={() => void cleanUpHeldRuns()}>Confirm verified cleanup</button>
        <button onClick={() => { setCleanupPreview(undefined); pageHeading.current?.focus(); }}>Cancel cleanup</button>
      </div>
    </section>}
    {!recoveryResultRow && recoveryNotice}
    {uncertain && page === 'runs' && recoveryAction(uncertain.action.id) ? <section className="bestie-card" role="alert">
      <p>Run recovery outcome is unknown. Refresh the run observation before taking another action. Do not retry the run or submit replacement work based on this response.</p>
      <button disabled={busy} onClick={() => { setUncertain(undefined); inspect(uncertain.command.target); setRefresh(value => value + 1); }}>Refresh run observation</button>
    </section> : uncertain && <section className="bestie-card" role="alert"><p>{page === 'tasks' && uncertain.action.id === 'RUN'
      ? 'Nothing is retried automatically. Recovering the exact request resends the original command and can admit it if no receipt exists. Inspect Runs first; do not submit replacement work.'
      : 'Action status is uncertain. Inspect current observations. Recovering a receipt resends only the exact original command; it does not authorize replacement work.'}</p>
      <button disabled={busy} onClick={() => { void dispatch(uncertain); }}>Recover exact request receipt</button>
    </section>}
    {receipt && <details><summary>Action receipt</summary><pre>{JSON.stringify(receipt, null, 2)}</pre></details>}
    {!view && !error && <p role="status">Loading authenticated projection...</p>}
    {view && <div className="bestie-management-status"><p role="status">{view.status}: {view.message}</p><small>Revision: {view.revision}</small></div>}
    {page === 'tasks' && target && view && !view.rows.some(row => row.id === target) &&
      <p role="status">Task {target} is not in this authenticated observation. Check the connected owner and profile, or refresh.</p>}
    {pending && !pending.rowId && <>{editor}{pickerEditor}</>}
    <div className="bestie-management-filters">
        {runsList ? <>
          <label>Search Runs<input aria-label="Search Runs" aria-describedby="bestie-run-search-help" disabled={filteringDisabled} value={query} onChange={event => setQuery(event.target.value)} /></label>
          <p id="bestie-run-search-help" className="bestie-muted">Paste a full log correlation ID or <code>run=&lt;ID&gt;</code> to search all retained runs. Other text filters the recent list.</p>
          {invalidLogField && <p role="status">Enter the full 64-character log correlation ID.</p>}
        </> : view && page !== 'settings' && page !== 'activity' && page !== 'diagnostics' && <label>Search this bounded projection<input aria-label="Search this bounded projection" disabled={filteringDisabled} value={query} onChange={event => setQuery(event.target.value)} /></label>}
      {page === 'inbox' && <fieldset disabled={filteringDisabled}><legend>Filter this bounded inbox projection</legend>
        <label><input type="checkbox" checked={unreadOnly} onChange={event => updateFilters({ unreadOnly: event.target.checked })} />Unread only</label>
        <label><input type="checkbox" checked={attentionOnly} onChange={event => updateFilters({ attentionOnly: event.target.checked })} />Needs attention only</label>
        <p>Filters select observed true values only. Unknown markers remain unknown; acknowledgment does not resolve attention.</p>
      </fieldset>}
      {page === 'custom-tools' && (routing ? <form onSubmit={event => {
        event.preventDefault();
        const id = identity(policyDraft.trim());
        if (id && !filteringDisabled) { inspect(id); }
      }}>
        <label>Execution policy identity<input disabled={filteringDisabled} value={policyDraft} onChange={event => setPolicyDraft(event.target.value)} /></label>
        <button type="submit" disabled={filteringDisabled || !identity(policyDraft.trim()) || target === policyDraft.trim()}>Load policy tools</button>
      </form> : <label>Execution policy identity<input aria-label="Execution policy identity" disabled={filteringDisabled} value={target} onChange={event => inspect(event.target.value)} /></label>)}
      {page === 'diagnostics' && <>
        <p id="bestie-diagnostic-run-help">Enter an exact run ID, or browse recorded runs and choose “Inspect run diagnostics”.</p>
        <form className="bestie-diagnostic-lookup" onSubmit={event => {
          event.preventDefault();
          if (!filteringDisabled && requestedRun && requestedRun !== target) { inspect(requestedRun); }
        }}>
          <label>Run ID<input aria-describedby="bestie-diagnostic-run-help" disabled={filteringDisabled} value={diagnosticRun} onChange={event => setDiagnosticRun(event.target.value)} /></label>
          <button type="submit" className="bestie-primary" disabled={filteringDisabled || !requestedRun || target === requestedRun}>Load diagnostics</button>
          <button type="button" disabled={filteringDisabled} onClick={() => navigate('runs')}>Browse runs</button>
        </form>
        {diagnosticRun.trim() && !requestedRun && <p className="bestie-muted">Enter an ID of up to 128 characters using letters, digits, hyphens or underscores, starting with a letter or digit.</p>}
        {target && !!view?.rows.length && <>
          <label>Filter loaded events (optional)<input aria-describedby="bestie-diagnostic-filter-help" disabled={filteringDisabled} value={query} onChange={event => setQuery(event.target.value)} /></label>
          <p id="bestie-diagnostic-filter-help" className="bestie-muted">Try a reason code, phase, or outcome. Leave blank to show all loaded events for this run.</p>
        </>}
      </>}
    </div>
    {view && <>
        {rows.length === 0 && !invalidLogField && (correlation
          ? view.status !== 'unavailable' && <p role="status">No retained run matches this log correlation ID.</p>
          : view.rows.length > 0 ? <p>{page === 'diagnostics' ? 'No loaded events match. Clear the filter to show all loaded events for this run.' : 'No matches in this projection.'}</p> : (view.status === 'available' || (page === 'runs' && ['observed', 'last-recorded'].includes(view.status))) && (page !== 'diagnostics' || target) && <p>{page === 'diagnostics' ? 'No sanitized events in this projection for the selected run.' : target ? 'No matching record in this projection.' : 'No items in this projection.'}</p>)}
      {(page === 'tasks' || page === 'automations' || page === 'runs' || page === 'inbox') && <button disabled={disabled} onClick={() => navigate('reports')}>Browse task / run reports</button>}
      {operational && page !== 'activity' && rows.length > 0 && <p className="bestie-muted">Showing {rows.length} of {view.rows.length} {page === 'diagnostics' ? 'events' : 'records'} in this projection.</p>}
      {page === 'reports' && !target ? <ReportGroups rows={rows} disabled={disabled} navigate={navigate} renderReport={row => renderRow(row, true)} />
        : <div className="bestie-management-records">{rows.map(row => renderRow(row))}</div>}
    </>}
  </main>;

  function renderRow(row: Row, grouped = false) {
        const definitionPage = isDefinitionPage(page);
        const save = definitionPage && row.actions.find(action => action.id === 'SAVE');
        const secondary = definitionPage ? row.actions.filter(action => action.id === 'DELETE' || action.id === 'RESET') : [];
        const canDuplicate = save && !containsRedaction(row.fields);
        const Title = grouped ? 'h5' : 'h2';
        const runId = identity(row.fields.runId ?? object(row.fields.content).runId ?? object(row.fields.context).runId);
        const taskId = identity(row.fields.taskId ?? object(row.fields.context).taskId);
        const name = row.fields.name;
        const taskTitle = typeof name === 'string' && name.trim() && !containsRedaction(name.trim()) ? name : row.id;
        const held = page === 'runs' && heldForRecovery(row.fields);
        const recovery = held ? recoveryActionsFor(row) : [];
        const check = recovery.find(action => action.id === CHECK_RECOVERY);
        const review = recovery.find(action => action.id === RECONCILE);
        const acknowledgment = recovery.find(action => action.id === ACKNOWLEDGE_EFFECTS);
        const diagnostics = <button disabled={disabled} onClick={() => navigate('diagnostics', row.id)}>Inspect run diagnostics</button>;
        const recoveryEditor = pending?.rowId === row.id && recoveryAction(pending.action.id);
        const rowRecoveryNotice = row === recoveryResultRow && recoveryNotice;
        return <article key={row.id}>
          <Title>{page === 'tasks' ? taskTitle : row.title}</Title>
          <p className="bestie-muted">{row.id} <small> / revision {row.revision}</small></p>
          {page === 'runs' && typeof row.fields.logCorrelationId === 'string' && exactLogCorrelationId.test(row.fields.logCorrelationId)
            && <RunLogCorrelation key={row.fields.logCorrelationId} id={row.fields.logCorrelationId} />}
          {page === 'tasks' && row.fields.permitsIndependentRuns === true && <p><span className="bestie-policy-badge">Independent runs</span></p>}
          {held && <section className="bestie-run-recovery" aria-label="Recovery required">
            <h3>Recovery required</h3>
            <p>This run still holds claims. Other runs that need the same claims are blocked until they are released.</p>
            <p>Do not retry this run or submit a replacement while its claims are held.</p>
            <p>Editing the task does not change this run's pinned policy or release its claims.</p>
            {row.fields.independentRuns === true && <p>Independent runs still require verified local closure. This hold does not establish what happened externally.</p>}
            {check ? <p>Check recovery on generation {row.revision} without releasing claims. Releasing claims is a separate action.</p>
              : review ? <p>Review recovery to check whether Bestie can release the claims without retrying this run.</p>
            : <p>{row === unblockRow ? 'Verified recovery' : 'Recovery'} is not offered in this observation. Refresh or ask the service operator to review the hold.</p>}
            <div className="bestie-actions">{check && actionButton(check, row)}{review && actionButton(review, row)}{identity(row.id) && diagnostics}
              {row === unblockRow && <button ref={unblockTrigger} disabled={disabled || unblockNotice?.unknown}
                onClick={() => void unblock(false)}>Unblock run</button>}</div>
            {row === unblockRow && unblockNotice && <p role="alert">{unblockNotice.text}</p>}
            {row === unblockRow && currentUnblock && <section className="bestie-management-editor" aria-label="Unblock run preview">
              <h3 ref={unblockHeading} tabIndex={-1}>Review owner abandonment</h3>
              <p>Run <strong>{currentUnblock.runId}</strong>, generation <strong>{currentUnblock.generation}</strong>.</p>
              <p>Eligible for owner abandonment: {currentUnblock.reason}. Eligibility does not verify cleanup or external effects.</p>
              <p>This irreversibly abandons this generation and releases its claims. External effects remain UNKNOWN; subsequent work may duplicate them. This does not retry, resume, or replay the run, or reopen service admissions.</p>
              <div><label><input type="checkbox" checked={unblockVerified} onChange={event => setUnblockVerified(event.target.checked)} />
                On the original physical host and Bestie home, I independently verified that this generation's worker, custom tools, and all descendants have stopped (including any that escaped the service unit) and all of its resources have been cleaned up.</label></div>
              <div><label><input type="checkbox" checked={unblockAccepted} onChange={event => setUnblockAccepted(event.target.checked)} />
                I accept irreversible abandonment, UNKNOWN effects, and the risk of duplicate effects, without replay.</label></div>
              <div className="bestie-actions">
                <button className="bestie-primary" disabled={filteringDisabled || !unblockVerified || !unblockAccepted}
                  onClick={() => void unblock(true)}>Confirm irreversible abandonment</button>
                <button onClick={() => { setUnblockPreview(undefined); requestAnimationFrame(() => unblockTrigger.current?.focus()); }}>Cancel unblock</button>
              </div>
            </section>}
            {rowRecoveryNotice}
            {acknowledgment && <div>
              <p>Recovery reported only unknown custom effects blocking release. Inspect the external system before deciding whether to accept the risk of duplicate effects.</p>
              {actionButton(acknowledgment, row)}
            </div>}
            {recoveryEditor && editor}
          </section>}
          {!held && rowRecoveryNotice}
          <RowSummary page={page} row={row} detail={!!target} />
          {page === 'runs' && <PendingRunRetention value={row.fields.pendingRetention} />}
          {page === 'runs' && <ClaimHolders value={row.fields.blockedBy} inspect={inspect} disabled={disabled} />}
          {page === 'automations' && row.fields.taskPermitsIndependentRuns === true && <p><span className="bestie-policy-badge">Independent runs (current task)</span></p>}
          {page === 'automations' && <ScheduleObservation fields={object(row.fields.scheduleObservation)}
            inspect={id => navigate('runs', id)} disabled={disabled} />}
          {page === 'activity' && <ActivitySummary fields={row.fields} navigate={navigate} />}
          {page === 'reports' && <ReportNavigation row={row} preview={!grouped && target === row.id}
            routedPreview={routing && { open: preview, setOpen: open => updateFilters({ preview: open }) }} />}
          <div className="bestie-actions">
            {grouped && <button disabled={disabled} onClick={() => inspect(row.id)}>Inspect report {row.title}</button>}
            {!target && (isDefinitionPage(page) || page === 'knowledge') && <button disabled={disabled} onClick={() => inspect(row.id)}>{page === 'knowledge' ? 'Inspect knowledge details' : `Inspect ${page === 'tasks' ? 'task' : 'automation'}`}</button>}
            {page === 'runs' && <>
              {!target && <button disabled={disabled} onClick={() => inspect(row.id)}>Inspect run</button>}
              {!held && diagnostics}
            </>}
            {!grouped && runId && <button disabled={disabled} onClick={() => navigate('runs', runId)}>Inspect referenced run</button>}
            {!grouped && taskId && <button disabled={disabled} onClick={() => navigate('tasks', taskId)}>Inspect referenced task</button>}
            {save && actionButton(save, row)}
            {row.actions.filter(action => action !== save && !secondary.includes(action) && !recoveryAction(action.id))
              .map(action => actionButton(action, row))}
          </div>
          {(secondary.length > 0 || canDuplicate) && <details><summary>More definition actions</summary><div className="bestie-actions">
            {canDuplicate && <button disabled={disabled} onClick={event => { actionTrigger.current = event.currentTarget; void select(save, row, true); }}>Duplicate with new identity</button>}
            {secondary.map(action => actionButton(action, row))}
          </div></details>}
          {pending?.rowId === row.id && !recoveryEditor && <>{editor}{pickerEditor}</>}
          {page === 'settings' && <><p>Effective settings, origins and constraints are read-only observations, not an editable overlay.</p>
            {(['effective', 'origins', 'constraints'] as const).map(key => Object.hasOwn(row.fields, key) && <details key={key}>
              <summary>{key === 'effective' ? 'Effective settings (redacted)' : key === 'origins' ? 'Setting origins' : 'Setting constraints'}</summary><pre>{JSON.stringify(row.fields[key], null, 2)}</pre>
            </details>)}</>}
          <details><summary>Exact management observation</summary><pre>{JSON.stringify(row.fields, null, 2)}</pre></details>
        </article>;
  }
}

const retentionHoldLabels = new Map([
  ['recorded-expiry-pending', 'Recorded retention expiry has not been reached'],
  ['terminal-transition-required', 'Verified terminal transition required'],
  ['claims-held', 'Run claims still held'],
  ['isolation-unverified', 'Run content isolation unverified'],
  ['schedule-occurrence-pending', 'Scheduled occurrence still pending'],
  ['pinned', 'Run pinned by another run'],
  ['retention-hold-recorded', 'Retention hold recorded'],
  ['outcome-references', 'Run outcome still references artifacts, evidence, or a checkpoint'],
  ['accounting-unsettled', 'Usage accounting unsettled'],
  ['delivery-unverified', 'Terminal delivery unverified'],
  ['retention-evidence-unavailable', 'Some retention evidence is unavailable'],
]);

function PendingRunRetention({ value }: { value: unknown }) {
  const { trigger, holds } = object(value);
  if (trigger !== 'task-deletion' && trigger !== 'same-task-admission') {
    return null;
  }
  const reasons = Array.isArray(holds) ? holds.flatMap(code => {
    const label = typeof code === 'string' ? retentionHoldLabels.get(code) : undefined;
    return label ? [label] : [];
  }) : [];
  return <section aria-label="Pending retention">
    <h3>Pending retention</h3>
    <p>{trigger === 'task-deletion' ? 'Task deletion' : 'A later admission of the same task'} queued a retention check for this run.</p>
    {reasons.length > 0 && <><p>Observed hold conditions:</p><ul>{reasons.map(reason => <li key={reason}>{reason}</li>)}</ul></>}
    <p>Read-only observation. This does not establish eligibility or remove any data.</p>
  </section>;
}

function RunLogCorrelation({ id }: { id: string }) {
  const field = useRef<HTMLInputElement>(null);
  const [notice, setNotice] = useState('');
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(id);
      setNotice('Log correlation ID copied.');
    } catch {
      field.current?.focus();
      field.current?.select();
      setNotice('Use your browser copy command to copy the selected ID.');
    }
  };
  return <div className="bestie-actions bestie-log-correlation">
    <label>Log correlation ID<input ref={field} readOnly value={id} size={64} /></label>
    <button type="button" onClick={() => void copy()}>Copy log correlation ID</button>
    {notice && <span role="status">{notice}</span>}
  </div>;
}

function ReportGroups({ rows, disabled, navigate, renderReport }: { rows: Row[]; disabled: boolean; navigate: (page: Page, target?: string) => void; renderReport: (row: Row) => ReactNode }) {
  if (!rows.length) { return null; }
  const groups = new Map<string, Map<string, Row[]>>();
  for (const row of rows) {
    const context = object(row.fields.context);
    const task = identity(row.fields.taskId ?? context.taskId) ?? '';
    const run = identity(row.fields.runId ?? context.runId) ?? '';
    if (!groups.has(task)) { groups.set(task, new Map()); }
    const runs = groups.get(task)!;
    runs.set(run, [...(runs.get(run) ?? []), row]);
  }
  return <section aria-label="Reports grouped by task and run"><h2>Reports by task and run</h2>{[...groups].map(([task, runs]) => <section className="bestie-report-group" key={task}>
    <div className="bestie-actions"><h3>Task: {task || 'unknown'}</h3>{task && <button disabled={disabled} onClick={() => navigate('tasks', task)}>Inspect task {task}</button>}</div>
    {[...runs].map(([run, reports]) => <section className="bestie-report-run" key={run}>
      <div className="bestie-actions"><h4>Run: {run || 'unknown'}</h4>{run && <button disabled={disabled} onClick={() => navigate('runs', run)}>Inspect run {run}</button>}</div>
      {reports.map(renderReport)}
    </section>)}
  </section>)}</section>;
}

function ActivitySummary({ fields, navigate }: { fields: Record<string, unknown>; navigate: (page: Page, target?: string) => void }) {
  const budgets = object(fields.budgets);
  const learning = object(budgets.learning);
  const tasks = object(budgets.tasks);
  const assessment = object(learning.assessment);
  const assessmentReceipts = object(learning.assessmentReceipts);
  const sourceFreshness = object(learning.sources);
  const sourceObservations = Array.isArray(sourceFreshness.items) ? sourceFreshness.items.slice(0, 32).map(object) : [];
  const schedules = object(budgets.schedules);
  const cadence = object(schedules.learningCadence);
  const pending = Array.isArray(schedules.records) ? schedules.records.map(object) : [];
  const unavailable = (section: Record<string, unknown>) => !section.status || ['unknown', 'unavailable'].includes(String(section.status));
  const budgetRows = [
    ['Learning requests', learning.requests], ['Learning tokens', learning.tokens], ['Learning money (USD micros)', learning.micros],
    ['Task requests', tasks.requests], ['Task input tokens', tasks.inputTokens], ['Task output tokens', tasks.outputTokens],
    [`Task money envelope (${String(tasks.currency ?? 'unknown currency')} micros)`, tasks.moneyEnvelopeMicros],
  ] as const;
  const work = object(fields.work);
  const retention = object(fields.retention);
  const journalStorage = object(fields.journalStorage);
  const storage = Array.isArray(fields.storage) ? fields.storage.map(object) : [];
  const records = Array.isArray(fields.runRecords) ? fields.runRecords.map(object) : [];
  const limitRecords = records.filter(record => limitMessage(record)).slice(0, 10);
  const groups = new Map<string, Record<string, unknown>[]>();
  for (const record of records) {
    const status = typeof record.status === 'string' ? record.status : 'unknown';
    groups.set(status, [...(groups.get(status) ?? []), record]);
  }
  const value = (item: unknown) => item === undefined || item === null ? 'unknown' : String(item);
  return <section aria-label="Activity overview">
    <BudgetDenialHistory denials={fields.budgetDenials} activity={{ status: fields.budgetDenialsStatus, navigate }} />
    <section className="bestie-activity-section" aria-label="Recent run limits"><h3>Recent run limits</h3>
      <p>Run dispositions are separate from timestamped budget denial history.</p>
      {limitRecords.length ? <ul>{limitRecords.map(record => {
        const runId = identity(record.runId);
        return <li key={value(record.runId)}><strong>{value(record.taskId)}</strong>: {limitMessage(record)}
          {runId && <> <button onClick={() => navigate('runs', runId)}>Inspect limit for {runId}</button></>}</li>;
      })}</ul> : <p>{['observed', 'last-recorded', 'available'].includes(String(fields.runRecordsStatus))
        ? 'No limit dispositions in the loaded run records.' : 'Recent run records are unavailable.'}</p>}
    </section>
    <p>Captured: {value(fields.sampledAt)}; committed revision: {value(fields.committedRevision)}.</p>
    <p>Work: {value(work?.status)}; last observation: {value(work?.sampledAt)}. Observations do not establish controller liveness or termination.</p>
    <dl className="bestie-activity-totals">{['active', 'queued', 'waiting', 'blocked', 'uncertain'].map(key => <div key={key}><dt>{key}</dt><dd>{value(work[key])}</dd></div>)}</dl>
    <p>Run records: {value(fields.runRecordsStatus)}; owning observation revision: {value(fields.runRecordsRevision)}. Waiting is not an active worker slot; retained claims and cancellation requests are not termination evidence.</p>
    {[...groups].map(([status, entries]) => <section className="bestie-activity-section" key={status} aria-label={`Run state ${status}`}><h3>{status} ({entries.length})</h3><ul className="bestie-activity-runs">{entries.map(record => {
      const runId = identity(record.runId);
      return <li key={value(record.runId)}>
        <strong>{value(record.taskId)} / {value(record.runId)}</strong>
        <p>Invocation: {value(record.invocation)}; claims held: {value(record.claimsHeld)}; cancellation requested: {value(record.cancelRequested)}.</p>
        <p>Admitted: {value(record.admittedAt)}; deadline: {value(record.expiresAt)}.</p>
        <RunResumeTime fields={record} />
        {runId && <div className="bestie-actions"><button onClick={() => navigate('runs', runId)}>Inspect run {runId}</button></div>}
      </li>;
    })}</ul></section>)}
    <section className="bestie-activity-section"><h3>Storage and retention</h3>
      <p>Routine history ceiling: {value(retention.maxAge)} ({value(retention.status)}). Active knowledge, reusable workspaces and required safety receipts may be exempt.</p>
      <p>Storage: {value(fields.storageStatus)}; available bytes: {value(fields.availableStorageBytes)} (as of {value(fields.availableStorageSampledAt)}). Unknown is not zero; partial bytes are not a complete inventory.</p>
      {journalStorage.status === 'measured'
        ? <p>Journal storage: {value(journalStorage.usedBytes)} bytes used of {value(journalStorage.limitBytes)} bytes;
          {' '}{value(journalStorage.reservedBytes)} bytes reserved for existing work and maintenance;
          {' '}at least {value(journalStorage.reclaimableBytes)} bytes reclaimable (as of {value(journalStorage.sampledAt)}).</p>
        : <p>Journal storage: {value(journalStorage.status)}.</p>}
      {storage.length > 0 && <table className="bestie-operation-table"><caption>Storage accounting by category</caption><thead><tr><th scope="col">Category</th><th scope="col">Observation</th></tr></thead>
        <tbody>{storage.map(item => <tr key={value(item.category)}><th scope="row">{value(item.category)}</th><td><Facts entries={[
          ['As of', item.sampledAt], ['Quality', item.status], ['Observed bytes', item.observedBytes], ['Files', item.observedFiles],
          ['Reclaimable bytes', item.reclaimableBytes], ['Protected bytes', item.protectedBytes],
        ]} /></td></tr>)}</tbody></table>}
    </section>
    <details className="bestie-activity-section" aria-label="Budget and schedule observations"><summary>Budgets and schedules</summary>
      <p>Quality: {value(budgets.status)}; captured: {value(budgets.sampledAt)}; committed revision: {value(budgets.revision)}; configuration revision: {value(budgets.configurationRevision)} ({value(budgets.configurationStatus)}). Committed metadata is not spending permission or a runtime acknowledgement.</p>
      <p>Worker slots: configured maximum {value(budgets.configuredMaxWorkerSlots)} ({value(budgets.workerLimitStatus)}); active {value(schedules.activeWorkerSlots)} ({value(schedules.activeStatus)}). Waiting does not occupy an active slot; this is not process-liveness evidence.</p>
      <p>{unavailable(learning) ? `Learning accounting unavailable. ${learning.reasons ?? ''}` : <>Learning: {value(learning.status)}; as of {value(learning.asOf)}; day {value(learning.day)} ({value(learning.timezone)}); tokens {value(learning.tokenQualification)}; eligibility {value(learning.eligibility)}; monetary overrun {value(learning.monetaryOverrun)}.</>}</p>
      <p>{unavailable(tasks) ? `Task accounting unavailable. ${tasks.reasons ?? ''}` : <>Tasks: {value(tasks.status)}; as of {value(tasks.asOf)}; day {value(tasks.day)} ({value(tasks.timezone)}); clock rollback {value(tasks.clockRollback)}. {value(tasks.moneyQualification)}.</>}</p>
      {(!unavailable(learning) || !unavailable(tasks)) && <details><summary>Daily budget accounting</summary>
        <table className="bestie-operation-table"><caption>Daily home accounting including unresolved prior-day reservations</caption><thead><tr><th scope="col">Budget</th><th scope="col">Recorded accounting</th></tr></thead>
          <tbody>{budgetRows.filter(([, item]) => item != null).map(([name, item]) => { const metric = object(item); return <tr key={name}><th scope="row">{name}</th><td><Facts entries={[
            ['Consumed', metric.consumed], ['Reserved', metric.reserved], ['Uncertain (included in reserved)', metric.uncertain],
            ['Ceiling', metric.ceiling], ['Remaining (not permission)', metric.remaining], ['Quality / reasons', `${value(metric.status)}; ${value(metric.reasons)}`],
          ]} /></td></tr>; })}</tbody></table>
      </details>}
      {Array.isArray(tasks.runs) && tasks.runs.length > 0 && <details><summary>Logical-run budgets</summary><ul>{tasks.runs.map(object).map(run => <li key={value(run.runId)}>
        <p>Run {value(run.runId)}: {value(run.status)}; as of {value(run.asOf)}; expires {value(run.expiresAt)}; expired {value(run.expired)}. Invocations {value(run.invocations)} / {value(run.maxInvocations)}, remaining {value(run.remainingInvocations)}; requests {value(run.requests)} / {value(run.maxRequests)}, remaining {value(run.remainingRequests)}; tool calls {value(run.toolCalls)} / {value(run.maxToolCalls)}, remaining {value(run.remainingToolCalls)}.</p>
        {run.estimatedTokenBudget === true && <p>Estimated token targets are not hard ceilings. Requests without observed usage: {value(run.requestsWithoutObservedUsage)}. No monetary reservation.</p>}
        <ul>{['inputTokens', 'outputTokens', 'moneyEnvelopeMicros'].map(key => {
          const metric = object(run[key]);
          if (key !== 'moneyEnvelopeMicros' && (run.estimatedTokenBudget === true || run.costBudgetDisabled === true)) {
            return <li key={key}>{key}: observed {value(metric.observed)}; target {value(metric.target)}.</li>;
          }
          if (run.estimatedTokenBudget === true) {
            return null;
          }
          return <li key={key}>{key}: consumed {value(metric.consumed)}; reserved {value(metric.reserved)}; uncertain (included) {value(metric.uncertain)}; ceiling {value(metric.ceiling)}; remaining {value(metric.remaining)}; {value(metric.status)} {value(metric.reasons)}</li>;
        })}</ul>
        {run.estimatedTokenBudget !== true && <p>Currency {value(run.currency)}; pinned price valid until {value(run.priceValidUntil)}. Recorded bounds are not dispatch permission or a current route qualification.</p>}
      </li>)}</ul></details>}
      {!unavailable(learning) && <>
      {unavailable(assessmentReceipts) ? <p>Learning assessment receipts unavailable.</p> : <p>Learning assessment receipts: {value(assessmentReceipts.status)}; receipts {value(assessmentReceipts.recordedReceipts)}; last assessed {value(assessmentReceipts.asOf)}; revision {value(assessmentReceipts.revision)}; backlog {value(assessmentReceipts.backlog)}; freshness {value(assessmentReceipts.freshness)}; capacity blocked {value(assessmentReceipts.capacityBlocked)}. {value(assessmentReceipts.reasons)}</p>}
      <details aria-label="Last-recorded learning selection and progress"><summary>Learning selection and progress</summary>
        <p>Learning assessment: {value(assessment.status)}; phase {value(assessment.phase)}; as of {value(assessment.asOf)}; stale after {value(assessment.staleAfter)}; freshness {value(assessment.freshness)}; time fresh {value(assessment.timeFresh)}; revision fresh {value(assessment.revisionFresh)}.</p>
        <p>Observation revision {value(assessment.revision)}; sampled revision {value(assessment.sampledRevision)}; recorded revision {value(assessment.recordedRevision)}; authorization revision {value(assessment.authorizationRevision)}.</p>
        <dl className="bestie-management-facts">{[
          ['Discovered sources', 'discoveredSources'], ['Discovery issues', 'discoveryIssues'], ['Chunking failures', 'chunkingFailures'],
          ['Bounded chunks', 'boundedChunks'], ['Inspected chunks', 'inspectedChunks'], ['Previously assessed chunks', 'assessedChunks'],
          ['Confirmed unassessed chunks', 'confirmedUnassessedChunks'], ['Saved response chunks', 'savedResponseChunks'], ['Reconciliation required chunks', 'reconciliationRequiredChunks'],
          ['Selection limit', 'selectionLimit'], ['Selected chunks', 'selectedChunks'], ['Uninspected chunks (state unknown)', 'uninspectedChunks'],
          ['Staged chunks', 'stagedChunks'], ['Newly assessed chunks', 'newlyAssessedChunks'], ['Dispatched requests', 'dispatchedRequests'],
          ['Preparation failures', 'preparationFailures'], ['Staging failures', 'stagingFailures'],
        ].map(([label, key]) => <div key={key}><dt>{label}</dt><dd>{value(assessment[key])}</dd></div>)}</dl>
        <p>Capacity reason: {value(assessment.capacityReason)}. {value(assessment.reasons)}</p>
        <p>Last-recorded bounded selection and cumulative tick progress only, not live backlog or admission permission. Uninspected chunks have unknown assessment state and do not prove unassessed work or global backlog. Time and revision freshness do not revalidate sources or authorization; no source discovery runs on activity refresh.</p>
      </details>
      <details aria-label="Last-recorded source freshness"><summary>Source freshness</summary>
        <p>Observation: {value(sourceFreshness.status)}; as of {value(sourceFreshness.asOf)}; stale after {value(sourceFreshness.staleAfter)}; freshness {value(sourceFreshness.freshness)}; recorded revision {value(sourceFreshness.recordedRevision)}; omitted observation items {value(sourceFreshness.omittedItems)}. {value(sourceFreshness.reasons)}</p>
        <table className="bestie-operation-table"><caption>Last-recorded learning progress by source chunk, not whole-source completion or current retention</caption>
          <thead><tr><th scope="col">Source</th><th scope="col">Chunk observation</th></tr></thead>
          <tbody>{sourceObservations.map((source, index) => <tr key={`${value(source.sourceId)}-${index}`}>
            <th scope="row">{value(source.sourceId)}</th><td><Facts entries={[
              ['Last-recorded state', source.state], ['Reason', source.reason], ['Last progress', source.lastProgressAt],
              ['Observed chunk revision', source.contentRevision], ['Assessment identity', source.assessmentKey], ['Unknown revision reason', source.revisionUnknownReason],
            ]} /></td>
          </tr>)}</tbody>
        </table>
        <p>Queued, staged or assessing work is not successful retention. Automatic learning requires a stable source (default 15-minute grace) and finite batch budgets; continuously active conversations may remain ineligible. These are bounded last-recorded observations, not a source scan on refresh.</p>
        <p>Published knowledge is for a new or explicitly refreshed compatible snapshot; an unrelated active prompt keeps its existing pin. For immediate retention, use the model-free explicit remember action in Knowledge.</p>
        <button onClick={() => navigate('knowledge')}>Open Knowledge for explicit remember</button>
      </details>
      <p>{value(learning.reasons)} Capacity reasons: {value(learning.capacityReasons)} ({value(learning.capacityStatus)})</p>
      </>}
      {unavailable(schedules) ? <p>{`Schedule observations unavailable. ${schedules.reasons ?? ''}`}</p> : <>
      <p>Schedules: {value(schedules.status)}; revision {value(schedules.revision)}; as of {value(schedules.asOf)}; captured {value(schedules.sampledAt)}. {value(schedules.reasons)}</p>
      <p>Next task forecast: {value(schedules.nextTaskOccurrence)}; status {value(schedules.nextTaskStatus)}; reasons {value(schedules.nextTaskReasons)}.</p>
      <p>Next learning forecast: {value(schedules.nextLearningOccurrence)}; status {value(schedules.nextLearningStatus)}; reasons {value(schedules.nextLearningReasons)}. Forecasts are not dispatch permission; pending occurrences are separate.</p>
      <p>Learning cadence: {value(cadence.status)}; as of {value(cadence.asOf)}; next eligible {value(cadence.nextEligible)}. Cadence eligibility is not a committed scheduled occurrence.</p>
      <ul aria-label="Pending schedule records and separate forecasts">{pending.map((record, index) => <li key={`${value(record.id)}-${index}`}>{value(record.kind)} {value(record.id)}: pending {value(record.pendingOccurrence)} at {value(record.pendingInstant)}; evaluated through {value(record.asOf)}; revision {value(record.revision)}; coalesced {value(record.coalesced)}; record status {value(record.status)}. Separate next forecast: {value(record.nextOccurrence)}; status {value(record.nextOccurrenceStatus)}; reasons {value(record.nextOccurrenceReasons)}.</li>)}</ul>
      </>}
      <p>Unknown is not zero or available capacity. Unresolved usage remains reserved across days; monetary envelopes are not remote charge receipts.</p>
    </details>
  </section>;
}

function RunResumeTime({ fields }: { fields: Record<string, unknown> }) {
  if (typeof fields.status !== 'string' || fields.status.toLowerCase() !== 'waiting') { return null; }
  return <p>Earliest resume time: <LocalTimestamp
    value={fields.nextEligible} fallback="Unavailable. Inspect run diagnostics."
  /></p>;
}

const recoveryBlockerGuidance: Record<string, string> = {
  'service-fenced': 'The controller is fenced. Ask the service operator to verify ownership and drain status before checking again.',
  'attempt-unavailable': 'The exact worker attempt is missing. Inspect run diagnostics and ask the service operator to investigate the controller record.',
  'nonzero-worker-exit-unverified': 'The controller has no verified nonzero exit for this attempt. Ask the service operator to check the worker exit record; a cancellation request or missing worker is not evidence.',
  'resources-not-drained': 'Managed resources are not confirmed drained. Ask the service operator to check custom tool, HTTPS, and Git activity for this attempt.',
  'mediated-effects-unsettled': 'Managed tool or Git effects are still unsettled. Inspect run diagnostics and ask the service operator to investigate the recorded effects.',
  [acknowledgmentBlocker]: 'Custom effects could not be verified. Inspect the external system before considering any further action; duplicate effects are possible.',
  'custom-effect-history-unverified': 'Custom effect records are invalid or unavailable. Ask the operator to investigate; acknowledgment cannot override these records.',
  'git-effects-unsettled': 'Use verified Git reconciliation and check run diagnostics. Acknowledgment cannot override Git obligations.',
  'no-unknown-effects-to-acknowledge': 'Use ordinary verified reconciliation instead; no eligible unknown effects were found.',
  'outcome-present': 'An outcome already exists. Review the run and Inbox outcome instead of using failed-run recovery.',
  'request-accounting-unsettled': 'Request accounting is still unsettled. Ask the service operator to review the request records for this attempt.',
  'report-staging-cleanup-unverified': 'The controller cannot verify report staging cleanup. Ask the service operator to check managed report staging for this attempt.',
};

const plainRecoveryReasons = new Map([
  ['worker-termination-proof-unavailable', 'Bestie could not verify that this run\'s worker stopped and its resources were cleaned up. A restart or a missing worker process is not proof. Ask the service operator to investigate.'],
  ['active-owner-or-drain-required', 'Only the controller that owns the service can check its live resources. Use its Management UI, or ask the service operator to finish shutting down active work (a drain) before inspecting recovery offline.'],
]);

function ClaimHolders({ value, inspect, disabled }: { value: unknown; inspect: (id: string) => void; disabled: boolean }) {
  const holders = Array.isArray(value) ? value.map(object).filter(item => identity(item.runId)) : [];
  if (!holders.length) { return null; }
  return <section aria-label="Blocking runs">
    <p>Waiting on claims held by another run. Open the blocking run to cancel active work or review held recovery.</p>
    <ul>{holders.map(holder => <li key={String(holder.runId)}>
      <button disabled={disabled} onClick={() => inspect(String(holder.runId))}>Open blocking run {String(holder.runId)}</button>
      {' '}({runStatus(holder.status)}, generation {String(holder.generation)}{typeof holder.reason === 'string' && `, ${holder.reason}`})
    </li>)}</ul>
  </section>;
}

function ScheduleObservation({ fields, inspect, disabled }: {
  fields: Record<string, unknown>; inspect: (id: string) => void; disabled: boolean;
}) {
  const pending = typeof fields.pendingOccurrence === 'string' && fields.pendingOccurrence;
  return <section aria-label="Recorded schedule state">
    <h3>Recorded schedule state</h3>
    {fields.status === 'last-recorded' ? <>
      <Facts entries={[
        ['Pending occurrence', pending || 'None recorded'],
        ...(pending ? [['Pending since', fields.pendingInstant, 'timestamp'] as [string, unknown, 'timestamp']] : []),
        ['Last expired occurrence', fields.expiredOccurrence],
        ['Coalesced', fields.coalesced],
        ['Evaluated through', fields.evaluatedThrough, 'timestamp'],
      ]} />
<ClaimHolders value={fields.blockedBy} inspect={inspect} disabled={disabled} />
      <p>Last committed observation for this definition, not proof of activation or dispatch.</p>
    </> : <p>{fields.status === 'revision-mismatch' ? 'The last recorded schedule belongs to a different definition revision.'
      : 'No schedule state is available for this definition.'}</p>}
  </section>;
}

function AutomationSummary({ fields }: { fields: Record<string, unknown> }) {
  if (fields.status === 'removed-by-overlay') {
    return <Facts entries={[[ 'Status', fields.status ]]} />;
  }
  const trigger = object(fields.triggerDetails);
  const forecast = object(fields.scheduleForecast);
  const details: [string, unknown, 'timestamp'?][] = [];
  switch (trigger.type) {
    case 'once': details.push(['At', trigger.instant, 'timestamp']); break;
    case 'interval': details.push(['Every', trigger.interval], ['Anchor', trigger.anchor, 'timestamp']); break;
    case 'daily': details.push(['Local time', trigger.time], ['Time zone', trigger.timezone],
      ['Days', Array.isArray(trigger.weekdays) ? trigger.weekdays.join(', ') : 'Every day']); break;
    case 'cron': details.push(['Expression', trigger.expression], ['Time zone', trigger.timezone]); break;
  }
  const next: [string, unknown, 'timestamp'?] = ['Next scheduled occurrence', 'Unavailable'];
  if (forecast.status === 'calculated') {
    next[1] = forecast.nextInstant;
    next[2] = 'timestamp';
  } else if (forecast.status === 'disabled') {
    next[1] = 'Disabled';
  } else if (forecast.status === 'no-upcoming') {
    next[1] = 'No upcoming occurrence found';
  }
  const task = fields.task ?? object(fields.action).task;
  return <section aria-label="Automation schedule summary">
    <Facts entries={[
      ['Schedule', fields.enabled === true ? 'Enabled in definition' : 'Disabled in definition'],
      ['Trigger', trigger.type ?? (typeof fields.trigger === 'string' ? fields.trigger : object(fields.trigger).type)],
      ...details,
      ...(typeof task === 'string' ? [['Task', task] as [string, unknown]] : []),
      next,
    ]} />
    {forecast.status === 'calculated' && <p>Calculated from the last committed schedule, not a dispatch guarantee.</p>}
  </section>;
}

function HeldCleanupResults({ results }: { results: CleanupResult[] }) {
  const counts = Object.fromEntries(cleanupOutcomes.map(outcome => [outcome, 0]));
  for (const result of results) { counts[result.outcome]++; }
  return <section className="bestie-card" aria-label="Held-run cleanup results">
    <h2>Latest held-run cleanup results</h2>
    <p role="status">{results.length} selected. {cleanupOutcomes.filter(outcome => outcome !== 'Checking' || counts.Checking)
      .map(outcome => `${outcome}: ${counts[outcome]}`).join('; ')}.</p>
    <p>These are results of the confirmed requests, not current run status. The service admission fence was not changed; successor execution was not confirmed.</p>
    {counts.Unknown > 0 && <p role="alert">Cleanup stopped at an unknown outcome. No request was retried. Inspect the exact run before taking further action; another cleanup cannot be started from this page.</p>}
    <ul>{results.map(({ id, generation, outcome, requestId, blockers, detail }) => <li key={id}>
      <strong>{id}</strong> / generation {generation}: <strong>{outcome}</strong>.
      {detail && <p>{detail}</p>}
      {outcome === 'Released' && <p>The controller reports this run closed as failed and its claims released without replay. The release may already have been recorded.</p>}
      {outcome === 'Not attempted' && <p>No request was sent for this run.</p>}
      {(outcome === 'Still held' || outcome === 'No change') && <RecoveryBlockers data={{ blockers }} showFallback />}
      {requestId && <small>Request: <code>{requestId}</code></small>}
    </li>)}</ul>
  </section>;
}

function RecoveryBlockers({ data, showFallback }: { data: Result['data']; showFallback: boolean }) {
  const blockers = recoveryBlockerCodes(data?.blockers);
  const guidance = Array.isArray(data?.guidance) ? data.guidance : [];
  const fallback = 'Review the action receipt and run diagnostics, then ask the service operator to investigate.';
  return blockers.length ? <ul>{blockers.map((code, index) => <li key={index}>
    {code && <><code>{code}</code>: </>}{plainRecoveryReasons.get(code) ?? (typeof guidance[index] === 'string' && guidance[index].trim()
      ? guidance[index] : (Object.hasOwn(recoveryBlockerGuidance, code) && recoveryBlockerGuidance[code]) || fallback)}
  </li>)}</ul> : showFallback ? <p>No blocker details were returned. {fallback}</p> : null;
}

function RunRecoveryResult({ actionId, command, result, inspect, disabled }: RecoveryReceipt & { inspect: (id: string) => void; disabled: boolean }) {
  const checking = actionId === CHECK_RECOVERY;
  return <section className="bestie-card" aria-label="Run recovery result">
    <h3>{checking ? 'Last recovery check' : 'Last recovery result'}</h3>
    <p role="status">Run <strong>{command.target}</strong>, generation <strong>{command.targetRevision}</strong>: {result.status === 'held'
      ? checking ? 'Claims retained' : 'No change: claims were not released and remained held'
      : result.status === 'recorded' ? 'Controller reports the run closed as failed and claims released without replay'
        : result.status === 'ready' ? 'No blockers reported at check time'
          : result.status === 'released' ? 'Claims already released'
            : result.status === 'unknown' ? 'Recovery result unknown; check this generation again' : 'No change from this request'}.</p>
    {checking && <p>This check did not release claims or verify external effects. Any release requires a separate action and a fresh backend check.</p>}
    <ClaimHolders value={result.data?.blockedBy} inspect={inspect} disabled={disabled} />
    {result.status !== 'unknown' && <RunSettlement fields={result.data ?? {}} />}
  <RecoveryBlockers data={result.data} showFallback={result.status === 'held'} />
    {result.status === 'held' && <p>Do not retry this run or submit a replacement while its claims are held.</p>}
    {result.status === 'recorded' && <p>The release may have already been recorded before this request. Claim release does not establish what happened externally. A queued successor may start immediately.</p>}
  </section>;
}

const settlements = new Map([
  ['checking-closure', 'Checking local closure'],
  ['held', 'Claims held; reconciliation required'],
  ['closed', 'Closed; claims released'],
  ['released-effects-unconfirmed', 'Claims released; external effects remain unconfirmed'],
  ['released-verified-orphan', 'Claims released after verified orphan recovery'],
  ['released-effects-acknowledged', 'Claims released after owner acknowledgment; external effects were not verified'],
]);

function RunSettlement({ fields }: { fields: Record<string, unknown> }) {
  if (typeof fields.independentRuns !== 'boolean' && typeof fields.settlement !== 'string') { return null; }
  const settlement = typeof fields.settlement === 'string' ? settlements.get(fields.settlement) : undefined;
  return <Facts entries={[
    ['Run policy (pinned at admission)', typeof fields.independentRuns === 'boolean'
      ? fields.independentRuns ? 'Independent runs enabled' : 'Independent runs not enabled' : undefined],
    ['Settlement', settlement ?? (fields.settlement == null ? 'Not recorded' : undefined)],
  ]} />;
}

function Facts({ entries }: { entries: [string, unknown, 'timestamp'?][] }) {
  return <dl className="bestie-operation-facts">{entries.map(([label, item, kind]) => <div key={label}>
    <dt>{label}</dt><dd>{kind === 'timestamp' ? <LocalTimestamp value={item} fallback="unknown" />
      : typeof item === 'boolean' || typeof item === 'number' || (typeof item === 'string' && item) ? String(item) : 'unknown'}</dd>
  </div>)}</dl>;
}

function reportTimestamp(value: unknown): unknown {
  // Purged reports retain a history row but use zero for unavailable timestamps.
  return value === 0 ? undefined : value;
}

function ReportNavigation({ row, preview, routedPreview }: {
  row: Row; preview: boolean; routedPreview?: { open: boolean; setOpen: (open: boolean) => void };
}) {
  const [now, setNow] = useState(Date.now);
  const [localPreview, setLocalPreview] = useState(false);
  const previewOpen = routedPreview?.open ?? localPreview;
  const setPreviewOpen = routedPreview?.setOpen ?? setLocalPreview;
  const expiresAt = typeof row.fields.expiresAt === 'number' && Number.isFinite(row.fields.expiresAt) ? row.fields.expiresAt : undefined;
  const expired = expiresAt !== undefined && expiresAt <= now;
  const canPreview = preview && !expired && row.fields.status === 'published';
  const previewDialog = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    if (canPreview && previewOpen) { previewDialog.current?.showModal(); }
  }, [canPreview, previewOpen]);
  useEffect(() => {
    if (expiresAt === undefined || expiresAt <= Date.now()) { return; }
    const timer = window.setTimeout(() => setNow(Date.now()), Math.min(2147483647, expiresAt - Date.now()));
    return () => window.clearTimeout(timer);
  }, [expiresAt, now]);
  const location = object(row.fields.location);
  const candidate = reportLink(location.viewerUrl);
  const href = expiresAt !== undefined && !expired && row.fields.status === 'published'
    && location.servingStatus === 'ready' && candidate && new URL(candidate).pathname === `/reports/${row.id}` ? candidate : undefined;
  return <>
    <Facts entries={[
      ['Publication', expired ? 'expired' : row.fields.status], ['Published at', reportTimestamp(row.fields.publishedAt), 'timestamp'],
      ['Expires at', reportTimestamp(expiresAt), 'timestamp'], ['Viewer', location.servingStatus], ['Privacy purge', row.fields.privacyPurgeStatus],
    ]} />
    <p>Unverified task output. {href
      ? <a href={href} target="_blank" rel="noopener noreferrer">Open separately paired report viewer</a>
      : 'No ready serving URL. Start and pair the separate report viewer explicitly; this page never starts a listener.'}</p>
    {canPreview && <>
      <button type="button" onClick={() => setPreviewOpen(true)}>Preview report</button>
      {previewOpen && <dialog ref={previewDialog} className="bestie-report-dialog" aria-label="Report preview"
        onCancel={event => { event.preventDefault(); setPreviewOpen(false); }}>
        <ManagementReportPreview id={row.id} close={() => setPreviewOpen(false)} />
      </dialog>}
    </>}
  </>;
}

function FailureCause({ fields }: { fields: Record<string, unknown> }) {
  const cause = object(fields.failureCause);
  if (typeof cause.code !== 'string' || typeof cause.detail !== 'string') { return null; }
  const excerpt = fields.failureExcerpt;
  return <section aria-label="Failure cause" className="bestie-diagnostic-detail">
    <p><strong>Failure cause:</strong> {cause.detail}</p>
    <Facts entries={[[ 'Failure code', cause.code ], [ 'Failure phase', cause.phase ]]} />
    {cause.code === 'TURN_INTERNAL' && Array.isArray(excerpt) && excerpt.length > 0 && excerpt.every(line => typeof line === 'string') &&
      <pre aria-label="Exception excerpt" className="whitespace-pre-wrap break-words">{excerpt.join('\n')}</pre>}
  </section>;
}

const budgetLimitMessages = new Map([
  ['daily-money-limit', 'Blocked by the daily monetary limit.'],
  ['run-money-limit', 'Blocked by the run’s monetary limit.'],
  ['daily-request-limit', 'Blocked by the daily provider request limit.'],
  ['run-request-limit', 'Blocked by the run’s provider request limit.'],
  ['daily-input-token-limit', 'Blocked by the daily input token limit.'],
  ['daily-output-token-limit', 'Blocked by the daily output token limit.'],
  ['run-input-token-limit', 'Blocked by the run’s input token limit.'],
  ['run-output-token-limit', 'Blocked by the run’s output token limit.'],
  ['run-tool-call-limit', 'Blocked by the run’s tool call limit.'],
  ['run-invocation-limit', 'No invocation slots remain for this run.'],
  ['invocation-limit-exhausted', 'No invocation slots remain for this run.'],
  ['request-limit-exhausted', 'No provider request slots remain for this run.'],
  ['token-limit-exhausted', 'The run reached its cumulative input or output token limit.'],
  ['observed-token-target-reached', 'Recorded usage reached the run’s cumulative input or output token target.'],
  ['continuation-disabled', 'Continuation was disabled for this run.'],
  ['continuation-budget-unavailable', 'The controller had no usable invocation budget for a continuation.'],
  ['run-lifetime-expired', 'The run reached its admitted lifetime deadline.'],
  ['next-evaluation-after-lifetime', 'The requested next evaluation is at or after the run’s lifetime deadline.'],
  ['minimum-delay-after-lifetime', 'The minimum continuation delay leaves no time before the run’s lifetime deadline.'],
]);

function BudgetDenialHistory({ denials, activity }: {
  denials: unknown;
  activity?: { status: unknown; navigate: (page: Page, target?: string) => void };
}) {
  const rows = Array.isArray(denials) && (!activity || activity.status === 'last-recorded') ? denials.map(object) : undefined;
  return <section className="bestie-activity-section" aria-label="Budget denial history">
    <h3>Budget denial history</h3>
    {!rows ? <p>Budget denial history is unavailable.</p> : rows.length === 0 ? <p>No recorded budget denials.</p> :
      <ul>{rows.map((denial, index) => {
        const runId = identity(denial.runId);
        const taskId = activity && typeof denial.taskId === 'string' && denial.taskId;
        const limit = typeof denial.limit === 'string' ? denial.limit : '';
        const currency = typeof denial.currency === 'string' ? denial.currency : '';
        const unit = currency || limit.split('-').includes('money') ? `${currency ? `${currency} ` : ''}micros` : '';
        const amount = (item: unknown) => typeof item === 'number' && Number.isFinite(item) ? unit ? `${item} ${unit}` : item : undefined;
        const message = (typeof denial.detail === 'string' && denial.detail.trim() && denial.detail)
          || budgetLimitMessages.get(limit) || 'The controller recorded a budget denial.';
        return <li key={`${runId}-${String(denial.observedAt)}-${limit}-${index}`}>
          <p>{message}</p>
          <Facts entries={[
            ['Run', denial.runId], ...(taskId ? [['Task', taskId] as [string, unknown]] : []),
            ['Observed at', denial.observedAt, 'timestamp'], ['Limit', limit],
            ['Used', amount(denial.used)], ['Cap', amount(denial.cap)], ['Requested', amount(denial.requested)],
          ]} />
          {activity && runId && <button onClick={() => activity.navigate('runs', runId)}>Inspect denial for {runId}</button>}
        </li>;
      })}</ul>}
  </section>;
}

function limitMessage(fields: Record<string, unknown>): string | undefined {
  if (fields.reason === 'budget-exhausted') return 'Budget limit reached; the exact controller cause was not recorded.';
  const denial = object(fields.budgetDenial);
  if (typeof denial.detail === 'string') {
    return typeof denial.used === 'number' && typeof denial.cap === 'number'
      ? `${denial.detail} ${denial.used} / ${denial.cap} invocations used.` : denial.detail;
  }
  return undefined;
}

function RowSummary({ page, row, detail }: { page: Page; row: Row; detail: boolean }) {
  const fields = row.fields;
  if (page === 'inbox') {
    const content = object(fields.content);
    return <>
      <p className="bestie-operation-markers">Unread: {typeof fields.unread === 'boolean' ? String(fields.unread) : 'unknown'}; attention: {String(inboxAttention(fields) ?? 'unknown')}.</p>
      <Facts entries={[
        ['Recorded outcome', content.outcome], ['Run', content.runId], ['Expires at', fields.expiresAt, 'timestamp'],
        ...([['Delivery', fields.deliveryStatus], ['Learning', fields.learningStatus], ['Report', fields.reportStatus]] as [string, unknown][])
          .filter(([, item]) => item !== undefined),
      ]} />
      <FailureCause fields={fields} />
    </>;
  }
  if (page === 'runs') {
    const hasFailure = typeof object(fields.failureCause).code === 'string';
    const outcome = object(fields.workerOutcome);
    const limitCode = object(fields.budgetDenial).code;
    return <>
      {detail && <section aria-label="Report publication">
        <h3>Report publication</h3>
        {fields.reportPublicationStatus === 'publication-recorded'
          ? <p>A publication receipt was recorded for this attempt. That does not establish current availability or delivery; check Reports for the retained copy.</p>
          : <p>No publication receipt is available for this attempt. This does not establish whether the publisher rejected the report.</p>}
      </section>}
      {detail && typeof outcome.status === 'string' && <section aria-label="Worker-reported outcome">
        <h3>Worker-reported outcome: {outcome.status}</h3>
        {typeof outcome.summary === 'string' && outcome.summary && <p>{outcome.summary}</p>}
        {typeof outcome.reason === 'string' && outcome.reason && <p><strong>Worker’s explanation: </strong>{outcome.reason}</p>}
        <p>This is the worker’s account, not a confirmed publisher rejection.</p>
      </section>}
      {detail && Array.isArray(fields.budgetDenials) && <BudgetDenialHistory denials={fields.budgetDenials} />}
      {detail && <h3>Controller disposition</h3>}
      {limitMessage(fields) && <p><strong>{limitMessage(fields)}</strong></p>}
      {detail && outcome.status !== 'BLOCKED' && ['continuation-disabled', 'invocation-limit-exhausted'].includes(String(limitCode)) &&
        <p>Review the task’s continuation settings if it was intended to span multiple invocations.</p>}
      {detail && outcome.status !== 'BLOCKED' && ['request-limit-exhausted', 'token-limit-exhausted', 'observed-token-target-reached'].includes(String(limitCode)) &&
        <p>Review the task’s run budget against its expected request and token usage.</p>}
      <Facts entries={[
        ['Admitted at', fields.admittedAt, 'timestamp'], ['Expires at', fields.expiresAt, 'timestamp'],
        ['Recorded state', fields.status], ['Run disposition reason', fields.reason], ['Generation', fields.generation], ['Invocation', fields.invocation],
        ['Claims held', fields.claimsHeld], ['Cancellation requested', fields.cancelRequested],
      ]} />
      <RunResumeTime fields={fields} />
      <RunSettlement fields={fields} />
      <FailureCause fields={fields} />
      {fields.reason === 'invalid-completion' && !hasFailure && <p>Bestie recorded a completion failure but did not retain the exact cause for this run.</p>}
      {fields.reason === 'worker-failed' && <>
        <p>The worker ended without an accepted completion. {!detail && 'Inspect the run for recorded failure details.'}</p>
        {detail && Array.isArray(fields.workerEvidence) && fields.workerEvidence.length > 0 && <section aria-label="Worker failure evidence">
          <strong>Worker and controller observations (newest first)</strong>
          {fields.workerEvidence.map((event, index) => typeof event === 'string' && <pre key={index} style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>{event}</pre>)}
        </section>}
        {detail && !hasFailure && <p>No final cause was confirmed. A worker error or exit code alone does not identify the cause. Inspect run diagnostics for all retained events.</p>}
      </>}
      {fields.reason === 'expired' && <p>The run or its requested continuation exceeded the admitted execution window.</p>}
      {runStatus(fields.status) === 'failed' && !hasFailure && !fields.reason && <p>No controller-classified cause was retained. Check the Inbox and run diagnostics for the recorded outcome and events.</p>}
      {fields.reason === 'effects-unconfirmed' && <p>External effects could not be confirmed.</p>}
      {fields.reason === 'unknown-effects-acknowledged' && <p>The owner acknowledged unknown effects. This run closed as failed without replay or verification of external effects.</p>}
      {fields.cancelRequested === true && !['failed', 'cancelled', 'succeeded'].includes(runStatus(fields.status)) && <p>Cancellation requested. Wait for the owning controller to observe worker exit and cleanup, then refresh.</p>}
    </>;
  }
  if (page === 'diagnostics') {
    return <>
      <Facts entries={[
        ['Phase', fields.phase], ['Outcome', fields.outcome], ['Policy rule', fields.policyRule],
        ['Recorded at', fields.createdAt, 'timestamp'], ['Definition revision', fields.definitionRevision],
      ]} />
      {typeof fields.detail === 'string' && fields.detail && <p className="bestie-diagnostic-detail">{fields.detail}</p>}
      <FailureCause fields={fields} />
    </>;
  }
  if (page === 'automations') { return <AutomationSummary fields={fields} />; }
  const facts: [string, unknown][] = page === 'tasks' ? [['Status', fields.status], ['Mode', fields.mode], ['Agent', fields.agent], ['Policy', fields.executionPolicy]]
    : page === 'knowledge' ? [['Kind', fields.kind], ['Scope', fields.scope], ['Status', fields.status]]
    : page === 'custom-tools' ? [['Description', fields.description], ['Availability', typeof fields.enabled === 'boolean' ? fields.enabled ? 'Enabled' : 'Disabled' : undefined],
      ['Declared access', typeof fields.readonly === 'boolean' ? fields.readonly ? 'Read-only' : 'May write' : undefined]] : [];
  const observed = facts.filter(([, value]) => typeof value === 'string' || typeof value === 'number');
  return observed.length > 0 && <dl className="bestie-management-facts">{observed.map(([label, value]) => <div key={label}>
    <dt>{label}</dt><dd>{String(value)}</dd>
  </div>)}</dl>;
}

const actionLabels: Record<string, string> = {
  RUN: 'Run task', CANCEL: 'Cancel run', RESUME: 'Resume run', CHECK_RECOVERY: 'Check recovery', RECONCILE: 'Review run recovery',
  ACKNOWLEDGE_UNKNOWN_EFFECTS: 'Acknowledge unknown effects',
  ACKNOWLEDGE: 'Mark as read', PURGE: 'Purge controlled content', PREVIEW: 'Preview saved definition',
  DELETE: 'Remove definition', RESET: 'Reset to inherited definition', REMEMBER: 'Remember knowledge', IMPORT: 'Import knowledge',
  ACCEPT: 'Accept proposal', REJECT: 'Reject proposal', FORGET: 'Forget item', REVOKE_SOURCE: 'Revoke source',
  LEARN: 'Start learning', REVERT: 'Revert learned change',
};

function actionLabel(page: Page, action: Action, row: boolean): string {
  if (action.id === 'SAVE') {
    if (page === 'settings') { return 'Edit settings overlay'; }
    return `${row ? 'Edit' : 'New'} ${page === 'tasks' ? 'task' : 'automation'}`;
  }
  if (page === 'settings' && action.id === 'RESET') { return 'Reset settings overlay'; }
  if (page === 'reports' && action.id === 'DELETE') { return 'Delete controlled report'; }
  if (page === 'reports' && action.id === 'PURGE') { return 'Privacy purge report (completion may be blocked)'; }
  return actionLabels[action.id] ?? action.id;
}

function submitLabel(page: Page, action: Action): string {
  if (action.id === 'SAVE') { return page === 'settings' ? 'Save settings overlay' : page === 'tasks' ? 'Save task' : 'Save automation'; }
  if (action.id === 'RUN') { return 'Request task run'; }
  if (page === 'runs' && action.id === 'RECONCILE') { return 'Check and release claims if verified'; }
  if (page === 'runs' && action.id === ACKNOWLEDGE_EFFECTS) { return 'Acknowledge risk and request release'; }
  if (page === 'reports' && action.id === 'PURGE') { return 'Confirm privacy purge'; }
  return `Confirm: ${actionLabel(page, action, true)}`;
}

const actionConsequences: Partial<Record<string, string>> = {
  ACKNOWLEDGE: 'Marking an item read does not resolve attention or outcomes.',
  CANCEL: 'Cancellation does not prove remote effects stopped.',
  RESUME: 'Requests continuation of this recorded run, not a new task run. It does not prove execution started.',
  PURGE: 'Purge does not delete external copies.',
};
