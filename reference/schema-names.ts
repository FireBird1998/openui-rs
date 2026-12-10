// How import-corpus.ts names the schemas it imports.

/**
 * Names schemas from a base: a base's first schema takes the base, its later
 * ones the base and 2, 3 and so on. Each base counts only its own schemas, so
 * a new base that shares a prefix with an old one (a new test file
 * `library-defs.test.ts` beside `library.test.ts`) renames nothing. Two
 * schemas that would share a name are refused.
 */
export function schemaNamer(): (base: string) => string {
  const counts = new Map<string, number>();
  const taken = new Set<string>();
  return (base) => {
    const n = (counts.get(base) ?? 0) + 1;
    counts.set(base, n);
    const name = n === 1 ? base : `${base}-${n}`;
    if (taken.has(name)) throw new Error(`two schemas would be named ${name}`);
    taken.add(name);
    return name;
  };
}
