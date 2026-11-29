import { expect, test } from 'bun:test';
import { readFileSync } from 'node:fs';
import { kind, wasm } from './support';

test('MCP extraction returns the reference values and tool-reported errors as JSON', () => {
  const limits = new wasm.ParseLimits();
  try {
    const golden = readFileSync(new URL('../../../conformance/golden/mcp-results.jsonl', import.meta.url), 'utf8');
    for (const line of golden.trimEnd().split('\n')) {
      const { name, input, outcome } = JSON.parse(line);
      if (name === 'raw lone surrogate in response text') {
        expect(input, name).toBe('{"content":[{"type":"text","text":"\ud800"}]}');
        expect(outcome, name).toEqual({ value: '\ud800' });
        expect(wasm.extractMcpToolResult(input, limits), name).toBe('{"value":"\ufffd"}');
      } else if ('thrown' in outcome) {
        const error = kind(() => wasm.extractMcpToolResult(input, limits), 'Evaluation');
        expect(error.message, name).toBe(outcome.reason);
      } else {
        expect(wasm.extractMcpToolResult(input, limits), name).toBe(JSON.stringify(outcome));
      }
    }
  } finally {
    limits.free();
  }
});

test('MCP extraction applies explicit limits and guards input conversion', () => {
  const limits = new wasm.ParseLimits();
  const response = '{"structuredContent":[]}';
  try {
    kind(() => wasm.extractMcpToolResult('{', limits), 'InvalidJson');
    limits.resultSize = 1n;
    kind(() => wasm.extractMcpToolResult(response, limits), 'LimitExceeded');
    limits.resultSize = undefined;
    limits.work = 1n;
    kind(() => wasm.extractMcpToolResult(response, limits), 'LimitExceeded');
    limits.work = undefined;
    limits.depth = 1n;
    kind(() => wasm.extractMcpToolResult(response, limits), 'LimitExceeded');
    kind(() => wasm.extractMcpToolResult({ toString() { throw new Error('coerced'); } }, limits), 'InvalidJson');
    kind(() => wasm.extractMcpToolResult(response, {}), 'InvalidHandle');
  } finally {
    limits.free();
  }
  kind(() => wasm.extractMcpToolResult(response, limits), 'Disposed');
});

test('raw MCP delivery preserves an overflowing number that helper JSON forwards as null', () => {
  const response = '{"structuredContent":1e400}';
  using limits = new wasm.ParseLimits();
  using library = new wasm.ComponentLibrary('{"$defs":{"Box":{"properties":{"value":{}}}}}');
  using program = wasm.parseProgram('q=Query("read",{})\nroot=Box("Max: "+q)', library);
  const extracted = wasm.extractMcpToolResult(response, limits);
  expect(extracted).toBe('{"value":null}');
  for (const [outcome, expected] of [
    [extracted, 'Max: '],
    [JSON.stringify({mcpResponseJson: response}), 'Max: Infinity'],
  ]) {
    using session = new wasm.RuntimeSession(library);
    session.attachToolProvider();
    session.replaceProgram(program, undefined, undefined, false).free();
    using effects = session.takeQueryUpdate();
    using call = effects.callAt(0n);
    session.completeToolCall(call, outcome);
    using draw = session.evaluate();
    expect(JSON.parse(draw.json).root.props.value).toBe(expected);
    expect(JSON.parse(draw.querySnapshotJson).__openui_errors).toEqual([]);
  }
});

test('MCP extraction can project deeply nested JSON under raised limits', () => {
  const limits = new wasm.ParseLimits();
  const levels = 12_000;
  const nested = '['.repeat(levels) + 'null' + ']'.repeat(levels);
  try {
    const response = '{"structuredContent":' + nested + '}';
    kind(() => wasm.extractMcpToolResult(response, limits), 'LimitExceeded');
    limits.depth = BigInt(levels + 1);
    const structured = wasm.extractMcpToolResult(response, limits);
    const textResponse = JSON.stringify({ content: [{ type: 'text', text: nested }] });
    expect(wasm.extractMcpToolResult(textResponse, limits)).toBe(structured);
    const coerced = '{"content":[{"type":"text","text":' + nested + '}]}';
    limits.depth = BigInt(levels + 3);
    expect(() => wasm.extractMcpToolResult(coerced, limits)).not.toThrow();
    kind(() => wasm.extractMcpToolResult('{"ignored":[' + nested + '!', limits), 'InvalidJson');
  } finally {
    limits.free();
  }
});

test('MCP extraction is a free function, as in the native binding, not a session static', () => {
  expect(typeof wasm.extractMcpToolResult).toBe('function');
  expect('extractMcpToolResult' in wasm.RuntimeSession).toBe(false);
});

test('the documented MCP helper signature matches the generated declaration', () => {
  const declarations = readFileSync(new URL('../../../target/wasm-pkg/node/openui_wasm.d.ts', import.meta.url), 'utf8');
  const api = readFileSync(new URL('../../../docs/wasm-runtime-binding-api.md', import.meta.url), 'utf8');
  const documented = api.match(/^extractMcpToolResult\(.*$/m)?.[0];
  expect(documented).toBeDefined();
  expect(declarations.match(/^export function (extractMcpToolResult\(.*);$/m)?.[1]).toBe(documented);
});
