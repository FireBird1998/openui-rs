// The pattern rule's differential golden (#271): `new RegExp(p).test(v)` and
// whether it throws, recorded from two JavaScript engines. Plain JavaScript
// with no imports beyond node:fs, so Bun (JavaScriptCore) and Node (V8) both
// run it as it is. scripts/regen-pattern-golden.sh runs it:
//
//   bun --no-install pattern-golden.mjs record > bun.json
//   node pattern-golden.mjs record > node.json
//   bun --no-install pattern-golden.mjs merge bun.json node.json > ../conformance/pattern-golden.tsv
//
// Rows: the recorded model patterns, the Swift FormValidationTests cases,
// every construct of #253's appendix A and the addendum's added rows, and a
// generated corpus with astral characters, lone surrogates and line
// terminators. Values stay short, so no backtracking engine runs long.
import { readFileSync } from 'node:fs';

const rows = [];
const add = (name, pattern, values) => {
  values.forEach((value, i) => rows.push([`${name}#${i}`, pattern, value]));
};

// Recorded model patterns (conformance/cases/recorded).
const password = '^(?=.*[A-Za-z])(?=.*\\d).+$';
add('recorded password', password, ['', 'abc', '123', 'abc1', '1a', 'a 1', '\u00e91', 'a\n1', '1\na', 'pass word 9', '\ud83d\ude001a']);
const phone = '^\\+?[0-9\\s()\\-]{7,20}$';
add('recorded phone', phone, ['', '+1 (555) 123-4567', '5551234', '555123', '+44 20 7946 0958', '123456789012345678901', '555\u00a01234', '555\ufeff1234', '555\u20281234', '555\u00851234', '\u0663\u0663\u0663\u0663\u0663\u0663\u0663', '+++5551234', '(555)1234567']);
add('swift pattern ascii', '^[a-z]+$', ['abc1', 'abc']);
add('swift digits', '^\\d+$', ['\u0661\u0662', '12']);
add('swift digits in class', '^[\\d]+$', ['\u0661\u0662', '12']);
add('swift end before newline', '^a$', ['a\n', 'a']);
add('swift non-digits', '^\\D+$', ['\u0661\u0662', '12']);
add('swift non-digits in class', '^[\\D]+$', ['\u0661\u0662', '12']);
add('swift escaped dollar', '^\\$$', ['$']);
add('swift dollar in class', '^[$]$', ['$']);
add('swift unclosed class', '[', ['abc']);
add('upstream doc example', '^[a-z]', ['abc', 'Abc']);

// #253 appendix A.
add('A digit is ascii', '\\d', ['\u0663', '3', 'x']);
add('A word is ascii', '\\w', ['\u00e9', 'a', '_', '-']);
add('A boundary is ascii', '\\b', ['\u00e9', 'a', '']);
add('A boundary before non-ascii', 'a\\b', ['a\u00e9', 'ab', 'a']);
add('A non-boundary', '\\B', ['', 'ab', 'a', '\u00e9']);
add('A space set', '\\s', ['\ufeff', '\u0085', '\u180e', '\u00a0', '\u3000', '\u2028', '\u000b', 'x']);
add('A non-space set', '^\\S$', ['\ufeff', '\u0085', '\u180e', 'x']);
add('A dot is one unit', '^.$', ['\ud83d\ude00', '\u0085', '\u2028', '\u2029', '\n', '\r', '\ud83d', 'a', '']);
add('A end of input only', 'a$', ['a\n', 'a', 'ba']);
add('A empty class', '[]', ['a', '']);
add('A any unit', '[^]', ['a', '\n', '', '\ud83d']);
add('A empty class anchored', '^[]*$', ['', 'a']);
add('A literal close bracket', ']', [']', 'a']);
add('A literal open brace after atom', 'a{', ['a{', 'a']);
add('A literal open brace', '{', ['{', 'a']);
add('A no-minimum brace', 'a{,3}', ['a{,3}', 'aaa']);
add('A literal close brace', '}', ['}']);
add('A unfinished count', 'a{1', ['a{1', 'a']);
add('A unfinished range count', 'a{1,2', ['a{1,2', 'aa']);
add('A control letter', '\\cA', ['\u0001', 'A']);
add('A control lower', '\\cz', ['\u001a']);
add('A control non-letter', '\\c1', ['\\c1', '\u0011']);
add('A control in class digit', '[\\c1]', ['\u0011', '1', '\\', 'c']);
add('A control in class underscore', '[\\c_]', ['\u001f', '_']);
add('A control in class other', '[\\c*]', ['\\', 'c', '*', '\n']);
add('A control at end', '\\c', ['\\c', 'c']);
add('A control quantified', '^\\c*$', ['\\ccc', '\\', 'c']);
add('A nul', '\\0', ['\u0000', '0']);
add('A octal bel', '\\07', ['\u0007']);
add('A octal beyond groups', '(a)\\2', ['a\u0002', 'aa']);
add('A eight', '\\8', ['8', '\u0008']);
add('A eight nine', '\\89', ['89']);
add('A octal one-eight', '\\18', ['\u00018', '\u0018']);
add('A octal twelve one group', '(a)\\12', ['a\n', 'a\u0001' + '2']);
add('A octal max', '\\377', ['\u00ff']);
add('A octal four hundred', '\\400', ['\u0020' + '0', '\u0100']);
add('A nul then eight', '\\08', ['\u00008', '\u0000']);
add('A octal zero zero', '\\00', ['\u0000']);
add('A octal zero seven seven', '\\077', ['\u003f']);
add('A identity z', '\\z', ['z']);
add('A identity Z', '\\Z', ['Z']);
add('A identity A', '\\A', ['A']);
add('A identity a', '\\a', ['a', '\u0007']);
add('A identity e', '\\e', ['e', '\u001b']);
add('A identity k', '\\k', ['k']);
add('A identity p', '\\p{L}', ['p{L}', 'a']);
add('A identity P', '\\P{L}', ['P{L}']);
add('A braced unicode is a count', '^\\u{41}$', ['u'.repeat(41), 'A', 'u'.repeat(40)]);
add('A named reference', '(?<n>a)\\k<n>', ['aa', 'a']);
add('A lookahead', '(?=a)', ['a', 'b']);
add('A lookbehind', '(?<=a)b', ['ab', 'b']);
add('A quantified lookahead', '(?=a)*', ['b']);
add('A quantified lookbehind', '(?<=a)*', ['a']);
add('A fold long s', '(?i:\u017f)', ['s', 'S', '\u017f']);
add('A fold k', '(?i:k)', ['\u212a', 'K', 'k']);
add('A fold s', '(?i:s)', ['\u017f', 'S']);
add('A fold sharp s', '(?i:\u00df)', ['SS', '\u00df', '\u1e9e']);
add('A fold e acute', '(?i:\u00e9)', ['\u00c9', 'e']);
add('A bare modifier', '(?i)a', ['a']);
add('A double star', 'a**', ['a']);
add('A out of order count', 'x{2,1}', ['xx']);
add('A duplicate names', '(?<a>x)(?<a>y)', ['xy']);
add('A duplicate names in alternatives', '(?<a>x)|(?<a>y)', ['y', 'z']);
add('A duplicate names nested alternatives', '(?:(?<a>x)|(?<a>y))(?<a>z)', ['xz']);
add('A duplicate names deep alternatives', '(?:(?<a>x)|y)|(?<a>z)', ['z', 'x']);
add('A modifier i', '(?i:a)', ['A', 'b']);
add('A atomic group', '(?>a)', ['a']);
add('A possessive', 'a++', ['a']);
add('A comment group', '(?#c)', ['']);
add('A python name', '(?P<n>a)', ['a']);

// #253 addendum rows.
add('B range across surrogates', '[\ud000-\ue000]', ['\ud800', '\udfff', '\ud7ff', '\ue000', '\ue001', '\ud83d\ude00']);
add('B range across surrogates escaped', '[\\ud000-\\ue000]', ['\ud800', '\udbff\udfff', '\ue001']);
add('B astral range throws', '[\ud83d\ude00-\ud83d\ude02]', ['\ud83d\ude01']);
add('B astral range endpoint', '[a-\ud83d\ude00]', ['\ude00', 'b', '\ud83d', '\ude01', '\ud83d\ude01']);
add('B negated fold', '(?i:[^a])', ['A', 'a', 'b']);
add('B negated fold class escape', '(?i:[^\\W])', ['A', '_', '-']);
add('B negated word fold', '(?i:\\W)', ['\u017f', '\u212a', 'k']);
add('B stand-in collision', '^..$', ['\udbfe\udc00', '\ud800']);
add('B stand-in collision literal', '^\\udbfe\\udc00$', ['\udbfe\udc00']);
add('B fold in negated class range', '(?i:[^a-z])', ['A', 'Z', '0']);

// Modifiers (ES2025).
add('M off inside on', '(?i:(?-i:a))', ['A', 'a']);
add('M remove i', '(?-i:a)', ['a', 'A']);
add('M same flag both sides', '(?i-i:a)', ['a']);
add('M repeated flag', '(?ii:a)', ['a']);
add('M empty both sides', '(?-:a)', ['a']);
add('M unknown flag', '(?x:a)', ['a']);
add('M unclosed', '(?i', ['a']);
add('M multiline caret', '(?m:^a)', ['b\na']);
add('M multiline without anchors', '(?m:a)', ['a']);
add('M dot all', '(?s:.)', ['\n', '\u2028']);
add('M dot all off', '(?s:(?-s:.))', ['\n', 'a']);
add('M i and s', '(?is:.a)', ['\nA']);
add('M i remove s', '(?i-s:.)', ['\n', 'A']);
add('M fold class', '(?i:[a-c])', ['B', 'd']);
add('M fold literal astral', '(?i:\ud801\udc00)', ['\ud801\udc28', '\ud801\udc00']);

// Units, literals and escapes.
add('U astral quantified', '^\ud83d\ude00{2}$', ['\ud83d\ude00\ud83d\ude00', '\ud83d\ude00\ude00']);
add('U lone lead matches half', '\\ud83d', ['\ud83d\ude00', 'a']);
add('U lone trail matches half', '\\ude00', ['\ud83d\ude00']);
add('U lone anchored', '^\\ud83d$', ['\ud83d', '\ud83d\ude00']);
add('U astral class', '[\ud83d\ude00]', ['\ud83d', '\ude00', 'a']);
add('U astral class anchored', '^[\ud83d\ude00]$', ['\ud83d\ude00']);
add('U two units', '^[^a]{2}$', ['\ud83d\ude00', 'ab']);
add('U negated one unit', '^[^a]$', ['\ud83d\ude00', '\ud83d']);
add('U line separators', '.', ['\u2028', '\u2029', '\u0085', '\r']);
add('U hex short', '\\x4', ['x4']);
add('U hex', '\\x41', ['A']);
add('U unicode short', '\\u004', ['u004']);
add('U unicode', '\\u0041', ['A']);
add('U unicode lone', '\\uDC00', ['\udc00']);
add('U slash', '\\/', ['/']);
add('U plain slash', '/', ['/']);
add('U escaped dash', '\\-', ['-']);
add('U escaped non-ascii', '\\\u00e9', ['\u00e9']);
add('U escaped astral', '^\\\ud83d\ude00$', ['\ud83d\ude00']);
add('U control escapes', '\\f\\n\\r\\t\\v', ['\f\n\r\t\v']);
add('U newline literal', '\n', ['\n']);
add('U empty pattern', '', ['', 'a']);
add('U empty alternative', 'a|', ['b']);
add('U lone bar', '|', ['']);
add('U empty group', '()', ['']);
add('U empty plain group', '(?:)', ['']);
add('U zero count', '^a{0}$', ['', 'a']);
add('U zero zero count', '^a{0,0}$', ['']);
add('U exact count', '^a{2}$', ['aa', 'a', 'aaa']);
add('U open count', '^a{2,}$', ['aaaa', 'a']);
add('U huge maximum', '^a{0,99999999999}$', ['aaa']);
add('U huge exact', 'a{99999999999}', ['a']);
add('U leading zero count', '^a{002}$', ['aa']);
add('U lazy', '^a*?$', ['aa']);
add('U lazy count', '^a{2}?$', ['aa']);

// Classes.
add('C backspace', '[\\b]', ['\u0008', 'b']);
add('C identity B', '[\\B]', ['B']);
add('C escaped dash', '[\\-]', ['-']);
add('C dash between', '[a\\-z]', ['-', 'b', 'z']);
add('C escape range start', '[\\d-z]', ['-', '5', 'z', 'm']);
add('C escape range end', '[a-\\d]', ['-', '5', 'a', 'b']);
add('C word dash', '[\\w-]', ['-', 'a', '!']);
add('C dash first', '[-a]', ['-', 'a']);
add('C dash last', '[a-]', ['-', 'a']);
add('C dash after range', '[a-b-c]', ['-', 'c', 'b']);
add('C out of order', '[z-a]', ['a']);
add('C whole bmp', '[\\x00-\\uFFFF]', ['\ud83d', 'a']);
add('C octal', '[\\1]', ['\u0001', '1']);
add('C eight', '[\\8]', ['8']);
add('C nul', '[\\0]', ['\u0000']);
add('C unclosed', '[a', ['a']);
add('C unclosed escape', '[\\', ['a']);
add('C open bracket inside', '[[]', ['[']);
add('C caret not first', '[a^]', ['^']);
add('C negated empty-ish', '[^\\s\\S]', ['a']);
add('C k with no names', '[\\k]', ['k']);
add('C k with names', '(?<a>.)[\\k]', ['ak']);
add('C dollar', '[$]', ['$']);

// Errors and assertions.
add('E star alone', '*', ['a']);
add('E plus first', '+a', ['a']);
add('E question alone', '?', ['a']);
add('E star after bar', 'a|*', ['a']);
add('E star in group', '(*)', ['a']);
add('E caret star', '^*', ['a']);
add('E dollar plus', '$+', ['a']);
add('E boundary star', '\\b*', ['a']);
add('E count count', 'a{2}{3}', ['aa']);
add('E triple question', 'a???', ['a']);
add('E lookahead count', '(?=a){2}', ['a']);
add('E negative lookahead plus', '(?!a)+', ['b']);
add('E lookbehind question', '(?<!a)?', ['b']);
add('E brace count alone', '{2}', ['a']);
add('E open paren', '(', ['a']);
add('E open group', '(a', ['a']);
add('E close paren', ')', ['a']);
add('E close after atom', 'a)', ['a']);
add('E backslash at end', '\\', ['a']);
add('E question open', '(?', ['a']);
add('E name unclosed', '(?<a', ['a']);
add('E name group unclosed', '(?<a>', ['a']);
add('E backreference', '(a)\\1', ['aa']);
add('E forward reference', '\\1(a)', ['a']);
add('E unknown name', '(?<a>.)\\k<b>', ['a']);
add('E k alone with names', '(?<a>.)\\k', ['ak']);
add('E k without names', '\\k<a>', ['k<a>']);
add('E name dollar', '(?<$x_1>a)', ['a']);
add('E name digit first', '(?<1a>a)', ['a']);
add('E name non-ascii', '(?<\u00e9>a)', ['a']);
add('E name escaped', '(?<\\u0061>a)\\k<a>', ['aa']);
add('E name braced escape', '(?<a\\u{62}>.)', ['a']);
add('E name astral', '(?<\ud83d\ude00>a)', ['a']);
add('E name astral letter', '(?<\ud835\udc9c>a)', ['a']);
add('E name empty', '(?<>a)', ['a']);
// Group names: ID_Start and ID_Continue (#271 review B2).
add('N other alphabetic start', '(?<\u0345>x)', ['y']);
add('N superscript continue', '(?<a\u00b2>x)', ['y']);
add('N combining mark continue', '(?<a\u0300>x)', ['x']);
add('N connector continue', '(?<a\u203f>x)', ['x']);
// JavaScriptCore throws on these; V8 accepts them, as the specification does.
add('N other id start script p', '(?<\u2118>x)', ['x']);
add('N other id start voiced mark', '(?<\u309b>x)', ['x']);
add('N other id continue middle dot', '(?<a\u00b7>x)', ['x']);
add('N letter number', '(?<\u2160>x)', ['x']);
// JavaScriptCore accepts this one; V8 and the specification refuse it
// (U+2E2F is Lm but Pattern_Syntax, so not ID_Start).
add('N pattern syntax letter', '(?<\u2e2f>x)', ['x']);
// Case pairs added in Unicode 16, which the core's case data (Rust's) and V8's
// (with the `i` flag) fold and JavaScriptCore's doesn't; V8 12.4 throws here
// only on the modifier syntax.
add('U16 fold ram horn', '(?i:\u0264)', ['\ua7cb']);
add('U16 fold lambda stroke', '(?i:\u019b)', ['\ua7dc']);
add('U16 fold tje', '(?i:\u1c8a)', ['\u1c89']);
add('U16 fold s diagonal', '(?i:\ua7cd)', ['\ua7cc']);
add('E word boundaries', '\\bfoo\\B', ['foobar', 'foo bar', 'foo']);
add('E non-boundary between word characters', '\\B', ['a\u00e9a', 'a\ud800a', 'a\u4e2da', 'a\ud83d\ude00a', 'ab']);
add('E non-boundaries inside a character', '\\B\\B', ['a\u4e2da', 'a\u00e9\u00e9a']);
add('E repeated non-boundary', '(?:\\B)+a', ['a\u00e9a', '\u00e9a']);

// A generated corpus: random Annex B patterns over random short values.
let seed = 0x2710_0253;
const random = () => {
  seed = (seed + 0x6d2b79f5) | 0;
  let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
  t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
};
const pick = (list) => list[Math.floor(random() * list.length)];
const atoms = ['a', 'b', 'A', '\u00e9', '\u00c9', '\ud83d\ude00', '\ud83d', '\ude00', '.', '\\d', '\\D', '\\w', '\\W', '\\s', '\\S',
  '[a-c]', '[^a]', '[\ud83d\ude00]', '[\\uD800-\\uDFFF]', '[\ud000-\ue000]', '[^\\n]', '\\n', '\\r', '\\cA', '\\c', '\\0', '\\x41', '\\u00e9',
  '\\u{2}', '\\b', '\\B', '^', '$', '(?i:a)', '(?i:\u00e9)', '(?s:.)', '(?i:[^a])', '(?i:\\w)', '{', '}', ']', '\\k', '\\8', '\\1', '(a)',
  '(?:a|b)', '\\u2028', ' ', '-', '[\\d-]', '[a-\ud83d\ude00]', '\u017f', '(?i:s)', '\\uFEFF'];
const quantifiers = ['', '', '', '', '*', '+', '?', '{2}', '{0,1}', '{1,}', '*?', '{', '{2,1}', '+?'];
const term = () => pick(atoms) + pick(quantifiers);
const sequence = () => Array.from({ length: 1 + Math.floor(random() * 3) }, term).join('');
const generated = () => {
  const shape = random();
  if (shape < 0.6) return sequence();
  if (shape < 0.8) return `${sequence()}|${sequence()}`;
  return `${sequence()}(${sequence()})${pick(quantifiers)}${sequence()}`;
};
const valueUnits = ['a', 'A', 'b', 'B', '0', '1', '_', ' ', '\n', '\r', '\u2028', '\u0085', '\ufeff', '\ud83d\ude00', '\ud83d', '\ude00',
  '\u00e9', '\u00c9', '\u017f', '\u212a', 'k', 's', 'S', '\u0000', '\u0001', '\u0002', '-', '{', '}', '\\', 'c', 'x', '\u00a0'];
const value = () => Array.from({ length: Math.floor(random() * 7) }, () => pick(valueUnits)).join('');
for (let i = 0; i < 640; i++) {
  add(`G${i}`, generated(), Array.from({ length: 5 }, value));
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
    '# The pattern rule\'s differential golden (#271): new RegExp(pattern).test(value). Regenerate with scripts/regen-pattern-golden.sh.',
    `# jsc: ${jsc.engine}`,
    `# v8: ${v8.engine}`,
    `# rows: ${rows.length}; the engines differ on ${differ.length}: ${differ.join(', ')}`,
    '# name\tjsc\tv8\tpattern\tvalue',
    ...rows.map(([name, p, v], i) => [name, jsc.results[i], v8.results[i], literal(p), literal(v)].join('\t')),
  ];
  process.stdout.write(`${out.join('\n')}\n`);
} else {
  throw new Error('usage: pattern-golden.mjs record | merge <jsc.json> <v8.json>');
}
