#!/usr/bin/env python3
"""MegaCam Lab (Android 7+): lists uses of Android APIs newer than MIN in the Kotlin sources.

Backs up lint, which missed some Camera2 keys. Prints candidates for a human to check; lines already
mentioning SDK_INT are marked "(guarded?)". Usage: api_scan.py <api-versions.xml> <min> <src dirs...>
"""
import re, sys, os, xml.etree.ElementTree as ET

api_xml, MIN, dirs = sys.argv[1], int(sys.argv[2]), sys.argv[3:]
classes = {}                       # fq dotted name -> (since, {member: since})
for c in ET.parse(api_xml).getroot().iter('class'):
    name = c.get('name').replace('/', '.').replace('$', '.')
    since = int(float(c.get('since', '1')))
    members = {}
    for m in c:
        if m.tag not in ('field', 'method'):
            continue
        n = m.get('name')
        s = int(float(m.get('since', since)))
        if m.tag == 'method':
            n = n.split('(')[0]
            if n == '<init>':
                n = '<init>'
            props = []
            mm = re.match(r'(get|is)([A-Z]\w*)$', n)
            if mm:
                props.append(mm.group(2)[0].lower() + mm.group(2)[1:])
            for k in [n] + props:
                members[k] = min(members.get(k, 99), s)   # oldest overload counts
        else:
            members[n] = min(members.get(n, 99), s)
    classes[name] = (since, members)

found = 0
for d in dirs:
    for root, _, files in os.walk(d):
        for f in files:
            if not f.endswith('.kt'):
                continue
            path = os.path.join(root, f)
            text = open(path, encoding='utf-8').read()
            lines = text.split('\n')
            imports = {}
            for m in re.finditer(r'^import\s+([\w.]+)', text, re.M):
                fq = m.group(1)
                imports[fq.split('.')[-1]] = fq
            for i, line in enumerate(lines, 1):
                if line.strip().startswith('import') or line.strip().startswith('//'):
                    continue
                hits = []
                # Class.MEMBER / pkg.Class.member / Outer.Inner.member
                for m in re.finditer(r'\b((?:[a-z]\w*\.)*(?:[A-Z]\w*\.)+)(\w+)', line):
                    chain = m.group(1)[:-1]
                    member = m.group(2)
                    first = chain.split('.')[0]
                    fq = chain if chain.startswith('android.') else (
                        imports[first] + chain[len(first):] if first in imports else None)
                    if not fq or fq not in classes:
                        continue
                    since, members = classes[fq]
                    if since > MIN:
                        hits.append(f'{fq} (class API {since})')
                    s = members.get(member)
                    if s and s > MIN:
                        hits.append(f'{fq}.{member} (API {s})')
                # constructors / class refs of new classes: Foo(...) or Foo.Builder
                for m in re.finditer(r'\b([A-Z]\w*)\b', line):
                    fq = imports.get(m.group(1))
                    if fq in classes and classes[fq][0] > MIN:
                        hits.append(f'{fq} (class API {classes[fq][0]})')
                # instance calls/properties on imported android classes' members (heuristic)
                for m in re.finditer(r'\.(\w+)\b', line):
                    name = m.group(1)
                    for simple, fq in imports.items():
                        if fq in classes and fq.startswith('android.'):
                            s = classes[fq][1].get(name)
                            if s and s > MIN and simple not in line.split('.' + name)[0][-40:]:
                                hits.append(f'?{fq}#{name} (API {s})')
                if hits:
                    found += 1
                    g = ' (guarded?)' if 'SDK_INT' in line else ''
                    print(f'{path}:{i}{g}: ' + '; '.join(sorted(set(hits))))
print(f'{found} lines with APIs newer than {MIN}')
