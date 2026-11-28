import init, { ComponentLibrary, RuntimeSession, parseProgram } from '../../../target/wasm-pkg/web/openui_wasm.js';

// Wrap the host's posting methods only to count calls. Keep native delivery,
// and use the original timer for both the probe and its watchdog.
export async function checkScheduling() {
  const scheduleTimer = globalThis.setTimeout.bind(globalThis);
  const sources = [
    [globalThis, 'setImmediate', 'setImmediate', 2],
    [typeof MessageChannel === 'function' ? MessagePort.prototype : undefined, 'postMessage', 'MessageChannel', 1],
    [globalThis, 'setTimeout', 'setTimeout', 1],
  ].filter(([owner, method]) => typeof owner?.[method] === 'function');
  const [, , source, hops] = sources[0];
  const posts = [];
  const restore = sources.map(([owner, method, name]) => {
    const native = owner[method];
    owner[method] = function (...args) {
      posts.push(name);
      return Reflect.apply(native, this, args);
    };
    return () => { owner[method] = native; };
  });
  let watchdog;
  try {
    using library = new ComponentLibrary('{"$defs":{}}');
    using program = parseProgram('$n=0\nq=Query("read",{n:$n})', library);
    using session = new RuntimeSession(library);
    const rounds = 12;
    const trace = [];
    const postedBeforeCall = [];
    const done = Promise.withResolvers();
    watchdog = scheduleTimer(() => done.reject(Error(`driver did not finish: ${JSON.stringify(trace)}`)), 5000);
    session.setToolProvider({read({n}) {
      postedBeforeCall.push(posts.length);
      trace.push(['call', n]);
      if (n === rounds - 1) done.resolve();
      else {
        scheduleTimer(() => trace.push(['timer', n]), 0);
        // Make the timer due even if the host clamps its delay to 4 ms.
        const due = performance.now() + 12;
        while (performance.now() < due) { /* keep this dispatch on the stack */ }
        session.set('$n', String(n + 1));
      }
      return n;
    }}, {onError: error => { done.reject(error); }});
    session.replaceProgram(program, undefined, undefined, false).free();
    await done.promise;

    const expected = [];
    for (let i = 0; i < rounds; i++) {
      expected.push(['call', i]);
      if (i < rounds - 1) expected.push(['timer', i]);
    }
    const expectedPosts = Array.from({length: rounds}, (_, i) => i * hops);
    if (JSON.stringify(postedBeforeCall) !== JSON.stringify(expectedPosts) ||
        posts.slice(0, expectedPosts.at(-1)).some(name => name !== source)) {
      throw Error(`expected ${source}: ${JSON.stringify({posts, postedBeforeCall})}`);
    }
    if (JSON.stringify(trace) !== JSON.stringify(expected)) {
      throw Error(`${source} did not interleave due timers: ${JSON.stringify(trace)}`);
    }
    return {source, rounds, interleavedTimers: rounds - 1};
  } finally {
    clearTimeout(watchdog);
    for (const undo of restore) undo();
  }
}

if (import.meta.main) {
  const bytes = await Deno.readFile(new URL('../../../target/wasm-pkg/web/openui_wasm_bg.wasm', import.meta.url));
  await init({module_or_path: bytes});
  console.log(JSON.stringify({host: Deno.version.deno, ...await checkScheduling()}));
  Deno.exit(0);
}
