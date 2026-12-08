// The counted matcher's differential golden (#272): `new RegExp(p).test(v)`
// and whether it throws, recorded from two JavaScript engines, for the
// patterns the linear engine can't run: lookaround, backreferences and
// multiline anchors. It adds to conformance/pattern-golden.tsv (#271), which
// reference/pattern-golden.mjs makes, and is read by the same test. Plain
// JavaScript with no imports beyond node:fs, so Bun (JavaScriptCore) and Node
// (V8) both run it as it is. scripts/regen-pattern-golden.sh runs it:
//
//   bun --no-install pattern-golden-counted.mjs record > bun.json
//   node pattern-golden-counted.mjs record > node.json
//   bun --no-install pattern-golden-counted.mjs merge bun.json node.json > ../conformance/pattern-golden-counted.tsv
//
// Rows: each construct #272 names (a capture forgotten at the start of each
// repetition, a reference to an unset group matching empty, lookbehind
// matched right to left, case-insensitive references, quantified lookahead),
// the recorded password pattern on longer values, and a generated corpus.
// Values stay short, so no backtracking engine runs long.
import { readFileSync } from 'node:fs';

const rows = [];
const add = (name, pattern, values) => {
  values.forEach((value, i) => rows.push([`${name}#${i}`, pattern, value]));
};

// The recorded model pattern that needs the counted matcher.
const password = '^(?=.*[A-Za-z])(?=.*\\d).+$';
add('F password long', password, ['a'.repeat(200) + '1', '1'.repeat(200), 'x'.repeat(199) + '\n1', '1' + '\u00e9'.repeat(50) + 'z', '\ud83d'.repeat(20) + 'a1', 'P@ssw0rd!', ' 1 a ', '\u2028a1']);

// A capture is forgotten at the start of each repetition.
add('F capture reset', '^(?:(a)|b\\1)+$', ['ab', 'aba', 'abab', 'b', 'abb', 'aab', 'ba']);
add('F capture reset after loop', '^(?:(a)|b)+\\1$', ['aba', 'ab', 'aa', 'abba', 'ba']);
add('F capture reset nested', '^((a)|b)*c\\2$', ['abca', 'bca', 'ac', 'aca', 'abc']);
add('F capture reset two groups', '^(?:(a)|(b))+\\1\\2$', ['abab', 'ab', 'aab', 'ba', 'bab']);
add('F capture reset word', '^(?:(\\w)\\1)+$', ['aabb', 'abab', 'aa', '']);
add('F capture reset optional group', '^(?:(a)?b)+\\1$', ['abb', 'abba', 'bab', 'abab']);

// A reference to a group that isn't set matches empty.
add('F unset reference', '(a)?b\\1', ['b', 'ab', 'aba', 'abb']);
add('F forward reference', '\\1(a)', ['a', '']);
add('F self reference', '^(a\\1)$', ['a', 'aa']);
add('F unset in alternative', '(?:(a)|b)\\1c', ['bc', 'aac', 'ac']);
add('F unset named', '(?:(?<n>x)|y)\\k<n>z', ['yz', 'xxz', 'xz']);
add('F named forward', '\\k<n>(?<n>a)', ['a', '']);

// Lookbehind is matched right to left.
add('F lookbehind reference order', '(?<=\\1(a))b', ['ab', 'aab', 'b']);
add('F lookbehind capture order', '(?<=(a)\\1)b', ['ab', 'aab']);
add('F lookbehind greedy from the right', '(?<=^(\\d+)(\\d+))x\\1$', ['1053x1', '1053x105', '12x1']);
add('F lookbehind halves', '(?<=\\ud83d)\\ude00', ['\ud83d\ude00', '\ude00']);
add('F lookbehind negative', '(?<!a)b', ['ab', 'cb', 'b']);
add('F lookbehind variable', '(?<=a\\d*)x', ['a123x', 'x', '1x']);
add('F lookbehind alternatives', '(?<=ab|^)c', ['abc', 'c', 'bc']);
add('F lookbehind nested lookahead', '(?<=(?=a)ab)c', ['abc', 'bbc']);
add('F lookahead in lookbehind', '(?<=a(?=b))b', ['ab', 'ac']);
add('F lookbehind quantified inside', '(?<=(?:ab)+)c', ['ababc', 'abc', 'bc']);
add('F lookbehind capture reference', '(?<=(a))\\1', ['aa', 'ab']);

// Case-insensitive references.
add('F fold backreference', '(?i:(\u00e9)\\1)', ['\u00e9\u00c9', '\u00e9e']);
add('F fold backreference long s', '(?i:(\u017f)\\1)', ['\u017fS', '\u017f\u017f', '\u017fs']);
add('F fold backreference kelvin', '(?i:(k)\\1)', ['kK', 'k\u212a']);
add('F fold reference only', '(a)(?i:\\1)', ['aA', 'ab']);
add('F fold capture only', '(?i:(a))\\1', ['aA', 'Aa', 'AA']);
add('F fold backreference astral', '(?i:(\ud801\udc00)\\1)', ['\ud801\udc00\ud801\udc28', '\ud801\udc00\ud801\udc00']);

// Quantified lookahead (Annex B), and what a lookahead captures.
add('F quantified lookahead star', '(?=a)*b', ['b', 'ab']);
add('F quantified lookahead plus', '^(?:(?=a)a)+$', ['aaa', 'aab']);
add('F quantified negative lookahead', '(?!a)+b', ['ab', 'b', 'a']);
add('F quantified lookahead capture', '^(?=(a))?a\\1$', ['a', 'aa']);
add('F quantified lookahead capture once', '^(?=(a)){1}a\\1$', ['a', 'aa']);
add('F quantified lookahead lazy', '^(?=(a))??a\\1$', ['a', 'aa']);
add('F quantified lookahead twice', '^(?=(a)){2}a\\1$', ['aa', 'a']);
add('F lookahead capture lazy', '^(?=(a+?))\\1b', ['aab', 'ab']);
add('F lookahead capture greedy', '^(?=(a+))\\1b', ['aab', 'ab']);
add('F negative lookahead capture', '(?!(a))\\1b', ['b', 'ab']);
add('F lookahead atomic', '^(?=(a+))a*b\\1', ['aaab', 'aaaba', 'aaabaaa']);

// Multiline anchors and named references.
add('F multiline caret', '(?m:^b)', ['a\nb', 'ab', 'a\rb', 'a\u2028b', 'a\u0085b']);
add('F multiline dollar', '(?m:a$)', ['a\nb', 'ab', 'a\r', 'a\u2029b']);
add('F multiline off', '(?m:(?-m:^b))', ['a\nb', 'b']);
add('F duplicate name reference', '(?:(?<a>x)|(?<a>y))\\k<a>', ['xx', 'yy', 'xy']);

// Repetition, the empty check and backtracking through references.
add('F addendum quadratic', '^(?:a(?=[a-z]*$))*$', ['', 'aaaa', 'aaa1']);
add('F word boundary lookahead', '\\b(?=\\w)', ['a', ' ', '']);
add('F empty check', '^(?:a|(?=b))*b$', ['aab', 'b']);
add('F empty check reference', '^(a*)*\\1$', ['aa', '', 'a']);
add('F reference in repeat', '^(?:(a)\\1)*$', ['aaaa', 'aaa', '']);
add('F backtracking into reference', '^(a+)\\1$', ['aaaa', 'aaa']);
add('F lazy reference', '^(a+?)\\1+$', ['aaaa', 'aaaaa']);
add('F freezing reference', '^(a+)+\\1?$', ['aaaa!', 'aaaa']);
add('F dot all reference', '(?s:(.))\\1', ['\n\n', '\na']);
add('F class reference', '([\\s\\S])\\1', ['\ud83d\ude00\ud83d', 'xx', 'xy']);
add('F reference half pair', '(\\ud83d)\\1', ['\ud83d\ud83d', '\ud83d\ude00']);
add('F many groups', '^(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)\\10$', ['abcdefghijj', 'abcdefghija0']);
add('F reference beyond nine', '(a)(b)(c)(d)(e)(f)(g)(h)(i)\\10', ['abcdefghi\u0008', 'abcdefghia0']);

// A generated corpus: random patterns mixing the linear golden's atoms with
// lookaround, captures and references, over random short values.
let seed = 0x2720_0272;
const random = () => {
  seed = (seed + 0x6d2b79f5) | 0;
  let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
  t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
};
const pick = (list) => list[Math.floor(random() * list.length)];
const atoms = ['a', 'b', 'A', '\u00e9', '\u00c9', '\ud83d\ude00', '\ud83d', '\ude00', '.', '\\d', '\\D', '\\w', '\\W', '\\s', '\\S',
  '[a-c]', '[^a]', '[\ud83d\ude00]', '[\\uD800-\\uDFFF]', '[^\\n]', '\\n', '\\0', '\\x41', '\\b', '\\B', '^', '$', '(?i:a)',
  '(?i:\u00e9)', '(?s:.)', '(?i:[^a])', '{', '}', ']', '\\k', '\\8', '(?:a|b)', ' ', '-', '\u017f', '(?i:s)'];
const counted = ['(?=a)', '(?!a)', '(?<=a)', '(?<!b)', '(?=.)', '(?<=\\d)', '\\1', '\\2', '(a)', '(b)?', '(a|b)', '(?<n>a)',
  '\\k<n>', '(?=(a))', '(?<=(b))', '(?i:\\1)', '(?m:^)', '(?m:$)', '(\\w)\\1', '(?<=\\ud83d)', '(?=\\ude00)'];
const quantifiers = ['', '', '', '', '*', '+', '?', '{2}', '{0,1}', '{1,}', '*?', '{', '{2,1}', '+?'];
const term = () => (random() < 0.5 ? pick(counted) : pick(atoms)) + pick(quantifiers);
const sequence = () => Array.from({ length: 1 + Math.floor(random() * 3) }, term).join('');
const generated = () => {
  const shape = random();
  if (shape < 0.4) return sequence();
  if (shape < 0.6) return `${sequence()}|${sequence()}`;
  const open = pick(['(', '(?:', '(?=', '(?!', '(?<=', '(?<!']);
  return `${sequence()}${open}${sequence()})${pick(quantifiers)}${sequence()}`;
};
const valueUnits = ['a', 'A', 'b', 'B', '0', '1', '_', ' ', '\n', '\r', '\u2028', '\u0085', '\ufeff', '\ud83d\ude00', '\ud83d', '\ude00',
  '\u00e9', '\u00c9', '\u017f', '\u212a', 'k', 's', 'S', '\u0000', '-', '{', '}', '\\', 'x'];
const value = () => Array.from({ length: Math.floor(random() * 7) }, () => pick(valueUnits)).join('');
for (let i = 0; i < 640; i++) {
  add(`H${i}`, generated(), Array.from({ length: 5 }, value));
}

// A name borne by groups in different alternatives (ES2025): a reference
// reads the one that matched (review of #478).
add('D last of a name in a loop', '^(?:(?:(?<a>x)|(?<a>y))\\k<a>)+$', ['xxyy', 'xxyx', 'yyxx', '']);
add('D name after a loop', '^(?:(?<a>x)|(?<a>y))+\\k<a>$', ['xyy', 'xyx', 'yxx', 'x']);
add('D optional bearer', '^(?:(?<a>x)|y(?<a>z)?)\\k<a>$', ['y', 'yzz', 'xx', 'yz']);
add('D many bearers', `^(?:${['p', 'q', 'r', 's', 't', 'u', 'v', 'w'].map((c) => `(?<a>${c})`).join('|')})\\k<a>$`, ['pp', 'ww', 'pw', 'tt']);
add('D lazy bearers', '(?:(?<a>)|(?<a>)|(?<a>))??(?:\\k<a>x)*$', ['xxx', '']);
add('D fold bearer', '(?:(?<a>\u00e9)|(?<a>k))(?i:\\k<a>)', ['\u00e9\u00c9', 'kK', 'k\u212a']);
add('D bearer in lookbehind', '(?<=(?:(?<a>x)|(?<a>y))\\k<a>)z', ['xxz', 'yyz', 'xyz']);
add('D reference before bearers', '\\k<a>(?:(?<a>x)|(?<a>y))', ['x', 'y']);
const bearers = ['(?<d>a)', '(?<d>b)?', '(?<d>a|b)', '(?<d>\\w)'];
const dTerm = () => (random() < 0.4 ? '\\k<d>' : pick(atoms)) + pick(quantifiers);
const dSequence = () => Array.from({ length: 1 + Math.floor(random() * 3) }, dTerm).join('');
for (let i = 0; i < 160; i++) {
  const alternatives = Array.from({ length: 2 + Math.floor(random() * 3) }, () => pick(bearers) + dSequence());
  add(`D${i}`, `${dSequence()}(?:${alternatives.join('|')})${pick(quantifiers)}${dSequence()}`, Array.from({ length: 5 }, value));
}

const outcome = (pattern, value) => {
  let re;
  try {
    re = new RegExp(pattern);
  } catch {
    return 'throw';
  }
  return re.test(value) ? 'true' : 'false';
};

// JSON string literals with every non-ASCII unit escaped, lone surrogates
// included, so the file is ASCII and any reader can take its units back.
const literal = (s) => JSON.stringify(s).replace(/[\u007f-\uffff]/g, (c) => `\\u${c.charCodeAt(0).toString(16).padStart(4, '0')}`);

const engine = () => (typeof Bun !== 'undefined'
  ? `Bun ${Bun.version} (JavaScriptCore)`
  : `Node ${process.versions.node} (V8 ${process.versions.v8})`);

const [mode, first, second] = process.argv.slice(2);
if (mode === 'record') {
  process.stdout.write(`${JSON.stringify({ engine: engine(), results: rows.map(([, p, v]) => outcome(p, v)) })}\n`);
} else if (mode === 'merge') {
  const jsc = JSON.parse(readFileSync(first, 'utf8'));
  const v8 = JSON.parse(readFileSync(second, 'utf8'));
  if (jsc.results.length !== rows.length || v8.results.length !== rows.length) throw new Error('row counts differ');
  const differ = rows.filter((_, i) => jsc.results[i] !== v8.results[i]).map(([name]) => name);
  const out = [
    '# The counted matcher\'s differential golden (#272): new RegExp(pattern).test(value). Regenerate with scripts/regen-pattern-golden.sh.',
    `# jsc: ${jsc.engine}`,
    `# v8: ${v8.engine}`,
    `# rows: ${rows.length}; the engines differ on ${differ.length}: ${differ.join(', ')}`,
    '# name\tjsc\tv8\tpattern\tvalue',
    ...rows.map(([name, p, v], i) => [name, jsc.results[i], v8.results[i], literal(p), literal(v)].join('\t')),
  ];
  process.stdout.write(`${out.join('\n')}\n`);
} else {
  throw new Error('usage: pattern-golden-counted.mjs record | merge <jsc.json> <v8.json>');
}
