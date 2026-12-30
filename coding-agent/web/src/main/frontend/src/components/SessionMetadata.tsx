import { useEffect, useId, useState, type CSSProperties } from 'react';
export interface AcpOption {
  id: string;
  category: string;
  name: string;
  value: string;
  choices: { id: string; name: string }[];
}
export interface RouteStyle {
  providerDark?: string;
  providerLight?: string;
  modelDark?: string;
  modelLight?: string;
  modelBold?: boolean;
}

export function routeLabelStyle(style: RouteStyle | undefined, field: 'provider' | 'model'): CSSProperties | undefined {
  if (!style) {
    return undefined;
  }
  return {
    '--yca-route-dark': style[`${field}Dark`],
    '--yca-route-light': style[`${field}Light`],
    fontWeight: field === 'model' && style.modelBold ? 'bold' : undefined,
  } as CSSProperties;
}


export interface SessionMetadataProps {
  sessionId: string;
  project?: string;
  gitBranch?: string;
  model?: string;
  flavor?: string;
  provider?: string;
  permissionMode?: string;
  sandboxEnabled?: boolean;
  modelCandidates?: string[];
  providerCandidates?: string[];
  acp?: boolean;
  acpProviderIds?: string[];
  acpOptions?: AcpOption[];
  routeStyle?: RouteStyle;
  providerLocked?: boolean;
  onSetAcpOption?: (option: string, value: string) => void;
  onSetProject: (dir: string) => void;
  onSetModel: (model: string) => void;
  onSetProvider: (provider: string) => void;
  onSetPermissions: (mode: string) => void;
}

export function SessionMetadata({
  sessionId, project, gitBranch, model, flavor, provider, permissionMode, sandboxEnabled,
  modelCandidates, providerCandidates, acp, acpProviderIds, acpOptions, providerLocked, routeStyle,
  onSetAcpOption, onSetProject, onSetModel, onSetProvider, onSetPermissions,
}: SessionMetadataProps) {
  const id = useId();
  const managed = `Managed by ${provider} (ACP)`;
  const label = (name: string) => acpProviderIds?.includes(name) || (acp && name === provider) ? `${name} [ACP]` : name;
  const unattended = permissionMode === 'yolo' || permissionMode === 'full_yolo';
  const sandboxBypassed = permissionMode === 'full_yolo';
  const sandboxActive = sandboxEnabled === true && !sandboxBypassed;
  const sandboxStatus = sandboxBypassed ? 'Bypassed (full_yolo)' : sandboxEnabled === true ? 'Enabled' : sandboxEnabled === false ? 'Disabled' : 'Unknown';
  const permissionColor = permissionMode === 'full_yolo' || (permissionMode === 'yolo' && sandboxEnabled !== true)
    ? 'var(--yca-yolo)'
    : permissionMode === 'yolo'
    ? 'var(--yca-warning)'
    : permissionMode === 'auto_edit'
    ? 'var(--yca-success)'
    : permissionMode === 'ask'
    ? 'var(--yca-plan)'
    : 'var(--yca-muted)';
  const [dirDraft, setDirDraft] = useState(project ?? '');
  useEffect(() => {
    setDirDraft(project ?? '');
  }, [project]);

  return (
    <dl className="yca-session-metadata">
      <div className="yca-metadata-row">
        <dt>Session</dt>
        <dd className="yca-metadata-value" title={sessionId}>{sessionId}</dd>
      </div>
      <div className="yca-metadata-row">
        <dt><label htmlFor={`${id}-project`}>Working dir</label></dt>
        <dd className="yca-metadata-edit">
          <input
            id={`${id}-project`}
            className="yca-metadata-control"
            value={dirDraft}
            title={dirDraft}
            onChange={(e) => setDirDraft(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') {
                onSetProject(dirDraft);
              }
            }}
          />
          <button type="button" onClick={() => onSetProject(dirDraft)}>Set</button>
        </dd>
      </div>
      {gitBranch && (
        <div className="yca-metadata-row">
          <dt>Branch</dt>
          <dd className="yca-metadata-value" title={gitBranch}>{gitBranch}</dd>
        </div>
      )}
      <div className="yca-metadata-row">
        <dt><label htmlFor={`${id}-provider`}>Provider</label></dt>
        <dd>
          <select
            id={`${id}-provider`}
            className="yca-metadata-control yca-route-label"
            style={routeLabelStyle(routeStyle, 'provider')}
            value={provider || ''}
            disabled={providerLocked}
            title={provider}
            onChange={(e) => {
              if (e.target.value) {
                onSetProvider(e.target.value);
              }
            }}
          >
            {provider && <option value={provider}>{label(provider)}</option>}
            {(providerCandidates ?? []).filter((p) => p !== provider).map((p) => (
              <option key={p} value={p}>{label(p)}</option>
            ))}
          </select>
        </dd>
      </div>
      {acp ? <>
        <div className="yca-metadata-row">
          <dt>Controls</dt>
          <dd className="yca-metadata-value" title={managed}>{managed}</dd>
        </div>
        {acpOptions?.map((option, index) => {
          const selectId = `${id}-acp-${index}`;
          return <div key={option.id} className="yca-metadata-row">
            <dt><label htmlFor={selectId}>{option.name}</label></dt>
            <dd>
              <select id={selectId} className="yca-metadata-control yca-route-label" value={option.value}
                style={option.category === 'model' ? routeLabelStyle(routeStyle, 'model') : undefined}
                disabled={providerLocked || !onSetAcpOption || option.choices.length === 0}
                onChange={(e) => onSetAcpOption?.(option.id, e.target.value)}>
                {!option.choices.some((choice) => choice.id === option.value) &&
                  <option value={option.value} disabled>{option.value || 'Not set'}</option>}
                {option.choices.map((choice) => <option key={choice.id} value={choice.id}>{choice.name}</option>)}
              </select>
            </dd>
          </div>;
        })}
      </> : <>
      <div className="yca-metadata-row">
        <dt><label htmlFor={`${id}-model`}>Model</label></dt>
        <dd>
          <select
            id={`${id}-model`}
            className="yca-metadata-control yca-route-label"
            style={routeLabelStyle(routeStyle, 'model')}
            value={model || ''}
            title={model}
            onChange={(e) => {
              if (e.target.value) {
                onSetModel(e.target.value);
              }
            }}
          >
            {model && <option value={model}>{model}</option>}
            {(modelCandidates ?? []).filter((m) => m !== model).map((m) => (
              <option key={m} value={m}>{m}</option>
            ))}
          </select>
        </dd>
      </div>
      {flavor && (
        <div className="yca-metadata-row">
          <dt>Flavor</dt>
          <dd className="yca-metadata-value" title={flavor}>{flavor}</dd>
        </div>
      )}
      <div className="yca-metadata-row">
        <dt><label htmlFor={`${id}-permissions`}>Permissions</label></dt>
        <dd className="yca-metadata-edit">
          <select
            id={`${id}-permissions`}
            className="yca-metadata-control"
            value={permissionMode || 'ask'}
            title="Tool permission level for this session"
            onChange={(e) => {
              if (e.target.value) {
                onSetPermissions(e.target.value);
              }
            }}
          >
            <option value="ask">ask</option>
            <option value="auto_edit">auto_edit</option>
            <option value="yolo">yolo</option>
            <option value="full_yolo">full_yolo (not recommended)</option>
          </select>
          <span
            aria-hidden="true"
            className={unattended ? 'shrink-0 font-bold' : 'inline-block h-2 w-2 shrink-0 rounded-full'}
            title={permissionMode === 'full_yolo' ? 'Sandbox bypassed - not recommended' : undefined}
            style={{
              ...(unattended ? { color: permissionColor } : { background: permissionColor }),
            }}
          >{unattended ? '!' : null}</span>
        </dd>
      </div>
      <div className="yca-metadata-row">
        <dt>Sandbox</dt>
        <dd
          className="yca-metadata-value"
          title="Effective session sandbox state; trusted integrations run outside this boundary"
          style={{ color: sandboxActive ? 'var(--yca-success)' : sandboxEnabled === undefined && !sandboxBypassed ? 'var(--yca-muted)' : 'var(--yca-yolo)' }}
        >{sandboxStatus}</dd>
      </div>
      </>}
    </dl>
  );
}
