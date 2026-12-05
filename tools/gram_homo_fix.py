#!/usr/bin/env python3
"""Правки gram и homodict в silero_ru.json из tools/gram_homo_fix.txt. Вызывают gram_table.py и export_silero_stress.py
после сборки; отдельно: python3 tools/gram_homo_fix.py — поправить готовый json."""
import json, os

HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.dirname(HERE)
FIX = os.path.join(HERE, 'gram_homo_fix.txt'); JSON = os.path.join(ROOT, 'app/src/main/assets/silero/silero_ru.json')


def apply(d):
    n = 0
    for line in open(FIX, encoding='utf-8'):
        line = line.split('#', 1)[0].strip()
        if not line: continue
        t, rest = line.split(' ', 1)
        table = d['gram' if t == 'g' else 'homodict']
        if rest.endswith(' -'):
            n += table.pop(rest[:-2].strip(), None) is not None; continue
        key, val = (x.strip() for x in rest.split('=', 1))
        table[key] = dict(x.split(':', 1) for x in val.split()) if t == 'g' else [x.strip() for x in val.split('/')]
        n += 1
    return n


if __name__ == '__main__':
    d = json.load(open(JSON, encoding='utf-8'))
    print('правок gram/homodict:', apply(d))
    with open(JSON, 'w', encoding='utf-8') as f: json.dump(d, f, ensure_ascii=False)
