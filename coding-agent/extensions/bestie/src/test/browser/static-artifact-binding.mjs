// Runtime verification only: no DOM-derived allowlist, archive parser or development dependencies.
import { readFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { isAbsolute } from 'node:path';

export const MEMBERS = Object.freeze(['META-INF/bestie/ui/index.html', 'META-INF/bestie/ui/viewer.html']);
export const CONTRACT = 'artifact-static-script-text-not-preview-data-v1';
export const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
const demand = value => { if (!value) { throw new Error('binding'); } };
const digest = value => typeof value === 'string' && /^[0-9a-f]{64}$/.test(value);
const closed = (value, keys) => value !== null && typeof value === 'object' && !Array.isArray(value) &&
  Object.keys(value).sort().join(',') === [...keys].sort().join(',');

export function validateMetadata(value, expectedRoot) {
  demand(digest(expectedRoot));
  demand(closed(value, ['schema', 'contract', 'rootJarSha256', 'members']));
  demand(value.schema === 1 && value.contract === CONTRACT && value.rootJarSha256 === expectedRoot);
  demand(closed(value.members, MEMBERS));
  for (const name of MEMBERS) {
    const member = value.members[name];
    demand(closed(member, ['htmlSha256', 'scripts']) && digest(member.htmlSha256));
    demand(Array.isArray(member.scripts) && member.scripts.length > 0);
    for (const script of member.scripts) {
      demand(closed(script, ['sha256']) && digest(script.sha256));
    }
  }
  return value;
}

export async function loadBinding(metadataPath, expectedMetadataSha256, expectedRoot) {
  demand(typeof metadataPath === 'string' && isAbsolute(metadataPath) && digest(expectedMetadataSha256));
  const raw = await readFile(metadataPath);
  demand(sha256(raw) === expectedMetadataSha256);
  const value = validateMetadata(JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(raw)), expectedRoot);
  return value.members[MEMBERS[0]];
}
