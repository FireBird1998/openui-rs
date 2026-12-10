// Upstream's interaction fixtures replayed through the WebAssembly package,
// driven as upstream's own replay drives its renderer runtime
// (packages/lang-core/src/runtime/renderer/__tests__/conformance.interactions.test.ts):
// a tool map handed to setToolProvider, setResponse for every draw, the same
// walk of the drawn tree, the same handlers and the same difference lines.
// Each fixture is held to its state in conformance/interaction-states.json,
// the record crates/openui-session/tests/interactions.rs holds the Rust
// session to.
// Run after scripts/wasm.sh: bun --no-install test crates/openui-wasm/js/interactions.test.ts
import { expect, test } from 'bun:test';
import { readFileSync } from 'node:fs';
import { isDeepStrictEqual } from 'node:util';
import { nextToolTurn } from '../../../reference/tool-provider-scenarios';
import { wasm } from './support';

type Dict = Record<string, any>;
const conformance = (path: string) => new URL(`../../../conformance/${path}`, import.meta.url);
const bytes = (path: string) => readFileSync(conformance(path));
const text = (path: string) => readFileSync(conformance(path), 'utf8');
const manifest = JSON.parse(text('imported/interactions.json'));
const states: Dict = JSON.parse(text('interaction-states.json')).fixtures;

const json = (v: unknown) => (v === undefined ? null : JSON.parse(JSON.stringify(v)));
const same = (a: unknown, b: unknown) => isDeepStrictEqual(json(a), json(b));
const str = JSON.stringify;

type Handlers = { clicks: Map<string, (text: string) => void>; inputs: Map<string, (text: string) => void> };

/** Walk the drawn tree: Form renders its children under its name, Input and
 * Button register handlers by statement id, any other component renders all its props. */
function handlersOf(s: any, evaluation: any, root: unknown, events: string[]): Handlers {
  const handlers: Handlers = { clicks: new Map(), inputs: new Map() };
  const visit = (value: unknown, path: string[], formName: string | undefined): void => {
    if (Array.isArray(value)) {
      value.forEach((item, index) => visit(item, [...path, String(index)], formName));
      return;
    }
    if (!value || typeof value !== 'object' || (value as Dict).type !== 'element') return;
    const node = value as Dict;
    const p = node.props;
    const id = node.statementId;
    switch (node.typeName) {
      case 'Form':
        visit(p.children, [...path, 'props', 'children'], p.name);
        return;
      case 'Input': {
        // A bound $variable takes the plain value, a form field its componentType.
        const marker = p.value && typeof p.value === 'object' && p.value.__reactive === 'assign' ? p.value : undefined;
        handlers.inputs.set(id, (typed) => {
          if (marker) s.writeBinding(str(marker), str(typed));
          else s.setField(formName, 'input', p.name, str(typed), true);
        });
        return;
      }
      case 'Button':
        handlers.clicks.set(id, () => {
          const at = p.action == null ? undefined : s.actionAt(evaluation, [...path, 'props', 'action']);
          try {
            const out = s.run(at, p.label, formName);
            try {
              expect(out.continuation).toBeUndefined();
              events.push(...out.events);
            } finally { out.free(); }
          } finally { at?.free(); }
        });
        return;
      default:
        for (const [key, v] of Object.entries(p)) visit(v, [...path, 'props', key], formName);
    }
  };
  visit(root, [], undefined);
  return handlers;
}

async function replay(program: string, spec: string, { interactions: steps, expected }: { interactions: Dict[]; expected: Dict }) {
  const events: string[] = [];
  const toolCalls: Dict[] = [];
  const tools: Record<string, (args: Dict) => Promise<unknown>> = {};
  const setTool = (name: string, result: unknown) => {
    tools[name] = async (args) => (toolCalls.push({ tool: name, args: json(args) }), json(result));
  };
  // Tool steps before the first user step apply before the program mounts.
  let i = 0;
  for (; i < steps.length && 'tool' in steps[i]; i++) setTool(steps[i].tool, steps[i].result);

  const library = new wasm.ComponentLibrary(str(JSON.parse(spec).library.schema));
  const s = new wasm.RuntimeSession(library, spec);
  let drawn: any;
  const draw = () => {
    const next = s.setResponse(program, false).evaluation;
    drawn?.free();
    drawn = next;
  };
  // As upstream's settle: a few turns, each followed by a redraw.
  const settle = async () => {
    for (let k = 0; k < 5; k++) {
      await nextToolTurn();
      draw();
    }
  };
  const diffs: string[] = [];
  try {
    s.setToolProvider(tools, { onAction: (output: any) => { events.push(...output.events); } });
    draw();
    await settle();
    for (; i < steps.length; i++) {
      const step = steps[i];
      if ('tool' in step) {
        setTool(step.tool, step.result);
        continue;
      }
      using evaluation = drawn.evaluation;
      const { clicks, inputs } = handlersOf(s, evaluation, JSON.parse(drawn.json).root, events);
      const [id, typed] = 'type' in step ? step.type : [step.click, ''];
      const handler = 'type' in step ? inputs.get(id) : clicks.get(id);
      if (!handler) {
        diffs.push(`step ${i}: nothing rendered for ${id}`);
        break;
      }
      handler(typed);
      await settle();
    }

    // Each expected event is compared on the keys it lists; null means absent or null.
    const want: Dict[] = expected.events ?? [];
    const got = events.map((e) => JSON.parse(e));
    const eventsOk = want.length === got.length
      && want.every((w, k) => Object.entries(w).every(([key, v]) => same(v, got[k][key])));
    if (!eventsOk) diffs.push(`events: expected ${str(want)}, got [${events.join(',')}]`);
    for (const [key, v] of Object.entries(expected.state ?? {})) {
      const raw: string | undefined = s.get(key);
      const value = raw === undefined ? undefined : JSON.parse(raw);
      if (!same(v, value)) diffs.push(`state ${key}: expected ${str(v)}, got ${raw ?? 'undefined'}`);
    }
    // Consecutive identical calls count once.
    const calls = toolCalls.filter((c, k) => k === 0 || !same(c, toolCalls[k - 1]));
    if (expected.toolCalls && !same(expected.toolCalls, calls))
      diffs.push(`toolCalls: expected ${str(expected.toolCalls)}, got ${str(calls)}`);
  } finally {
    drawn?.free();
    s.free();
    library.free();
  }
  return diffs;
}

/** The git blob id of a file: proves it is upstream's bytes. */
function blobId(data: Uint8Array) {
  const hasher = new Bun.CryptoHasher('sha1');
  hasher.update(`blob ${data.length}\0`);
  hasher.update(data);
  return hasher.digest('hex');
}

test('all twelve upstream fixtures are imported byte for byte, each with a recorded state', () => {
  const cases: Dict[] = manifest.cases;
  expect(cases.length).toBe(12);
  expect(manifest.commit).toMatch(/^[0-9a-f]{40}$/);
  for (const c of cases) {
    expect(blobId(bytes(c.interactions))).toBe(c.blob);
    expect(c.origin).toBe(`spec/fixtures/1.0/${c.name.slice('spec/'.length)}/interactions.json`);
  }
  // No fixture is silently skipped, and no record outlives its fixture.
  expect(Object.keys(states).sort()).toEqual(cases.map((c) => c.name).sort());
});

for (const c of manifest.cases as Dict[]) {
  test(`${c.name}#interactions`, async () => {
    const diffs = await replay(text(c.program), text(c.library), JSON.parse(text(c.interactions)));
    const recorded = states[c.name];
    expect(recorded, `${c.name}: no recorded state`).toBeDefined();
    if (recorded.state === 'passing') {
      expect(diffs).toEqual([]);
    } else {
      expect(['decision', 'host-surface']).toContain(recorded.state);
      // A decision writes out both sides; a wait names the missing callback.
      if (recorded.state === 'decision') {
        expect(recorded.upstream).toBeTruthy();
        expect(recorded.core).toBeTruthy();
      } else {
        expect(recorded.callback).toBeTruthy();
      }
      // A fixture recorded as not passing that now passes, or differs
      // otherwise, fails here until its record is updated.
      expect(diffs.length, `${c.name}: recorded as ${recorded.state}, now passes`).toBeGreaterThan(0);
      expect(diffs).toEqual(recorded.differences);
    }
  });
}
