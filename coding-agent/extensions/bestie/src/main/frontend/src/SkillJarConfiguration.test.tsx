import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import { SkillJarConfiguration } from './SkillJarConfiguration';

it('prepares exact local skill registrations without committing the draft', () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  const onChange = vi.fn();
  try {
    act(() => root.render(<SkillJarConfiguration document={{ bestie: { knowledge: { defaultDataPolicy: 'private' } } }}
      readOnly={false} onChange={onChange} />));
    const form = host.querySelector('form')!;
    const input = (name: string) => form.elements.namedItem(name) as HTMLInputElement;
    const submit = () => act(() => { form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true })); });
    input('id').value = 'review';
    input('entry').value = 'checks/instructions.md';
    input('gav').value = 'example:checks:LATEST';
    submit();
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('exact Maven');
    expect(onChange).not.toHaveBeenCalled();

    input('gav').value = 'example:checks:1.0';
    input('tasks').value = 'audit, verify';
    submit();
    expect(onChange).toHaveBeenCalledOnce();
    expect(onChange).toHaveBeenCalledWith({ bestie: { knowledge: {
      defaultDataPolicy: 'private',
      skillJars: { review: { gav: 'example:checks:1.0', entry: 'checks/instructions.md', global: false, tasks: ['audit', 'verify'] } },
    } } });
  } finally {
    act(() => root.unmount());
    host.remove();
    vi.unstubAllGlobals();
  }
});
