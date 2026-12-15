import { afterEach, describe, expect, it, vi } from 'vitest';
import { createRoot } from 'react-dom/client';
import { mountRoot } from './mountRoot';

const { render } = vi.hoisted(() => ({ render: vi.fn() }));
vi.mock('react-dom/client', () => ({ createRoot: vi.fn(() => ({ render })) }));

afterEach(() => {
  document.body.replaceChildren();
  vi.restoreAllMocks();
  vi.clearAllMocks();
});

describe('inline entry bootstrap', () => {
  it('waits until the parser has created the root and mounts only once', () => {
    vi.spyOn(document, 'readyState', 'get').mockReturnValue('loading');
    mountRoot(<div>Management</div>);
    expect(createRoot).not.toHaveBeenCalled();
    document.body.innerHTML = '<div id="root"></div>';
    document.dispatchEvent(new Event('DOMContentLoaded'));
    document.dispatchEvent(new Event('DOMContentLoaded'));
    expect(createRoot).toHaveBeenCalledExactlyOnceWith(document.getElementById('root'));
    expect(render).toHaveBeenCalledTimes(1);
  });

  it.each(['interactive', 'complete'] as const)('mounts immediately when %s', state => {
    vi.spyOn(document, 'readyState', 'get').mockReturnValue(state);
    document.body.innerHTML = '<div id="root"></div>';
    mountRoot(<div>Viewer</div>);
    expect(createRoot).toHaveBeenCalledExactlyOnceWith(document.getElementById('root'));
    expect(render).toHaveBeenCalledTimes(1);
  });

  it('reports a missing root rather than handing null to React', () => {
    vi.spyOn(document, 'readyState', 'get').mockReturnValue('complete');
    expect(() => mountRoot(<div />)).toThrow('Bestie root container is missing');
    expect(createRoot).not.toHaveBeenCalled();
  });
});
