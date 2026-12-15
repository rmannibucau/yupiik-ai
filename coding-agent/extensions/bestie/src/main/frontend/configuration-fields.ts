import type { RsbuildPlugin } from '@rsbuild/core';
import { readFileSync } from 'node:fs';

export type FusionProperty = {
  name: string;
  ref?: string;
  documentation?: string;
  defaultValue?: unknown;
};

export type ConfigurationField = { description?: string; default?: unknown };

export function projectConfigurationFields(
  classes: Record<string, FusionProperty[]>, roots: ReadonlyArray<readonly [string, string]>,
) {
  const fields: Record<string, ConfigurationField> = Object.create(null);
  function visit(type: string, prefix: string, ancestors: ReadonlySet<string>) {
    if (ancestors.has(type)) { return; }
    const seen = new Set([...ancestors, type]);
    for (const property of classes[type] ?? []) {
      const name = property.name.replace(/^yca\.(?:bestie\.|tui\.)?/, '');
      if (name.endsWith('.$index.key')) { continue; }
      const relative = name.replaceAll('.$index.value', '.*').replaceAll('.$index', '[]');
      const path = prefix ? `${prefix}.${relative}` : relative;
      const field: ConfigurationField = { description: property.documentation };
      if (property.defaultValue != null) {
        // Fusion strings are Java expressions. JSON literals are safe to display; never evaluate Java code.
        if (typeof property.defaultValue !== 'string') {
          field.default = property.defaultValue;
        } else {
          try { field.default = JSON.parse(property.defaultValue); } catch { /* not a JSON literal */ }
        }
      }
      fields[path] = field;
      const collection = path.replace(/(?:\.\*|\[\])$/, '');
      if (collection !== path && !Object.hasOwn(fields, collection)) {
        fields[collection] = { description: field.description?.replace(/ \(Value\)$/, '') };
      }
      if (property.ref && Object.hasOwn(classes, property.ref)) { visit(property.ref, path, seen); }
    }
  }
  for (const [type, prefix] of roots) {
    if (!Object.hasOwn(classes, type)) { throw new Error(`Missing Fusion configuration root: ${type}`); }
    visit(type, prefix, new Set());
  }
  return Object.fromEntries(Object.entries(fields).sort(([a], [b]) => a.localeCompare(b, 'en')));
}

export function configurationFieldDefines() {
  const classes: Record<string, FusionProperty[]> = Object.create(null);
  const metadata = 'target/classes/META-INF/fusion/configuration/documentation.json';
  // Web currently contributes CLI flags only, not fields in the Bestie/YCA configuration file.
  for (const module of ['../../../', '../../../../../core/', '../../../../../tui/']) {
    const url = new URL(`${module}${metadata}`, import.meta.url);
    try {
      Object.assign(classes, JSON.parse(readFileSync(url, 'utf8')).classes);
    } catch (error) {
      throw new Error(`Cannot load Fusion metadata at ${url.pathname}; compile Bestie and its reactor dependencies first.`, { cause: error });
    }
  }
  const bestie = 'io.yupiik.ia.agent.bestie.configuration.';
  return { BESTIE_CONFIGURATION_FIELDS: JSON.stringify(projectConfigurationFields(classes, [
    [`${bestie}BestieConfiguration`, 'bestie'],
    [`${bestie}BestieConfigurationDeclarations`, 'bestie'],
    ['io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration', ''],
    ['io.yupiik.ia.agent.tui.TuiConfiguration', 'tui'],
  ])) };
}

export function pluginConfigurationFields(): RsbuildPlugin {
  return {
    name: 'bestie-configuration-fields',
    setup(api) {
      api.modifyRsbuildConfig((config, { mergeRsbuildConfig }) => mergeRsbuildConfig(config, {
        source: { define: configurationFieldDefines() },
      }));
    },
  };
}
