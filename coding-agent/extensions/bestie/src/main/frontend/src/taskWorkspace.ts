import type { Row } from './management';

type Fields = Record<string, unknown>;
export type TaskProjectScope = { rows?: Row[]; resolvedProjectIds?: string[]; loading?: boolean; editedId?: string; original?: Fields };

const projectId = (value: unknown) => typeof value === 'string' && /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(value) ? value : undefined;
const belongsTo = (fields: Fields, id: string) => fields.project === id
  || (Array.isArray(fields.projectAliases) && fields.projectAliases.includes(id));

export function assessTaskProject(definition: Fields, scope: TaskProjectScope = {}) {
  const { rows, resolvedProjectIds, loading, editedId, original } = scope;
  const selected = projectId(definition.project);
  const preservedHidden = definition.project === undefined && original?.project === '<redacted>';
  const unchanged = preservedHidden || (selected ? !!original && belongsTo(original, selected)
    : definition.project == null && !original?.project);
  const others = rows?.filter(row => row.id !== editedId && row.fields.status !== 'removed-by-overlay') ?? [];
  const sharing = selected ? others.filter(row => belongsTo(row.fields, selected)) : [];
  const uncertainOthers = others.some(row => row.fields.projectMembershipUncertain === true);
  const unresolved = (definition.project != null && !selected)
    || (preservedHidden && original?.projectMembershipUncertain === true)
    || (original?.projectMembershipUncertain === true && original.project === selected)
    || sharing.some(row => row.fields.projectMembershipUncertain === true)
    || (!!selected && resolvedProjectIds?.includes(selected) === false);

  let workspaceReason: string | undefined;
  if (unresolved) {
    workspaceReason = 'The project is unresolved. Select a resolved private project or use a Bestie-managed workspace.';
  } else if (!selected) {
    workspaceReason = 'Select a private project to use independent runs with a reusable workspace, or use a Bestie-managed workspace.';
  } else if (sharing.length) {
    workspaceReason = 'This project is shared. Select a private project or use a Bestie-managed workspace.';
  } else if (uncertainOthers) {
    workspaceReason = 'Another task has an unresolved project, so exclusivity cannot be confirmed. Resolve that assignment in trusted local configuration or use a Bestie-managed workspace.';
  } else if (!rows) {
    workspaceReason = 'Project exclusivity cannot be confirmed without the full task list.';
  }

  const newlyShared = unchanged ? [] : sharing;
  const invalidatedByUncertainty = !unchanged && unresolved && original?.projectMembershipUncertain !== true;
  const blockedBy = (invalidatedByUncertainty ? others : newlyShared).filter(row => row.fields.workspaceMode === 'reusable'
    && row.fields.independentRuns === true && (!invalidatedByUncertainty || !Array.isArray(row.fields.independentRunsIneligibilityReasons)
      || !row.fields.independentRunsIneligibilityReasons.includes('workspace')));
  return {
    workspaceReason,
    sharing: newlyShared,
    blockedBy,
    unresolved,
    scopeMessage: selected && !rows ? loading ? 'Checking the full task list for project sharing...'
      : 'The full task list is unavailable for this revision. Cancel and refresh before assigning a project.' : undefined,
    saveBlocked: (definition.project != null && !unchanged && !rows) || blockedBy.length > 0
      || (!!workspaceReason && definition.independentRuns === true && reusableWorkspace(definition, original)),
  };
}

export function reusableWorkspace(definition: Fields, saved?: Fields) {
  if (saved) {
    return definition.workspaceMode !== 'managed' && saved.workspaceMode === 'reusable';
  }
  return definition.workspace != null;
}

export function workspacePath(definition: Fields) {
  const workspace = definition.workspace;
  return workspace && typeof workspace === 'object' && 'path' in workspace && typeof workspace.path === 'string' ? workspace.path : '';
}

export function workspaceInputError(definition: Fields, saved?: Fields) {
  if (saved && Object.hasOwn(definition, 'workspace')) {
    return 'Workspace paths cannot be entered in a protected edit. Use trusted local configuration to set a reusable path.';
  }
  if (Object.hasOwn(definition, 'workspaceMode') && (!saved || !reusableWorkspace({}, saved) || definition.workspaceMode !== 'managed')) {
    return 'Remove workspaceMode from the JSON unless switching a saved reusable workspace to Bestie-managed.';
  }
  if (!saved && Object.hasOwn(definition, 'workspace') && !workspacePath(definition).trim()) {
    return 'Enter a reusable workspace path, or remove workspace from the JSON to use a Bestie-managed workspace.';
  }
  return undefined;
}
