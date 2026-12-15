import type { ComponentType } from 'react';

/** Trusted build-time composition, never executable components supplied by an RPC response.
 * A distribution composes App in the existing entry point; ordinary YCA supplies nothing.
 * Services, not this catalog, authorize access and own task/session lifecycles.
 */
export type UiContribution = {
  title: string;
  pages: ReadonlyArray<{ id: string; label: string; component: ComponentType }>;
};

export function contributionPages(contribution?: UiContribution) {
  const pages = contribution?.pages ?? [];
  const ids = new Set<string>();
  for (const page of pages) {
    if (!/^[a-z][a-z0-9-]*$/.test(page.id) || !page.label.trim() || ids.has(page.id)) {
      throw new Error('Invalid or duplicate UI contribution page');
    }
    ids.add(page.id);
  }
  return pages;
}
