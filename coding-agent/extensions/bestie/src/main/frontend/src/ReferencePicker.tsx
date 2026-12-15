import { useId, useRef, useState } from 'react';

export type ChoiceStatus = 'loading' | 'unavailable';
type ChoiceProps = { label: string; suggestions?: readonly string[]; status?: ChoiceStatus; disabled?: boolean };
type InputProps = ChoiceProps & {
  value: string; change: (value: string) => void; placeholder?: string; maxLength?: number;
  selected?: readonly string[]; add?: (value: string) => void;
};

export function ReferencePicker({ label, suggestions, status, value, change, disabled, placeholder, maxLength, selected, add }: InputProps) {
  const id = useId();
  const input = useRef<HTMLInputElement>(null);
  const [open, setOpen] = useState(false);
  const [filter, setFilter] = useState(false);
  const [active, setActive] = useState<string>();
  const browseable = suggestions !== undefined || status !== undefined;
  const expanded = browseable && open && !disabled;
  const options = [...new Set(status ? [] : suggestions)].filter(item => item && !selected?.includes(item));
  const query = filter ? value.toLowerCase() : '';
  const matches = options.filter(item => item.toLowerCase().includes(query));
  const index = active === undefined ? -1 : matches.indexOf(active);
  const close = () => { setOpen(false); setActive(undefined); };
  const choose = (item: string) => {
    if (add) { add(item); setFilter(false); setActive(undefined); }
    else { change(item); close(); }
    input.current?.focus();
  };
  const canAdd = !!add && !!value.trim() && !/[\r\n]/.test(value) && !selected?.includes(value);
  return <div className="bestie-reference-picker" onBlur={event => {
    if (!event.currentTarget.contains(event.relatedTarget)) { close(); }
  }}>
    <label htmlFor={id}>{label}</label>
    <div className="bestie-reference-controls">
      <input id={id} ref={input} aria-label={label} value={value} disabled={disabled} placeholder={placeholder} maxLength={maxLength}
        autoComplete={browseable ? 'off' : undefined} role={browseable ? 'combobox' : undefined}
        aria-autocomplete={browseable ? 'list' : undefined} aria-expanded={browseable ? expanded : undefined}
        aria-controls={expanded ? `${id}-choices` : undefined} aria-activedescendant={expanded && index >= 0 ? `${id}-${index}` : undefined}
        onChange={event => { change(event.target.value); setFilter(true); setOpen(true); setActive(undefined); }}
        onKeyDown={event => {
          if (event.nativeEvent.isComposing || event.keyCode === 229) { return; }
          if (browseable && (event.key === 'ArrowDown' || event.key === 'ArrowUp')) {
            event.preventDefault();
            if (!expanded) { setFilter(false); setOpen(true); }
            const items = expanded ? matches : options;
            const next = event.key === 'ArrowDown' ? (index + 1) % items.length
              : (index <= 0 ? items.length - 1 : index - 1);
            setActive(items[next]);
          } else if (event.key === 'Escape' && expanded) {
            event.preventDefault(); event.stopPropagation(); close();
          } else if (event.key === 'Enter' && ((expanded && index >= 0) || expanded || add)) {
            event.preventDefault();
            if (expanded && index >= 0) { choose(matches[index]); }
            else if (canAdd) { choose(value); }
            else { close(); }
          }
        }} />
      {browseable && <button type="button" disabled={disabled} aria-label={`Browse ${label} choices`} aria-expanded={expanded}
        aria-controls={expanded ? `${id}-choices` : undefined} onClick={() => {
          if (expanded) { close(); }
          else { setFilter(false); setActive(undefined); setOpen(true); input.current?.focus(); }
        }}>Browse choices</button>}
      {add && <button type="button" disabled={disabled || !canAdd} onClick={() => choose(value)}>Add exact value</button>}
    </div>
    {expanded && <div className="bestie-reference-menu">
      <ul id={`${id}-choices`} role="listbox" aria-label={`${label} choices`}>
        {matches.map((item, i) => <li id={`${id}-${i}`} key={item} role="option" aria-selected={i === index}
          ref={i === index ? element => { element?.scrollIntoView?.({ block: 'nearest' }); } : undefined}
          onMouseDown={event => event.preventDefault()} onClick={() => choose(item)}>{item}</li>)}
      </ul>
      {!matches.length && <small role="status">{status === 'loading' ? 'Loading choices…' : status === 'unavailable' ? 'Choices unavailable. You can enter an exact value.'
        : options.length ? 'No matching choices.' : suggestions?.length ? 'All choices already selected.' : 'No configured choices.'}</small>}
    </div>}
    {!add && !status && !!suggestions?.length && value && !suggestions.includes(value) &&
      <small>Not in the current choices; this value has been kept.</small>}
  </div>;
}

export function ReferenceMultiPicker({ label, value, change, suggestions, status, ordered = false }: ChoiceProps & {
  value: unknown; change: (value: string[] | undefined) => void; ordered?: boolean;
}) {
  const [draft, setDraft] = useState('');
  if (value !== undefined && (!Array.isArray(value) || !value.every(item => typeof item === 'string' && item && !/[\r\n]/.test(item)))) {
    return <p>{label}: unsupported value. Use the advanced editor to change it.</p>;
  }
  const items = (value as string[] | undefined) ?? [];
  return <div className="bestie-reference-multi">
    <ReferencePicker label={label} value={draft} change={setDraft} suggestions={suggestions} status={status} selected={items}
      add={item => { if (!items.includes(item)) { change([...items, item]); setDraft(''); } }} />
    {!!items.length && <ul className="bestie-reference-chips" aria-label={`${label} selected values`}>{items.map((item, i) => <li key={`${i}:${item}`}>
      {item}{!status && suggestions && !suggestions.includes(item) && <small> (not in the current choices)</small>}
      {ordered && i > 0 && <button type="button" aria-label={`Move ${item} earlier in ${label}`} onClick={() => {
        const next = [...items];
        [next[i - 1], next[i]] = [next[i], next[i - 1]];
        change(next);
      }}>Move earlier</button>}
      <button type="button" aria-label={`Remove ${item} from ${label}`} onClick={() => change(items.filter((_, n) => n !== i))}>Remove</button>
    </li>)}</ul>}
    {value === undefined ? <button type="button" onClick={() => change([])}>Set {label.toLowerCase()} to empty</button>
      : <><small>{!items.length && 'Explicitly empty. '}</small><button type="button" onClick={() => change(undefined)}>Unset {label.toLowerCase()}</button></>}
  </div>;
}
