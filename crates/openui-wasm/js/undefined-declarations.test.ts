import { expect, test } from 'bun:test';
import { wasm } from './support';

// #270: a session that replaces its program clears a state variable whose
// declaration became undefined, as upstream's store.initialize does, through
// both entry points the JavaScript driver has.
const SCHEMA = '{"$defs":{"Text":{"properties":{"value":{}}}}}';
const STEP1 = 'root = Text($pick)\n$items = ["a", "b"]\n$pick = $items';
const STEP2 = 'root = Text($pick)\n$items = ["a", "b"]\n$pick = $items[5]';
const KEPT = '{"$items":["a","b"],"$pick":["a","b"]}';
const CLEARED = '{"$items":["a","b"]}';

/** What a fresh session shown only the second program draws. */
function fresh(library: any) {
  using s = new wasm.RuntimeSession(library);
  using out = s.setResponse(STEP2, false).evaluation;
  expect(s.snapshot()).toBe(CLEARED);
  return out.json;
}

test('setResponse clears it, streaming then settled', () => {
  using library = new wasm.ComponentLibrary(SCHEMA);
  const expected = fresh(library);
  using s = new wasm.RuntimeSession(library);
  s.setResponse(STEP1, true).evaluation.free();
  expect(s.snapshot()).toBe(KEPT);
  using out = s.setResponse(STEP2, false).evaluation;
  expect(s.snapshot()).toBe(CLEARED);
  expect(out.json).toBe(expected);
  expect(s.isPristine('$pick')).toBe(true);
});

test('setResponse clears it, settled then settled', () => {
  using library = new wasm.ComponentLibrary(SCHEMA);
  const expected = fresh(library);
  using s = new wasm.RuntimeSession(library);
  s.setResponse(STEP1, false).evaluation.free();
  expect(s.snapshot()).toBe(KEPT);
  using out = s.setResponse(STEP2, false).evaluation;
  expect(s.snapshot()).toBe(CLEARED);
  expect(out.json).toBe(expected);
});

test('parseProgram plus replaceProgram clears it', () => {
  using library = new wasm.ComponentLibrary(SCHEMA);
  const expected = fresh(library);
  using s = new wasm.RuntimeSession(library);
  using first = wasm.parseProgram(STEP1, library);
  using before = s.replaceProgram(first, undefined, undefined, false);
  expect(before.snapshot).toBe(KEPT);
  using second = wasm.parseProgram(STEP2, library);
  using after = s.replaceProgram(second, undefined, undefined, false);
  expect(after.snapshot).toBe(CLEARED);
  expect(s.snapshot()).toBe(CLEARED);
  using evaluation = after.evaluation;
  expect(evaluation.json).toBe(expected);
});

test('a user-set or persisted value is kept', () => {
  using library = new wasm.ComponentLibrary(SCHEMA);
  using first = wasm.parseProgram(STEP1, library);
  using second = wasm.parseProgram(STEP2, library);
  {
    using s = new wasm.RuntimeSession(library);
    s.replaceProgram(first, undefined, undefined, false).free();
    s.set('$pick', '7');
    s.replaceProgram(second, undefined, undefined, false).free();
    expect(s.snapshot()).toBe('{"$items":["a","b"],"$pick":7}');
  }
  {
    using s = new wasm.RuntimeSession(library);
    s.replaceProgram(first, undefined, undefined, false).free();
    s.replaceProgram(second, '{"$pick":7}', undefined, false).free();
    expect(s.snapshot()).toBe('{"$items":["a","b"],"$pick":7}');
  }
});
