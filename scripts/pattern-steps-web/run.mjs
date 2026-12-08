// Time and memory per counted step of the pattern rule's counted matcher
// (#272) in WebAssembly, under the JavaScript engine that runs this script:
// the cases of crates/openui-lang/examples/pattern_steps/, built from this
// folder's package as a plain module with no bindings. Not a test: it prints
// a table.
//
//   cargo build --release --manifest-path scripts/pattern-steps-web/Cargo.toml --target wasm32-unknown-unknown
//   bun --no-install scripts/pattern-steps-web/run.mjs scripts/pattern-steps-web/target/wasm32-unknown-unknown/release/pattern_steps_web.wasm
//   node scripts/pattern-steps-web/run.mjs scripts/pattern-steps-web/target/wasm32-unknown-unknown/release/pattern_steps_web.wasm
//
// Each case is sized in one instance, then loaded into a fresh one and timed
// as a whole `test_pattern` call with the budget at the target. A fresh
// instance's linear memory grows to the most the call needed and never
// shrinks, so its growth across the runs is the call's peak, in 64 KiB pages.
import { readFileSync } from 'node:fs';

const [path] = process.argv.slice(2);
if (!path) throw new Error('usage: run.mjs <pattern_steps_web.wasm>');
const module = await WebAssembly.compile(readFileSync(path));
const instance = async () => (await WebAssembly.instantiate(module, {})).exports;
const RUNS = 7;
const outcomes = ['NoMatch', 'Matches', 'OverBudget', 'InvalidPattern'];
const engine = typeof Bun !== 'undefined'
  ? `Bun ${Bun.version} (JavaScriptCore)`
  : `Node ${process.versions.node} (V8 ${process.versions.v8})`;

const first = await instance();
const label = (i) => new TextDecoder().decode(new Uint8Array(first.memory.buffer, first.label_ptr(i), first.label_len(i)));
for (const target of [1_000_000, 10_000_000]) {
  console.log(`\n${engine}, budget ${target} steps, size limit 65536 bytes, no push cap:\n`);
  console.log('| Case | Units | Outcome | Steps | Best | Median | ns per step (best / median) | Most entries | Memory growth |');
  console.log('|---|---:|---|---:|---:|---:|---:|---:|---:|');
  for (let i = 0; i < first.case_count(); i++) {
    const n = (await instance()).size(i, target);
    const wasm = await instance();
    const units = wasm.load(i, n);
    const before = wasm.memory.buffer.byteLength;
    const times = [];
    let outcome;
    for (let r = 0; r < RUNS; r++) {
      const start = performance.now();
      outcome = wasm.run(target);
      times.push(performance.now() - start);
    }
    times.sort((a, b) => a - b);
    const steps = wasm.steps();
    const [best, median] = [times[0], times[RUNS >> 1]];
    const growth = (wasm.memory.buffer.byteLength - before) >> 10;
    console.log(`| ${label(i)} | ${units} | ${outcomes[outcome]} | ${steps} | ${best.toFixed(2)} ms | ${median.toFixed(2)} ms | ${(best * 1e6 / steps).toFixed(2)} / ${(median * 1e6 / steps).toFixed(2)} | ${wasm.pushes()} | ${growth} KiB |`);
  }
}
