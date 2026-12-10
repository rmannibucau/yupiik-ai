import type { Root } from 'mdast';
import { describe, expect, it } from 'vitest';
import { isLocalFileDestination, remarkLocalFileLinks } from './remarkLocalFileLinks';

describe('remarkLocalFileLinks', () => {
  it.each(['src/Main.java', './file.ts#L3-L5', '../README.md:4:2', '/tmp/a%20b.txt', '~/test.txt',
    'file:///tmp/test.ts#L5', 'file:/tmp/test.ts', 'C:/project/test.ts', 'src/a+b.ts'])('classifies local destination %s', target => {
    expect(isLocalFileDestination(target)).toBe(true);
  });

  it.each(['', '#heading', '?query', 'https://example.com/a.ts', 'mailto:a@example.com', 'javascript:alert(1)',
    'data:text/html,test', '//host/path', '\\\\host\\path', 'file://host/path', 'file:relative', 'bad%escape',
    'src/test?download=1', '%2f%2fhost/file', 'src/%00test', '%6aavascript:alert(1)'])('does not activate %s', target => {
    expect(isLocalFileDestination(target)).toBe(false);
  });

  it('keeps the original destination as data while substituting a safe inert href', () => {
    const tree: Root = { type: 'root', children: [{ type: 'paragraph', children: [
      { type: 'link', url: 'file:///tmp/a%20b.ts#L3-L4', title: 'source', children: [{ type: 'text', value: 'File' }] },
    ] }] };
    remarkLocalFileLinks()(tree);
    expect(tree.children[0]).toMatchObject({ children: [{
      type: 'link', url: '#', title: 'source',
      data: { hProperties: { 'data-local-file-target': 'file:///tmp/a%20b.ts#L3-L4' } },
    }] });
  });

  it('resolves case-insensitive references using the first definition and leaves images alone', () => {
    const tree: Root = { type: 'root', children: [
      { type: 'paragraph', children: [
        { type: 'linkReference', identifier: 'FILE', referenceType: 'shortcut', children: [{ type: 'text', value: 'file' }] },
        { type: 'imageReference', identifier: 'file', referenceType: 'shortcut', alt: 'image' },
        { type: 'inlineCode', value: '[file]' },
      ] },
      { type: 'definition', identifier: 'file', url: './first.ts' },
      { type: 'definition', identifier: 'file', url: './second.ts' },
    ] };
    remarkLocalFileLinks()(tree);
    expect(tree.children[0]).toMatchObject({ children: [
      { type: 'link', url: '#', data: { hProperties: { 'data-local-file-target': './first.ts' } } },
      { type: 'imageReference', identifier: 'file' },
      { type: 'inlineCode', value: '[file]' },
    ] });
  });
});
