import { useMemo, useState } from 'react';

type Resource = { label: string; css?: string; auto: boolean };
type Rule = { css: string; order: number; specificity: number };
const metadataName = 'bestie-report-resource';
const maxBytes = 5 * 1024 * 1024;

// Parse only the controller-owned head; leave the report body untouched on the common path.
function resourcesOf(html: string): Resource[] {
  const end = html.indexOf('</head><body>');
  if (end < 0 || !html.slice(0, end).includes(`name="${metadataName}"`)) { return []; }
  const fragment = document.createElement('template');
  fragment.innerHTML = html.slice(0, end);
  return Array.from(fragment.content.querySelectorAll(`meta[name="${metadataName}"]`), node => ({
    label: node.getAttribute('content') ?? '', css: node.getAttribute('data-css') ?? undefined,
    auto: node.getAttribute('data-auto') === 'true',
  })).filter(item => item.label);
}

// Only the sanitizer's closed CSS grammar reaches this point. Applying it as inline declarations
// keeps the viewer CSP unchanged, and an inert template cannot request resources while being parsed.
function withStyles(html: string, styles: Resource[]) {
  if (!styles.length) { return html; }
  const rules = new Map<string, Rule[]>();
  let order = 0;
  for (const resource of styles) {
    for (const [, selector, css] of (resource.css ?? '').matchAll(/([.#]?[A-Za-z][A-Za-z0-9_-]{0,63})\{([^{}]+)\}/g)) {
      const entries = rules.get(selector) ?? [];
      entries.push({ css, order: order++, specificity: selector.startsWith('#') ? 2 : selector.startsWith('.') ? 1 : 0 });
      rules.set(selector, entries);
    }
  }
  const start = html.indexOf('</head><body>') + '</head><body>'.length;
  const end = html.lastIndexOf('</body></html>');
  const fragment = document.createElement('template');
  fragment.innerHTML = html.slice(start, end);
  let size = html.length;
  for (const element of fragment.content.querySelectorAll('*')) {
    const matching = [element.localName, ...Array.from(element.classList, name => `.${name}`)];
    if (element.id) { matching.push(`#${element.id}`); }
    const declarations = matching.flatMap(selector => rules.get(selector) ?? []);
    if (!declarations.length) { continue; }
    size += declarations.reduce((total, rule) => total + rule.css.length + 1, 9);
    if (size > maxBytes) { return undefined; }
    declarations.sort((a, b) => a.specificity - b.specificity || a.order - b.order);
    const inline = element.getAttribute('style');
    element.setAttribute('style', [...declarations.map(rule => rule.css), ...(inline ? [inline] : [])].join(';'));
  }
  const result = html.slice(0, start) + fragment.innerHTML + html.slice(end);
  return result.length <= maxBytes ? result : undefined;
}

export function useReportResources(html: string) {
  const resources = useMemo(() => resourcesOf(html), [html]);
  const [approvals, setApprovals] = useState<{ resources: Resource[]; names: string[] }>();
  const names = approvals?.resources === resources ? approvals.names : undefined;
  if (approvals && approvals.resources !== resources) { setApprovals(undefined); }
  const isAllowed = (item: Resource) => !!item.css && (item.auto || names?.includes(item.label));
  const blocked = resources.filter(item => !isAllowed(item));
  const eligible = blocked.filter(item => item.css);
  const rendered = useMemo(() => withStyles(html, resources.filter(item => item.css && (item.auto || names?.includes(item.label)))), [html, resources, names]);
  const allow = (items: Resource[]) => setApprovals({ resources, names: [...(names ?? []), ...items.map(item => item.label)] });
  const warnings = (blocked.length > 0 || names?.length || rendered === undefined) ? <details className="bestie-report-resources">
    <summary>{blocked.length ? `Blocked resources (${blocked.length})` : rendered === undefined ? 'Report styling unavailable' : 'Resource permissions'}</summary>
    {rendered === undefined && <p>The approved styles would exceed the report size limit. Showing the unstyled version.</p>}
    {eligible.length > 0 && <button type="button" onClick={() => allow(eligible)}>Allow all eligible</button>}
    {!!names?.length && <button type="button" onClick={() => setApprovals(undefined)}>Reset view approvals</button>}
    <ul>{blocked.map(item => <li key={item.label}>{item.label}{' '}{item.css
      ? <button type="button" aria-label={`Allow once: ${item.label}`} onClick={() => allow([item])}>Allow once</button>
      : <small>Not eligible</small>}</li>)}</ul>
  </details> : undefined;
  return { html: rendered ?? html, warnings };
}

export function ReportResourceFrame({ html }: { html: string }) {
  const report = useReportResources(html);
  return <>{report.warnings}<iframe title="Report" sandbox="" referrerPolicy="no-referrer" srcDoc={report.html} /></>;
}
