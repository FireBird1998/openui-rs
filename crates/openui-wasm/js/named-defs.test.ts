import { expect, test } from 'bun:test';
import { readFileSync } from 'node:fs';
import manifest from '../../../conformance/manifest.json';
import { wasm } from './support';

const read = (file: string) =>
  readFileSync(new URL(`../../../conformance/${file}`, import.meta.url), 'utf8');

const cases = manifest.cases.filter(c => c.schema === 'named-defs');
test('all named data definition cases are included', () => expect(cases).toHaveLength(10));

for (const { name, file } of cases) {
  test(`${name} matches the reference through the wasm package`, () => {
    const program = read(file);
    const expected = read(`golden/${name}.oneshot.json`);
    using library = new wasm.ComponentLibrary(read(manifest.schemas['named-defs']));
    expect(wasm.parse(program, library)).toBe(expected);
    using stream = new wasm.StreamSession(library);
    for (const char of program) stream.push(char);
    expect(stream.finish()).toBe(expected);
  });
}
