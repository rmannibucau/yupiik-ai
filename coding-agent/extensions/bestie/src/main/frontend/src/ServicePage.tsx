import { useRef, useState, type Dispatch, type SetStateAction } from 'react';
import { ManagementRejected, ownerRestoreAdmissions, type AdmissionFence, type AdmissionRestoration } from './management';

type RestoreReceipt = { status: 'pending' | 'unknown' | 'refused' | 'restored'; fence: AdmissionFence; reason?: string };
export type RestoreAdmissionsState = [RestoreReceipt | undefined, Dispatch<SetStateAction<RestoreReceipt | undefined>>];

function restoreReason(reason?: string) {
  switch (reason) {
    case 'admissions-already-open': return 'Admissions are already open.';
    case 'drain-started': return 'A stop or drain has started. Restore admissions cannot override it.';
    case 'resources-unconfirmed-or-controller-busy': return 'The running service is busy or could not verify that local resources are closed.';
    case 'stale-fence-or-consent': return 'The service fence changed or the confirmation no longer matches.';
    case 'authorization-denied': return 'Owner authorization was denied.';
    default: return 'The running service did not authorize restoration.';
  }
}

export function ServicePage({ restoreState }: { restoreState?: RestoreAdmissionsState }) {
  const localRestoreState = useState<RestoreReceipt>();
  const [receipt, setReceipt] = restoreState ?? localRestoreState;
  const [status, setStatus] = useState<AdmissionRestoration>();
  const [checking, setChecking] = useState(false);
  const [checkError, setCheckError] = useState('');
  const [review, setReview] = useState(false);
  const submitting = useRef(false);
  const pageHeading = useRef<HTMLHeadingElement>(null);
  const busy = checking || receipt?.status === 'pending';
  const sameUncertainFence = receipt?.status === 'unknown' && receipt.fence.generation === status?.generation
    && receipt.fence.revision === status?.revision;
  const eligible = status?.status === 'eligible' && !sameUncertainFence;

  const check = async () => {
    if (busy || submitting.current) { return; }
    submitting.current = true;
    setChecking(true); setStatus(undefined); setCheckError(''); setReview(false);
    try {
      setStatus(await ownerRestoreAdmissions());
    } catch (failure) {
      setCheckError(failure instanceof ManagementRejected ? 'Service status unavailable: owner authorization was denied.'
        : 'Could not verify the current service status. No restoration was requested. Ask the service operator if this persists.');
    } finally {
      submitting.current = false; setChecking(false);
    }
  };

  const restore = async () => {
    if (busy || submitting.current || !status || !eligible || !review) { return; }
    const fence = { generation: status.generation, revision: status.revision };
    submitting.current = true;
    setReceipt({ status: 'pending', fence }); setReview(false); setStatus(undefined);
    pageHeading.current?.focus();
    try {
      const result = await ownerRestoreAdmissions(fence);
      setReceipt(result.status === 'restored' ? { status: 'restored', fence }
        : { status: 'refused', fence, reason: result.reason });
    } catch (failure) {
      setReceipt(failure instanceof ManagementRejected ? { status: 'refused', fence, reason: 'authorization-denied' }
        : { status: 'unknown', fence });
    } finally {
      submitting.current = false;
    }
  };

  return <main className="bestie-page bestie-management bestie-operations">
    <header className="bestie-management-header">
      <div><h1 tabIndex={-1} ref={pageHeading}>Service</h1><p>Check whether the running Bestie service can restore admissions without restarting.</p></div>
      <div className="bestie-actions" aria-label="Page actions">
        <button disabled={busy} onClick={() => void check()}>Check service status</button>
        {eligible && <button className="bestie-primary" disabled={busy || review}
          onClick={() => setReview(true)}>Restore admissions</button>}
      </div>
    </header>
    {checking && <p role="status">Checking service status...</p>}
    {checkError && <p role="alert">{checkError}</p>}
    {receipt?.status === 'pending' && <p role="status">Waiting for the running service to confirm restoration...</p>}
    {receipt?.status === 'restored' && <p role="status">Admissions restored in the running service. No restart or run replay was requested. Eligible queued work can proceed through normal scheduling.</p>}
    {receipt?.status === 'refused' && <p role="alert">Restore admissions refused. {restoreReason(receipt.reason)} Check current service status before taking further action.</p>}
    {receipt?.status === 'unknown' && <p role="alert">Restore admissions outcome unknown. The service may already have reopened admissions. Nothing was retried. Check service status before taking further action. Do not retry this request or replay the abandoned run.</p>}
    {status?.status === 'eligible' && <p role="status">Admissions are fenced. The current service reports that restoration is eligible.</p>}
    {status?.status === 'blocked' && <p role="status">{restoreReason(status.reason)}</p>}
    {sameUncertainFence && status?.status === 'eligible' && <p>Restoration is not offered for the same fence after an unknown outcome. Ask the service operator to verify it.</p>}
    {review && eligible && <section className="bestie-management-editor" aria-label="Restore admissions confirmation"
      tabIndex={-1} ref={element => element?.focus()}>
      <h2>Confirm restoration</h2>
      <p>Restore admissions in this running service (generation <strong>{status.generation}</strong>, fence revision <strong>{status.revision}</strong>).</p>
      <p>This does not stop or restart Bestie, verify external effects, or retry, resume, or replay the abandoned run. Eligible queued work may start once admissions reopen.</p>
      <div className="bestie-actions">
        <button className="bestie-primary" disabled={busy} onClick={() => void restore()}>Confirm restore admissions</button>
        <button disabled={busy} onClick={() => { setReview(false); pageHeading.current?.focus(); }}>Cancel without changes</button>
      </div>
    </section>}
  </main>;
}
