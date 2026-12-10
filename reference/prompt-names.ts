// lang-core keeps its prompt-name table (`promptNames` in signature.ts: every
// name tagSchemaId and tagPromptName give a schema) to itself since 1.3, which
// split 1.1's exported schemaIdTags into it and the narrower jsonSchemaNames.
// library-definition.ts reads the prompt names, so this exports the table as
// signature.ts loads; the vendored file itself stays untouched. Import this
// module before anything loads lang-core, and load lang-core with import(),
// since static imports are all loaded before any module runs.
import { plugin } from "bun";
import { readFileSync } from "fs";

const TABLE = "promptNames";

plugin({
  name: "expose-prompt-names",
  setup(build) {
    build.onLoad({ filter: /lang-core\/src\/signature\.ts$/ }, ({ path }) => {
      const source = readFileSync(path, "utf8");
      if (!new RegExp(`^const ${TABLE}\\b`, "m").test(source)) {
        throw new Error(
          `reference/prompt-names.ts: ${path} no longer declares lang-core's private prompt-name table ` +
            `\`const ${TABLE}\`; find what replaced it before reading prompt names`,
        );
      }
      return { contents: `${source}\nexport { ${TABLE} };\n`, loader: "ts" };
    });
  },
});
