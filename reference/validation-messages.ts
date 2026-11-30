// Upstream's rule messages for bounds whose number text JavaScript and Swift
// spell differently (#281): exponents, integers from 1e15 to 1e21, and the
// non-finite words. Each case gives the bound as its float64 bits, so NaN and
// the infinities survive JSON. OpenUINative's NumberTextTests reads the file.
import { writeFileSync } from "fs";
import { builtInValidators } from "./lang-core/src/utils/validation";

const bounds = [
  1e-7, 1e-6, 1.5e-7, 0.000001234, 1e-5, 0.1, 0.3 + 0.0000000000000001, 1, -1, 0, -0,
  1e15, 1e15 - 1, 1e15 + 1, 2 ** 53, 2 ** 53 + 2, 1e16, -1e16, 123456789012345680, 1e20, 1e21, 1e22, -1e21,
  1.7976931348623157e308, 5e-324, -5e-324, 2.5e-308, NaN, Infinity, -Infinity,
];

function bits(n: number): string {
  const view = new DataView(new ArrayBuffer(8));
  view.setFloat64(0, n);
  return view.getBigUint64(0).toString(16).padStart(16, "0");
}

// A value that breaks each rule whatever the bound (NaN breaks every bound).
const breaking: Record<string, number | string> = {
  min: -Number.MAX_VALUE,
  max: Number.MAX_VALUE,
  minLength: "",
  maxLength: "x".repeat(400),
};

const cases = [];
for (const rule of ["min", "max", "minLength", "maxLength"]) {
  for (const bound of bounds) {
    let value = breaking[rule];
    // An empty string is empty, which every rule skips: use one letter, which
    // still breaks minLength for every bound above 1.
    if (rule === "minLength") value = "x";
    const message = builtInValidators[rule](value, bound) ?? null;
    cases.push({ rule, bound: bits(bound), text: String(bound), value, message });
  }
}
writeFileSync("../conformance/golden/validation-messages.json", JSON.stringify(cases, null, 1) + "\n");
