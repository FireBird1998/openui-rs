import { expect, test } from 'bun:test';
import { readFileSync } from 'node:fs';
import { wasm } from './support';

const corpus = new URL('../../../conformance/', import.meta.url);
const read = (file: string) => readFileSync(new URL(file, corpus), 'utf8');

for (const name of [
  'hand/280-component-id-from-expression',
  'hand/281-component-id-from-query-result',
]) {
  test(`WebAssembly runtime JSON matches ${name}`, () => {
    const manifest = JSON.parse(read('manifest.json'));
    const fixture = manifest.cases.find((entry: {name: string}) => entry.name === name);
    const golden = JSON.parse(read(`golden/runtime/${name}.oneshot.json`));
    using library = new wasm.ComponentLibrary(read('schemas/hand.json'));
    using program = wasm.parseProgram(read(fixture.file), library);
    for (const scenario of ['defaults', 'persisted']) {
      using session = new wasm.RuntimeSession(library);
      session.setProgram(program);
      session.initialize(scenario === 'persisted' ? JSON.stringify(golden.saved) : undefined);
      if (fixture.referenceValues) {
        session.attachToolProvider();
        using initial = session.evaluate();
        expect(initial.sizeLimited).toBe(false);
        using update = session.takeQueryUpdate();
        let delivered = 0;
        for (let index = 0n; index < update.callCount; index++) {
          using call = update.callAt(index);
          if (call.toolName === 'supplied') {
            session.completeToolCall(call, JSON.stringify({value: fixture.referenceValues.r}));
            delivered++;
          }
        }
        expect(delivered).toBe(1);
      }
      using result = session.evaluate();
      expect(result.sizeLimited).toBe(false);
      expect(result.depthLimited).toBe(false);
      expect({ ...JSON.parse(result.json), snapshot: JSON.parse(session.snapshot()) })
        .toEqual(golden[scenario]);
    }
  });
}
