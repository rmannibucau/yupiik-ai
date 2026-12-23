import { Navigate, useLocation, useNavigate } from 'react-router';
import { ManagementPage, type HeldCleanupState, type ManagementFilters } from './BestiePages';
import { detailIdentity, detailLocation, filterHash, managementIdentity } from './manageLocation';
import type { Page } from './management';
import type { RestoreAdmissionsState } from './ServicePage';

const detailPages = new Set<Page>(['tasks', 'automations', 'runs', 'knowledge', 'reports', 'diagnostics', 'custom-tools']);

export function RoutedManagement({ page, configurationCapability, onConfigurationLost, heldCleanup, restoreAdmissions }: {
  page: Page; configurationCapability?: string; onConfigurationLost: () => void; heldCleanup?: HeldCleanupState; restoreAdmissions?: RestoreAdmissionsState;
}) {
  const navigate = useNavigate();
  const { pathname, hash, state } = useLocation();
  const base = `/manage/${page}`;
  const target = detailIdentity(base, pathname);
  const params = new URLSearchParams(hash.slice(1));
  const filters: ManagementFilters = {
    query: params.get('q') ?? '',
    unreadOnly: page === 'inbox' && params.get('unread') === '1',
    attentionOnly: page === 'inbox' && params.get('attention') === '1',
    preview: page === 'reports' && !!target && params.get('preview') === '1',
  };
  const serialize = (value: ManagementFilters) => filterHash({ q: value.query, unread: value.unreadOnly,
    attention: value.attentionOnly, preview: value.preview });
  const updateFilters = (change: Partial<ManagementFilters>, replace = false) => {
    const next = serialize({ ...filters, ...change });
    if (next === hash) { return; }
    if (change.preview === false && state?.reportPreviewFrom === pathname) { void navigate(-1); }
    else {
      void navigate({ pathname, hash: next }, { replace: replace || change.preview === false,
        state: change.preview === true ? { reportPreviewFrom: pathname } : state });
    }
  };
  if (target === undefined || (target && (!detailPages.has(page) || !managementIdentity.test(target)))) {
    return <Navigate to={{ pathname: base, hash: serialize({ ...filters, preview: false }) }} replace />;
  }
  return <ManagementPage page={page} initialTarget={target} configurationAccess={{ capability: configurationCapability, onAccessLost: onConfigurationLost }}
    heldCleanup={heldCleanup} restoreAdmissions={restoreAdmissions} routing={{ filters, updateFilters }} onNavigate={(next, id = '') => {
      if (id && (!detailPages.has(next) || !managementIdentity.test(id))) { return; }
      if (next === page && id === target) { return; }
      if (next === page && !id && state?.managementListFrom === base) { void navigate(-1); return; }
      void navigate(detailLocation(`/manage/${next}`, id), { state: next === page && !target && id ? { managementListFrom: base } : undefined });
    }} />;
}
