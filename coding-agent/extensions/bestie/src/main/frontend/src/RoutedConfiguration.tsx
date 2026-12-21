import { Navigate, useLocation, useNavigate } from 'react-router';
import { ConfigurationPage } from './ConfigurationPage';
import type { DefinitionCatalog } from './ConfigurationDefinitions';
import { detailIdentity, detailLocation, filterHash } from './manageLocation';

export const configurationCatalogPath = (catalog: DefinitionCatalog) => `/manage/${catalog.path}`;

export function RoutedConfiguration({ capability, onAccessLost, catalog }: {
  capability?: string; onAccessLost: () => void; catalog: DefinitionCatalog;
}) {
  const navigate = useNavigate();
  const { pathname, hash, state } = useLocation();
  const base = configurationCatalogPath(catalog);
  const id = detailIdentity(base, pathname);
  const params = new URLSearchParams(hash.slice(1));
  const layer = params.get('layer') === 'base' ? 'base' : 'overlay';
  const query = params.get('q') ?? '';
  const serialize = (selected: typeof layer, filter: string) => filterHash({ layer: selected === 'base' && selected, q: filter });
  if (id === undefined) { return <Navigate to={{ pathname: base, hash: serialize(layer, query) }} replace />; }
  return <ConfigurationPage capability={capability} onAccessLost={onAccessLost} catalog={catalog} catalogRouting={{
    id, layer, query,
    onQuery: value => { void navigate({ pathname, hash: serialize(layer, value) }, { replace: true, state }); },
    onLayer: selected => { void navigate({ pathname: base, hash: serialize(selected, query) }); },
    onDefinition: next => {
      if (!next && state?.catalogListFrom === base) { void navigate(-1); }
      else {
        void navigate({ pathname: detailLocation(base, next), hash: serialize(layer, query) },
          { state: next ? { catalogListFrom: base } : undefined });
      }
    },
  }} />;
}
