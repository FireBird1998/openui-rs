#!/usr/bin/env python3
"""Offline main/current native acceptance + rendered text differential.

Run after scripts/swift-binding.sh:
  python3 tools/viewer/Checks/compare-native-rendering.py [--baseline main]

Builds isolated package-source copies with the SAME existing Rust binding and
SDK. No installs, downloads, checkout changes or Rust edits. See Checks/README.md.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[3]
CHECKS = Path(__file__).resolve().parent
MANIFESTS = ('manifest.json', 'imported.json', 'fuzz.json', 'synthetic.json', 'recorded.json')
NEW_CONTROLS = {'TextArea', 'RadioGroup', 'CheckBoxGroup', 'Slider', 'DatePicker', 'Chips', 'OptionCards'}
# Text changes a pull request means to make, each listed with its exact before
# and after text. Read only; see Checks/README.md.
EXPECTED_CHANGES = CHECKS / 'expected-rendering-changes.json'
EXPECTED_FIELDS = ('case', 'mode', 'path', 'before', 'after', 'ticket')


def git(*args):
    return subprocess.check_output(['git', '-C', str(ROOT), *args])


def dataset(baseline):
    corpus = ROOT / 'conformance'
    schemas, cases = {}, []
    for name in MANIFESTS:
        manifest = json.loads((corpus / name).read_text())
        schemas.update(manifest.get('schemas', {}))
        cases += manifest['cases']
    bindings = json.loads((corpus / 'bindings.json').read_text())
    samples = []
    for case in cases:
        name = case['schema']
        spec_path = corpus / bindings.get(name, f'prompts/{name}-schema.json')
        samples.append(dict(name=case['name'], schema=(corpus / schemas[name]).read_text(),
                            program=(corpus / case['file']).read_text(), root=case.get('root'),
                            spec=spec_path.read_text() if spec_path.exists() else None,
                            source=case.get('source', '')))
    # viewer-timing.sh's dashboard/x2/x8 samples are already in the corpus.
    # Include BOTH gallery programs, each fed identically to both packages.
    for version in ('main', 'current'):
        path = 'tools/viewer/Sources/ViewerKit/Gallery.swift'
        source = git('show', f'{baseline}:{path}').decode() if version == 'main' else (ROOT / path).read_text()
        match = re.search(r'static let program = #"""\n(.*?)\n"""#', source, re.S)
        if not match:
            raise RuntimeError('gallery program not found')
        spec_path = corpus / 'prompts/bench-schema.json'
        samples.append(dict(name=f'audit/gallery-{version}', schema=(corpus / schemas['bench']).read_text(),
                            program=match[1], root=None, spec=spec_path.read_text() if spec_path.exists() else None,
                            source='benchmark-gallery'))
    return samples


INSTRUMENTATION = r'''
import SwiftUI

/// Test-copy-only constructor taps. They return the original SwiftUI types;
/// no proxy View or extra layout node changes how the component is drawn.
@MainActor public enum RenderingAudit {
    static var active = false
    static var text: [String: Int] = [:]
    static func record(_ kind: String, _ value: String) {
        if active { text[kind + ":" + value, default: 0] += 1 }
    }
    public static func capture(_ work: () -> Void) -> [String: Int] {
        text = [:]; active = true
        defer { active = false }
        work()
        return text
    }
}
@MainActor public func auditText(_ value: String) -> Text {
    RenderingAudit.record("text", value)
    return Text(value)
}
@MainActor func auditButton(_ value: String, action: @escaping () -> Void) -> Button<Text> {
    RenderingAudit.record("button", value)
    return Button(value, action: action)
}
@MainActor func auditTextField(_ title: String, text: Binding<String>) -> TextField<Text> {
    RenderingAudit.record("input", text.wrappedValue.isEmpty ? title : text.wrappedValue)
    return TextField(title, text: text)
}
@MainActor func auditSecureField(_ title: String, text: Binding<String>) -> SecureField<Text> {
    RenderingAudit.record("secure-input-length", String(text.wrappedValue.count))
    return SecureField(title, text: text)
}
@MainActor func auditString(_ value: String) -> String {
    RenderingAudit.record("axis-title", value)
    return value
}
@MainActor func auditPoint(_ value: ChartPoint) -> ChartPoint {
    RenderingAudit.record("chart-series", value.series)
    RenderingAudit.record("chart-label", value.label)
    RenderingAudit.record("chart-value", JSONValue.format(value.value))
    return value
}
'''


def instrument(source):
    source = re.sub(r'\bText\(', 'auditText(', source)
    source = source.replace('Button(s)', 'auditButton(s)')
    source = source.replace('TextField(placeholder,', 'auditTextField(placeholder,')
    source = source.replace('SecureField(placeholder,', 'auditSecureField(placeholder,')
    source = source.replace('.chartXAxisLabel(x)', '.chartXAxisLabel(auditString(x))')
    source = source.replace('.chartYAxisLabel(y)', '.chartYAxisLabel(auditString(y))')
    # Capture all supplied chart labels/values, including SDK-generated legend
    # and axis text inputs, without relying on automatic tick suppression.
    source = re.sub(r'points.append\((ChartPoint\([^\n]+\))\)', r'points.append(auditPoint(\1))', source)
    source = re.sub(r'return (ChartPoint\([^\n]+\))', r'return auditPoint(\1)', source)
    return source


def stage(where, baseline=None):
    native = 'swift/OpenUINative/Sources/OpenUINative'
    paths = git('ls-tree', '-r', '--name-only', baseline, native).decode().splitlines() if baseline else [str(p.relative_to(ROOT)) for p in (ROOT / native).glob('*.swift')]
    (where / 'Native').mkdir(parents=True)
    (where / 'Probe').mkdir()
    for path in paths:
        source = git('show', f'{baseline}:{path}').decode() if baseline else (ROOT / path).read_text()
        (where / 'Native' / Path(path).name).write_text(instrument(source))
    (where / 'Native' / 'RenderingAudit.swift').write_text(INSTRUMENTATION)
    for name in ('ElementBox.swift', 'Selection.swift'):
        path = f'tools/viewer/Sources/ViewerKit/{name}'
        source = git('show', f'{baseline}:{path}').decode() if baseline else (ROOT / path).read_text()
        # Keep the child-suppression drawing hook when probing a fallback node.
        source = source.replace('.environment(' + chr(92) + '.elementDrawing, .inspecting)', '')
        (where / 'Probe' / name).write_text(instrument(source))
    (where / 'Probe' / 'render-audit.swift').write_text((CHECKS / 'render-audit.swift').read_text())
    (where / 'FFI').symlink_to(ROOT / 'swift/OpenUINative/Sources/OpenUIFFI', target_is_directory=True)
    (where / 'Frameworks').symlink_to(ROOT / 'swift/OpenUINative/Frameworks', target_is_directory=True)
    (where / 'Package.swift').write_text('''// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "RenderingAudit", platforms: [.macOS("27.0")], targets: [
 .binaryTarget(name: "openui_ffiFFI", path: "Frameworks/openui_ffiFFI.xcframework"),
 .target(name: "OpenUIFFI", dependencies: ["openui_ffiFFI"], path: "FFI", swiftSettings: [.swiftLanguageMode(.v5)]),
 .target(name: "OpenUINative", dependencies: ["OpenUIFFI"], path: "Native"),
 .executableTarget(name: "RenderProbe", dependencies: ["OpenUINative"], path: "Probe")])
''')


def load_expected(path=EXPECTED_CHANGES):
    """The listed text changes, checked for shape. The file must exist."""
    if not path.exists():
        raise RuntimeError(f'{path.name} is missing; an empty list ([]) lists no changes')
    entries = json.loads(path.read_text())
    if not isinstance(entries, list):
        raise RuntimeError(f'{path.name}: expected a list of changes')
    seen = set()
    for entry in entries:
        if not isinstance(entry, dict) or tuple(sorted(entry)) != tuple(sorted(EXPECTED_FIELDS)):
            raise RuntimeError(f'{path.name}: each change has exactly the fields {", ".join(EXPECTED_FIELDS)}: {entry!r}')
        if not all(isinstance(entry[k], str) for k in ('case', 'mode', 'path', 'ticket')):
            raise RuntimeError(f'{path.name}: case, mode, path and ticket are strings: {entry!r}')
        if not isinstance(entry['before'], dict) or not isinstance(entry['after'], dict):
            raise RuntimeError(f'{path.name}: before and after are text records: {entry!r}')
        key = (entry['case'], entry['mode'], entry['path'])
        if entry['before'] == entry['after']:
            raise RuntimeError(f'{path.name}: before equals after, so the change is ambiguous: {key}')
        if key in seen:
            raise RuntimeError(f'{path.name}: listed twice: {key}')
        seen.add(key)
    return entries


def settle_expected(mismatches, expected, unchanged):
    """Removes each listed change that happened exactly as listed. An entry
    whose change already landed, where baseline and candidate both draw its
    `after` (`unchanged` maps each case/mode/path drawn the same on both sides
    to that record), is counted as landed and doesn't fail; the next pull
    request touching the file removes it. Any other entry is stale: the
    candidate still draws `before`, or something other than `after`, or
    nothing there. Returns the unlisted mismatches, the counts seen and
    landed, and an error for each stale entry, so stale entries can't pile
    up."""
    listed = {(e['case'], e['mode'], e['path']): e for e in expected}
    unlisted, seen, landed = [], set(), set()
    for m in mismatches:
        key = (*m['case'], m['path'])
        entry = listed.get(key)
        if entry is not None and entry['before'] == m['before'] and entry['after'] == m['after']:
            seen.add(key)
        else:
            unlisted.append(m)
    for key, e in listed.items():
        if key not in seen and key in unchanged and unchanged[key] == e['after']:
            landed.add(key)
    stale = [dict(case=[e['case'], e['mode']], path=e['path'], stale_expected_change=e['ticket'])
             for key, e in listed.items() if key not in seen and key not in landed]
    return unlisted, len(seen), len(landed), stale


def compare(before, after, expected=()):
    old = {(r['name'], r['mode']): r for r in before}
    new = {(r['name'], r['mode']): r for r in after}
    if old.keys() != new.keys():
        raise RuntimeError('program/mode inventories differ')
    regressions, mismatches, improvements, errors = [], [], [], []
    unchanged = {}
    elements = text_nodes = 0
    for key, previous in old.items():
        current = new[key]
        if previous.get('error') != current.get('error'):
            errors.append(dict(case=key, before=previous.get('error'), after=current.get('error')))
        pn = {n['path']: n for n in previous['nodes']}
        cn = {n['path']: n for n in current['nodes']}
        if pn.keys() != cn.keys():
            errors.append(dict(case=key, missing=sorted(pn.keys()-cn.keys()), extra=sorted(cn.keys()-pn.keys())))
        for path in pn.keys() & cn.keys():
            a, b = pn[path], cn[path]
            elements += 1
            if a['native'] and not b['native']:
                regressions.append(dict(case=key, path=path, type=a['type']))
            if not a['native'] and b['native']:
                improvements.append(dict(case=key, path=path, type=b['type']))
                props = set(b['props'])
                react_table = b['type'] == 'Table' and props == {'columns'}
                react_pie = b['type'] == 'PieChart' and {'labels', 'values'} <= props and 'slices' not in props
                if b['type'] not in NEW_CONTROLS and not (react_table or react_pie):
                    errors.append(dict(case=key, path=path, unexpected_native_gain=b['type']))
            elif a['text'] != b['text']:
                mismatches.append(dict(case=key, path=path, type=a['type'], before=a['text'], after=b['text']))
            else:
                text_nodes += 1
                unchanged[(*key, path)] = b['text']
    mismatches, listed_seen, listed_landed, stale = settle_expected(mismatches, expected, unchanged)
    errors += stale
    return dict(programs=len(old)//2, modes=len(old), compared_elements=elements,
                identical_text_nodes=text_nodes, native_gains=len(improvements),
                programs_gaining_fallback=len({tuple(r['case'])[:1] for r in regressions}),
                native_regressions=regressions, text_mismatches=mismatches, errors=errors,
                improvements=improvements), listed_seen, listed_landed


def self_test():
    """Checks the listed-change rules on hand-made snapshots, without building."""
    def snapshot(text):
        return [dict(name='c', mode='evaluated', nodes=[dict(path='/', type='Text', native=True, props=[], text=text)]),
                dict(name='c', mode='parsed', nodes=[])]
    old, new = {'text:a': 1}, {'text:b': 1}
    entry = dict(case='c', mode='evaluated', path='/', before=old, after=new, ticket='#0')
    failures = []
    def check(name, ok):
        print(('ok   ' if ok else 'FAIL ') + name)
        if not ok:
            failures.append(name)
    summary, seen, landed = compare(snapshot(old), snapshot(new), [entry])
    check('a listed change that happens passes',
          not summary['text_mismatches'] and not summary['errors'] and (seen, landed) == (1, 0))
    summary, _, _ = compare(snapshot(old), snapshot(new), [])
    check('an unlisted text change still fails', len(summary['text_mismatches']) == 1)
    summary, seen, landed = compare(snapshot(new), snapshot(new), [entry])
    check('a listed change already landed on both sides passes and is counted',
          not summary['text_mismatches'] and not summary['errors'] and (seen, landed) == (0, 1))
    summary, seen, landed = compare(snapshot(old), snapshot(old), [entry])
    check('a candidate drawing before is not landed, and fails as stale',
          (seen, landed) == (0, 0) and [e.get('stale_expected_change') for e in summary['errors']] == ['#0'])
    summary, seen, landed = compare(snapshot({'text:other': 1}), snapshot({'text:other': 1}), [entry])
    check('a listed change whose candidate draws a third record fails as stale',
          (seen, landed) == (0, 0) and [e.get('stale_expected_change') for e in summary['errors']] == ['#0'])
    summary, _, _ = compare(snapshot(old), snapshot({'text:other': 1}), [entry])
    check('a listed change that happens differently fails twice',
          len(summary['text_mismatches']) == 1 and len(summary['errors']) == 1)
    summary, _, _ = compare(snapshot(old), snapshot(new), [dict(entry, mode='parsed')])
    check('a listed change in another mode does not cover it',
          len(summary['text_mismatches']) == 1 and len(summary['errors']) == 1)
    summary, seen, landed = compare(snapshot(new), snapshot(old), [entry])
    check('landed needs the candidate to draw after: a candidate going back to before fails',
          landed == 0 and len(summary['text_mismatches']) == 1 and len(summary['errors']) == 1)
    with tempfile.TemporaryDirectory() as temporary:
        bad = Path(temporary) / 'changes.json'
        try:
            load_expected(bad)
            check('a missing file is refused', False)
        except RuntimeError:
            check('a missing file is refused', True)
        for name, content in [('a field missing', [{k: v for k, v in entry.items() if k != 'ticket'}]),
                              ('a change listed twice', [entry, entry]), ('not a list', entry),
                              ('before equal to after', [dict(entry, after=old)])]:
            bad.write_text(json.dumps(content))
            try:
                load_expected(bad)
                check(f'a file with {name} is refused', False)
            except RuntimeError:
                check(f'a file with {name} is refused', True)
    try:
        loaded = load_expected()
        check(f'{EXPECTED_CHANGES.name} exists and loads', EXPECTED_CHANGES.is_file() and isinstance(loaded, list))
    except RuntimeError as error:
        print(error)
        check(f'{EXPECTED_CHANGES.name} exists and loads', False)
    if failures:
        raise SystemExit(1)


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument('--baseline', default='main')
    args.add_argument('--output', type=Path, default=ROOT/'target/swift-71-r3-differential')
    args.add_argument('--self-test', action='store_true', help='check the listed-change rules without building')
    options = args.parse_args()
    if options.self_test:
        return self_test()
    expected = load_expected()
    options.output.mkdir(parents=True, exist_ok=True)
    samples = dataset(options.baseline)
    inputs = options.output/'programs.json'
    inputs.write_text(json.dumps(samples))
    snapshots = []
    env = {**os.environ, 'CLANG_MODULE_CACHE_PATH':str(ROOT/'target/clang-cache'),
           'SWIFTPM_MODULECACHE_OVERRIDE':str(ROOT/'target/swift-cache')}
    with tempfile.TemporaryDirectory(prefix='openui-render-diff-', dir='/private/tmp') as temporary:
        for name, revision in [('main', options.baseline), ('current', None)]:
            directory = Path(temporary)/name
            stage(directory, revision)
            output = options.output/f'{name}.jsonl'
            with (options.output/f'{name}.log').open('w') as log:
                subprocess.run(['swift','run','--package-path',str(directory),'--disable-sandbox','RenderProbe',str(inputs),str(output)],env=env,stdout=log,stderr=subprocess.STDOUT,check=True,timeout=240)
            snapshots.append([json.loads(line) for line in output.read_text().splitlines()])
    summary, listed_seen, listed_landed = compare(*snapshots, expected)
    summary['baseline_commit'] = git('rev-parse', options.baseline).decode().strip()
    summary['manifests'] = list(MANIFESTS)
    summary['corpus_programs'] = len(samples)-2
    summary['benchmark_programs_in_corpus'] = sum(s['source']=='benchmark' for s in samples)
    summary['gallery_programs'] = 2
    summary['current_source_sha256'] = {str(p.relative_to(ROOT)):hashlib.sha256(p.read_bytes()).hexdigest() for p in (ROOT/'swift/OpenUINative/Sources/OpenUINative').glob('*.swift')}
    for name in ('ElementBox.swift', 'Selection.swift'):
        path = ROOT/'tools/viewer/Sources/ViewerKit'/name
        summary['current_source_sha256'][str(path.relative_to(ROOT))] = hashlib.sha256(path.read_bytes()).hexdigest()
    (options.output/'summary.json').write_text(json.dumps(summary,indent=2)+'\n')
    brief = {k:v for k,v in summary.items() if k not in {'improvements','current_source_sha256'}}
    print(json.dumps(brief,indent=2))
    print(f'listed text changes seen: {listed_seen} of {len(expected)} in {EXPECTED_CHANGES.name}')
    print(f'listed text changes landed: {listed_landed}')
    if summary['native_regressions'] or summary['text_mismatches'] or summary['errors']:
        raise SystemExit(1)

if __name__ == '__main__': main()
