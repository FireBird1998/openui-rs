// The pending lists in conformance/pending/, as the Rust tests read them
// (crates/openui-lang/tests/common/mod.rs and support/component_ids.rs). The
// Rust tests keep each list exact; these tests only skip what a list names.
import { readFileSync } from 'node:fs';

const conformance = new URL('../../../conformance/', import.meta.url);

/** The names a pending list holds: one per line, `#` starting a comment. */
export function pendingList(list: string): Set<string> {
  const text = readFileSync(new URL(`pending/${list}.txt`, conformance), 'utf8');
  return new Set(text.split('\n').map(line => line.trim()).filter(line => line && !line.startsWith('#')));
}

/**
 * `text` without its `"componentId":"…"` members and the comma before each,
 * at any escaping level and in pretty-printed JSON: lang-core 1.3 writes a
 * component id on every element. Evaluated output is pending in #490.
 */
export const withoutComponentIds = (text: string): string =>
  text.replace(/,[ \n\r\t]*(\\*)"componentId\1": ?\1"[^"\\]+\1"/g, '');

/**
 * conformance/golden/<file>, with its component ids taken out when
 * pending/component-id.txt names it; a listed file that holds none throws.
 */
export function golden(file: string): string {
  const text = readFileSync(new URL(`golden/${file}`, conformance), 'utf8');
  if (!pendingList('component-id').has(file)) return text;
  const stripped = withoutComponentIds(text);
  if (stripped === text) {
    throw new Error(`golden/${file} is on pending/component-id.txt but holds no component id: remove it`);
  }
  return stripped;
}
