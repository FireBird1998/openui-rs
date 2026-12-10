// Preloaded by the react-ui and Intelligent UI importers for their
// component schemas only. Imports of third-party packages (React, icons,
// charts) and of style sheets are replaced with one inert stub, so nothing has
// to be installed. The package's own modules, zod and the react-lang shim load.
// Bun applies a runtime plugin's onResolve only to the entry file, so this
// rewrites import statements as each file loads instead.
import { plugin } from "bun";
import { readFileSync } from "fs";

const KEEP = (spec: string) =>
  spec.startsWith("zod") ||
  spec === "@openuidev/react-lang" ||
  (spec.startsWith(".") && !/\.s?css$/.test(spec));
const IMPORT =
  /^import\s+(type\s+)?([\s\S]*?)\s*from\s*["']([^"']+)["'];?|^import\s+["']([^"']+)["'];?/gm;
// Re-exports: `export { a, b as c } from "x"`, `export type { … } from "x"`,
// `export * from "x"` and `export * as ns from "x"`. react-ui 1.3 re-exports its
// theme from @openuidev/react-components this way.
const REEXPORT = /^export\s+(type\s+)?(\*(?:\s+as\s+\w+)?|\{[\s\S]*?\})\s*from\s*["']([^"']+)["'];?/gm;

/** The names a re-export clause exports, less type-only ones. */
function reexported(clause: string): string[] {
  const star = clause.match(/^\*\s+as\s+(\w+)$/);
  if (star) return [star[1]];
  if (clause.startsWith("*")) return [];
  const names: string[] = [];
  for (const part of clause.slice(1, -1).split(",")) {
    const p = part.trim();
    if (p && !p.startsWith("type ")) names.push(p.split(/\s+as\s+/).pop()!.trim());
  }
  return names;
}

/** The local names an import clause binds, less type-only ones. */
function bindings(clause: string): string[] {
  const names: string[] = [];
  const named = clause.match(/\{([\s\S]*)\}/);
  for (const part of named ? named[1].split(",") : []) {
    const p = part.trim();
    if (p && !p.startsWith("type ")) names.push(p.split(/\s+as\s+/).pop()!.trim());
  }
  const rest = clause.replace(/\{[\s\S]*\}/, "").replace(/,/g, " ").trim();
  const namespace = rest.match(/\*\s+as\s+(\w+)/);
  if (namespace) names.push(namespace[1]);
  else if (rest) names.push(...rest.split(/\s+/).filter(Boolean));
  return names;
}

plugin({
  name: "library-schemas-only",
  setup(build) {
    build.onLoad({ filter: /packages\/(?:react-ui|libraries\/intelligent-ui)\/src\/.*\.m?[jt]sx?$/ }, ({ path }) => {
      const stubbed: string[] = [];
      // A third-party re-export becomes an exported stub; `export *` from a
      // third-party package names nothing, so it goes.
      const exported: string[] = [];
      let exportsDefault = false;
      const contents = readFileSync(path, "utf8")
        .replace(IMPORT, (all, typeOnly, clause, spec, bare) => {
          if (bare) return KEEP(bare) ? all : "";
          if (KEEP(spec)) return all;
          if (!typeOnly) stubbed.push(...bindings(clause));
          return "";
        })
        .replace(REEXPORT, (all, typeOnly, clause, spec) => {
          if (KEEP(spec)) return all;
          if (!typeOnly) {
            for (const name of reexported(clause)) {
              if (name === "default") exportsDefault = true;
              else exported.push(name);
            }
          }
          return "";
        });
      const locals = [...new Set([...stubbed, ...exported])];
      let header = locals.length || exportsDefault ? `import { stub as __stub } from "react/stub.js";\n` : "";
      if (locals.length) header += `const ${locals.map((n) => `${n} = __stub`).join(", ")};\n`;
      if (exported.length) header += `export { ${exported.join(", ")} };\n`;
      if (exportsDefault) header += "export default __stub;\n";
      const loader = path.endsWith("x") ? "tsx" : path.endsWith("ts") ? "ts" : "js";
      return { contents: header + contents, loader };
    });
  },
});
