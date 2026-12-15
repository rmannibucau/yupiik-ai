import type { Definition, Link, Nodes, Root } from 'mdast';

// Classification only: the server's LocalFileLink parser and preview policy remain authoritative.
export function isLocalFileDestination(url: string): boolean {
  if (!url.trim() || /^[#?]/.test(url) || /[\u0000-\u001f\u007f-\u009f]/.test(url)) {
    return false;
  }
  let path = url;
  if (/^file:/i.test(path)) {
    path = path.slice(5);
    if (path.startsWith('///')) {
      path = path.slice(2);
    } else if (!path.startsWith('/') || path.startsWith('//')) {
      return false;
    }
  }
  path = path.split('#', 1)[0].replace(/:([1-9]\d*)(?::[1-9]\d*)?$/, '');
  if (path.includes('?')) {
    return false;
  }
  try {
    path = decodeURIComponent(path);
  } catch {
    return false;
  }
  return !!path.trim() && !path.startsWith('//') && !path.startsWith('\\\\')
    && !/[\u0000-\u001f\u007f-\u009f]/.test(path)
    && (!/^[a-z][a-z\d+.-]*:/i.test(path) || /^[a-z]:[\\/]/i.test(path));
}

// Parsed links only; code, images, HTML and ordinary path text are never rewritten.
export function remarkLocalFileLinks() {
  return (tree: Root): void => {
    const definitions = new Map<string, Definition>();
    const key = (id: string) => id.toUpperCase();
    function collect(node: Nodes): void {
      if (node.type === 'definition' && !definitions.has(key(node.identifier))) {
        definitions.set(key(node.identifier), node);
      }
      if ('children' in node) {
        for (const child of node.children) {
          collect(child);
        }
      }
    }
    collect(tree);
    function visit(node: Nodes): void {
      if (!('children' in node)) {
        return;
      }
      for (let i = 0; i < node.children.length; i++) {
        let child = node.children[i];
        if (child.type === 'linkReference') {
          const definition = definitions.get(key(child.identifier));
          if (definition && isLocalFileDestination(definition.url)) {
            child = { type: 'link', url: definition.url, title: definition.title, children: child.children, data: child.data };
            // Every mdast parent that accepts linkReference also accepts link.
            (node.children as Nodes[])[i] = child;
          }
        }
        if (child.type === 'link' && isLocalFileDestination(child.url)) {
          mark(child);
        }
        visit(child);
      }
    }
    visit(tree);
  };
}

function mark(link: Link): void {
  const target = link.url;
  link.url = '#';
  link.data = {
    ...link.data,
    hProperties: { ...link.data?.hProperties, 'data-local-file-target': target },
  };
}
