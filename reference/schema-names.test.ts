import { expect, test } from "bun:test";
import { schemaNamer } from "./schema-names";

const names = (bases: string[]) => {
  const name = schemaNamer();
  return bases.map((base) => name(base));
};

test("a base's schemas are numbered from its second", () => {
  expect(names(["test-library", "test-library", "test-library"])).toEqual([
    "test-library",
    "test-library-2",
    "test-library-3",
  ]);
});

test("a new base with a shared prefix keeps the existing names", () => {
  // Test files are imported in sorted order, so `library-defs.test.ts`
  // comes before `library.test.ts`.
  const before = names(["test-actions", "test-library", "test-library"]);
  const after = names(["test-actions", "test-library-defs", "test-library-defs", "test-library", "test-library"]);
  expect(before).toEqual(["test-actions", "test-library", "test-library-2"]);
  expect(after).toEqual(["test-actions", "test-library-defs", "test-library-defs-2", "test-library", "test-library-2"]);
});

test("two schemas that would share a name are refused", () => {
  const name = schemaNamer();
  name("test-library");
  name("test-library");
  expect(() => name("test-library-2")).toThrow("two schemas would be named test-library-2");
});
