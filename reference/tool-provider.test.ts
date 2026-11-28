import {expect, spyOn, test} from 'bun:test';
import {runInNewContext} from 'node:vm';
import {referenceHost} from './tool-provider';
import {nextToolTurn, nonJsonTranscript} from './tool-provider-scenarios';

test('tool results match the upstream non-JSON observations', async () => {
  const expected = await Bun.file(new URL('../conformance/golden/tool-provider-non-json.jsonl', import.meta.url)).text();
  expect(await nonJsonTranscript(referenceHost)).toBe(expected);
});

test('after disposal a query still assimilates a thenable and reads its rejection reason', async () => {
  const result = Promise.withResolvers();
  const host = referenceHost();
  const logged = spyOn(console, 'error').mockImplementation(() => {});
  const touches = [];
  const reason = Object.defineProperty(new Error(), 'message', {get() { touches.push('message'); return 'late'; }});
  try {
    host.provider({read: () => result.promise});
    expect(host.draw(false).snapshot.__openui_loading).toEqual(['q']);
    host.dispose();
    result.resolve({get then() {
      touches.push('read then');
      return (_resolve, reject) => { touches.push('call then'); reject(reason); };
    }});
    await nextToolTurn();
    expect(touches).toEqual(['read then', 'call then', 'message']);
    expect(host.snapshot().__openui_errors[0]?.message).toBe('Query "read" failed: late');
  } finally {
    logged.mockRestore();
    host.dispose();
  }
});

test('upstream draws an overflowing MCP number as infinity', async () => {
  const host = referenceHost('q=Query("read",{})\nroot=Box("Max: "+q)');
  try {
    host.provider({callTool: () => JSON.parse('{"structuredContent":1e400}')});
    host.draw(false);
    await nextToolTurn();
    expect(host.snapshot().q).toBe(Infinity);
    expect(host.draw(false).tree.root?.props.value).toBe('Max: Infinity');
  } finally { host.dispose(); }
});

test('query snapshots publish built-ins by identity across prototype changes and realms', async () => {
  const replaced = {};
  const values = [
    new Date(123), new Map(), new Uint8Array(0),
    Object.setPrototypeOf(new Date(123), replaced),
    Object.setPrototypeOf(new Number(5), replaced),
    Object.assign(Object.setPrototypeOf(new Number(5), null), {valueOf: () => NaN}),
    Object.setPrototypeOf(new Number(5), {valueOf: () => 7}),
    Object.setPrototypeOf(new Map([['k', 7]]), replaced),
    Object.setPrototypeOf(new Map(), null),
    Object.setPrototypeOf(new Set([7]), replaced),
    Object.setPrototypeOf(new WeakMap([[{}, 7]]), replaced),
    Object.setPrototypeOf(new WeakSet([{}]), replaced),
    Object.setPrototypeOf(new Date(123), null),
    Object.setPrototypeOf(new Uint8Array([7]), Object.create(Object.create(null))),
    Object.assign(Object.setPrototypeOf(new Number(5), Object.create(Object.create(null))), {valueOf: () => NaN}),
    Object.setPrototypeOf(new Uint8Array(0), null),
    Object.setPrototypeOf(new Uint8Array(0), replaced),
    ...runInNewContext("[new Map([['k', 7]]), new Uint8Array(0), new Uint8Array([3])]"),
  ];
  for (const value of values) {
    for (const provider of [{read: () => value}, {callTool: () => ({structuredContent: value})}]) {
      const host = referenceHost();
      try {
        host.provider(provider);
        host.draw(false);
        await nextToolTurn();
        const snapshot = host.snapshot();
        expect(snapshot.__openui_loading).toEqual([]);
        expect(snapshot.__openui_errors).toEqual([]);
        expect(snapshot.q).toBe(value);
      } finally { host.dispose(); }
    }
  }
});
