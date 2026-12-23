#!/usr/bin/env python3
"""Чем чтение книг одной версии отличается от другой: те же абзацы через полный разбор обеих, отличия группами.

  python3 tools/compare_versions.py v1.1.7 HEAD                  300 книг, минута-полторы, отчет в ../tmp/compare
  python3 tools/compare_versions.py v1.1.7 HEAD --books 4500 --paras 100   вся библиотека, частями по 300; прерванное продолжается
  python3 tools/compare_versions.py --check                      проверка группировки

Первый раз версия собирается (минуты: своя копия git, очередь gradle), потом берется готовая. Сравнивается то, что уходит в модель, без звука,
с настройками только что поставленного приложения. Омографы и ударения решают настоящие нейросети; .ptl не в git, поэтому у обеих версий берутся
из этой копии, другие - --models-old и --models-new. В отчете и рядом с ним куски книг: в git не класть."""
import argparse, collections, difflib, hashlib, inspect, json, os, random, re, shutil, subprocess, sys, threading, time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RUVOICE = Path(subprocess.run(["git", "-C", str(ROOT), "rev-parse", "--path-format=absolute", "--git-common-dir"], capture_output=True, text=True, check=True).stdout.strip()).parent.parent
INIT = """
allprojects { p -> afterEvaluate { if (p.path == ':app') p.tasks.register('compareClasspath') {
  dependsOn { p.tasks.named('testFullDebugUnitTest').get().classpath }
  doLast { new File(System.getenv('COMPARE_CP')).text = p.tasks.named('testFullDebugUnitTest').get().classpath.files.findAll { it.exists() }.join('\\n') }
} } }
"""


def git(*a): return subprocess.run(["git", "-C", str(ROOT), *a], check=True, capture_output=True, text=True).stdout.strip()


def build(sha, work):
    """Классы и таблицы версии: собираются один раз в своей временной копии, копия сразу убирается."""
    out = work / "build" / sha
    probe = Path(__file__).with_name("compare_probe.kt"); stamp = hashlib.md5(probe.read_bytes()).hexdigest()
    cp = out / "classpath.txt"
    if cp.exists() and (out / "probe").read_text() == stamp and all(Path(l).exists() for l in cp.read_text().split("\n")): return out
    shutil.rmtree(out, ignore_errors=True); out.mkdir(parents=True)
    tree = work / f"tree-{sha[:12]}"
    git("worktree", "add", "--detach", "--force", str(tree), sha)
    try:
        app = tree / "app"
        for d in ("java", "resources"): shutil.rmtree(app / "src/test" / d, ignore_errors=True)
        (app / "src/test/java").mkdir(parents=True); shutil.copy(probe, app / "src/test/java/CompareProbe.kt")
        (app / "libs").mkdir(exist_ok=True)   # AAR не в git: нужен только чтобы собралось
        for f in (ROOT / "app/libs").glob("*.aar"): shutil.copy(f, app / "libs")
        (work / "compare.init.gradle").write_text(INIT)
        gw = os.environ.get("RUVOICE_GW", "flock /tmp/ruvoice-gradle.lock nice -n 19 ./gradlew -q --max-workers=1").split()
        env = {**os.environ, "COMPARE_CP": str(out / "cp.raw")}; env.setdefault("ANDROID_HOME", str(Path.home() / "android-sdk"))
        subprocess.run([*gw, "--init-script", str(work / "compare.init.gradle"), ":app:compareClasspath"], cwd=tree, env=env, check=True)
        lines = []
        for i, p in enumerate((out / "cp.raw").read_text().split("\n")):   # свое - к себе, остальное лежит в кеше gradle
            if p.startswith(str(tree)):
                to = out / f"cp{i}{Path(p).suffix}"
                shutil.copytree(p, to) if os.path.isdir(p) else shutil.copy(p, to); p = str(to)
            lines.append(p)
        shutil.copytree(app / "src/main/assets", out / "assets")
        (out / "probe").write_text(stamp); cp.write_text("\n".join(lines))
    finally: git("worktree", "remove", "--force", str(tree))
    return out


class Models:
    """Акцентор и омографы: те же файлы, что на телефоне, через torch."""
    def __init__(self, d):
        self.files = {n: Path(d) / f"{n}.ptl" for n in ("accentor", "homo")}
        self.md5 = {n: hashlib.md5(p.read_bytes()).hexdigest() for n, p in self.files.items()}
        self.net = {}; self.seen = {}; self.lock = threading.Lock()

    def ask(self, q):
        with self.lock:
            if q not in self.seen: self.seen[q] = self.forward(*q.split("\t", 1))
            return self.seen[q]

    def forward(self, kind, body):
        import torch
        from torch.jit.mobile import _load_for_lite_interpreter
        name = "accentor" if kind == "A" else "homo"
        if name not in self.net: torch.set_num_threads(4); self.net[name] = _load_for_lite_interpreter(str(self.files[name]))
        rows = lambda t: ";".join(" ".join(f"{x:.5f}" for x in r) for r in t.tolist())
        with torch.no_grad():
            if kind == "A": return "|".join(rows(torch.softmax(t, 1)) for t in self.net[name](body.split("\1")))
            ids, starts, ends = body.split("|"); ids = [[int(x) for x in r.split()] for r in ids.split(";")]
            n = max(map(len, ids)); num = lambda s: torch.tensor([int(x) for x in s.split()])
            return rows(torch.sigmoid(self.net[name](torch.tensor([r + [0] * (n - len(r)) for r in ids]), num(starts), num(ends))).reshape(1, -1))


def run(built, src, dst, mode, models, threads):
    home = dst.with_suffix(".home"); shutil.rmtree(home, ignore_errors=True); home.mkdir()
    # hashCode=2: порядок enum в HashSet иначе свой в каждом запуске, и до 14bea3f8 от него зависел падеж «св. отцов»
    cmd = ["nice", "-n", "19", "java", "-Xmx1200m", "-XX:+UnlockExperimentalVMOptions", "-XX:hashCode=2", "-cp", ":".join((built / "classpath.txt").read_text().split("\n")),
           "ru.kost.ruvoice.CompareProbeKt", str(built / "assets"), str(home), str(src), str(dst), str(threads), mode]
    p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
    for q in p.stdout: p.stdin.write(models.ask(q.rstrip("\n")) + "\n"); p.stdin.flush()
    if p.wait(): sys.exit(f"разбор упал: {built.name}")
    shutil.rmtree(home)
    return dict(l.rstrip("\n").split("\t", 1) for l in open(dst, encoding="utf-8", newline="\n"))


# ---- выборка ----
RARE = re.compile(r"\d|[A-Za-z№%]|(?<![а-яё])[а-яё]{1,4}\.\s*[а-яё]")
def pick(lib, seed, first, count, paras):
    """Книги с номера first по постоянному порядку от зерна: добавленная в папку книга остальных не сдвигает. До половины абзацев
    книги - с числами, латиницей и сокращениями: в простой выборке их почти нет, а ломаются чаще всего они."""
    names = sorted((f.name for f in lib.glob("*.txt")), key=lambda n: hashlib.sha1(f"{seed}/{n}".encode()).digest())[first:first + count]
    for n in names:
        ps = []
        for l in (lib / n).read_text("utf-8", "replace").split("\n"):
            l = re.sub(r"[\t\r\x01\x02]", " ", l).strip()
            while len(l) > 3000: k = l.rfind(". ", 0, 3000) + 1 or 3000; ps.append(l[:k]); l = l[k:].strip()   # бывает и книга одной строкой
            if l: ps.append(l)
        if paras and len(ps) > paras:
            order = random.Random(f"{seed}/{n}").sample(range(len(ps)), len(ps)); rare = [i for i in order if RARE.search(ps[i])][:paras // 2]
            ps = [ps[i] for i in sorted(rare + [i for i in order if i not in set(rare)][:paras - len(rare)])]
        yield n, ps


# ---- сравнение ----
WORD = re.compile(r"[а-яёіїєґўѣѳѵa-z0-9+\u0301\u00ad]+", re.I)
ROMAN = re.compile(r"(?<![A-Za-zА-Яа-яё])[IVXLCХІ]+(?![A-Za-zА-Яа-яё])")
def plain(w): return re.sub(r"([аеёиоуыэюя])\1$", r"\1", re.sub("[+\u0301\u00ad]", "", w).lower())   # «даа.» - то же «да»: сдвоенная гласная в конце куска (Stress.stretchShort)
def key(w): return re.sub("ъ$", "", plain(w)).replace("ё", "е")


def words(text):
    """[(слово, знаки после него)]; конец куска - «|пауза»."""
    out = [["", ""]]
    for seg in text.split("\1"):
        f = seg.split("\2")
        if len(f) < 6: out.append([f[0], ""]); continue
        last = 0
        for m in WORD.finditer(f[5]):
            if not key(m[0]): continue
            out[-1][1] += f[5][last:m.start()]; out.append([m[0], ""]); last = m.end()
        out[-1][1] += f[5][last:] + "|" + f[0] + " "
    return [(w, re.sub(r"\s+", " ", a).strip()) for w, a in out]


def tone(text): return [(f[1], f[4]) for f in (s.split("\2") for s in text.split("\1")) if len(f) > 5]
def show(ws): return " ".join(w + a for w, a in ws).strip()


def compare(src, was, now, homos):
    """Места, где чтение абзаца стало другим: {kind, group, src, was, now, lost, neg}."""
    a, b = words(was), words(now); s = [(m.start(), m.end(), key(m[0])) for m in WORD.finditer(src) if key(m[0])]
    ka, kb, ks = [key(w) for w, _ in a], [key(w) for w, _ in b], [k for _, _, k in s]
    blocks = lambda x, y: difflib.SequenceMatcher(None, x, y, autojunk=False).get_matching_blocks()
    at = [{m.b + i: m.a + i for m in blocks(ks, k) for i in range(m.size)} for k in (ka, kb)]   # слово чтения -> слово текста

    def span(i1, i2, j1, j2):
        """Кусок текста, из которого получились слова a[i1:i2] и b[j1:j2], с соседним словом справа (at) и слева."""
        lo = max([v for k, v in at[0].items() if k < i1] + [v for k, v in at[1].items() if k < j1] + [-1])
        hi = min([v for k, v in at[0].items() if k >= i2] + [v for k, v in at[1].items() if k >= j2] + [len(s)])
        return lo, max(hi, lo + 1)
    def piece(lo, hi): return src[s[lo][1] if lo >= 0 else 0: s[hi][0] if hi < len(s) else len(src)]

    res, spans = [], []
    for op, i1, i2, j1, j2 in difflib.SequenceMatcher(None, ka, kb, autojunk=False).get_opcodes():
        if op == "equal":
            for i, j in zip(range(i1, i2), range(j1, j2)):
                (wa, pa), (wb, pb) = a[i], b[j]; lo, hi = span(i + 1, i + 1, j + 1, j + 1)
                if plain(wa) != plain(wb) or wa.find("+") != wb.find("+"):
                    kind = "написание" if plain(wa) != plain(wb) else "омограф" if ka[i] in homos else "ударение"
                    res.append(dict(kind=kind, group=f"{wa.lower()} -> {wb.lower()}", src=near(src, s, at[1].get(j, lo) - 1, at[1].get(j, lo) + 1), was=wa, now=wb))
                if pa != pb and (i + 1 < i2 or i2 == len(a)):   # у края замены знаки покажет сама замена
                    raw = piece(lo, hi); prev = src[s[lo][0]:s[lo][1]] if lo >= 0 else ""
                    raw = raw.strip() or "пробел"; cut = "|" in pb; low = hi < len(s) and src[s[hi][0]].islower()
                    if cut != ("|" in pa): kind = "деление на фразы"; group = edge(prev, raw, low) + (": теперь здесь конец фразы" if cut else ": фраза здесь больше не кончается")
                    else: kind = "пауза или знак"; group = f"{raw}: {pa or 'слитно'} -> {pb or 'слитно'}"
                    res.append(dict(kind=kind, group=group, src=near(src, s, lo, hi), was=show(a[max(0, i - 1):i + 2]), now=show(b[max(0, j - 1):j + 2])))
            continue
        lo, hi = span(i1, i2, j1, j2)
        if spans and spans[-1][4] > lo + 1:   # та же запись дала два отличия подряд («1917» -> слова через одно)
            i1, j1, lo = spans[-1][0], spans[-1][2], spans[-1][3]; spans.pop()
        spans.append((i1, i2, j1, lo, hi, j2))
    for i1, i2, j1, lo, hi, j2 in spans:
        raw = piece(lo, hi).strip().lstrip(" .,;:!?…—–-«»\"()*").rstrip(" ,;:!?…—–-«»\"(*"); old, new = ka[i1:i2], kb[j1:j2]
        flat = lambda ws: "".join(ws).replace("э", "е")
        glued = flat(old) == flat(new); spaced = re.search(r"(?<!\w)[а-яё]( [а-яё]){3}", raw, re.I)   # разрядка: «К и т о»
        same = lambda k, ws: k in ws or any(w.startswith(k) or len(k) > 3 and w[:4] == k[:4] for w in ws)   # и другая форма слова
        lost = [] if glued or spaced else [k for b, e, k in s[lo + 1:hi] if re.fullmatch("[а-я]+", k) and k in old and not same(k, new) and not (len(k) == 1 and src[e:e + 1] == ".")]
        kind = ("слитно или раздельно" if glued or spaced else "число" if re.search(r"\d", raw) or ROMAN.search(raw) else "сокращение" if re.search(r"[А-Яа-яё]{1,7}\.", raw) or re.search("[А-ЯЁ]{2,}", raw)
                else "знак или латиница" if re.search(r"[^\sа-яёА-ЯЁ,.!?…:;«»()\"-]", raw) else "слово")
        neg = [x for x in ("не", "ни") if old.count(x) != new.count(x)]
        # группа - какие слова сменились какими; одни формы слов - как написано в книге, числа без цифр
        gone, came = [w for w in old if not same(w, new)], [w for w in new if not same(w, old) and not any(w.startswith(k) for k in old)]
        shape = re.sub(r"\s+", " ", re.sub(r"\d+", "#", ROMAN.sub("R", raw))).lower()
        group = "разрядка пробелами" if spaced else f"{' '.join(gone) or 'ничего'} -> {' '.join(came) or 'ничего'}" if not glued and 0 < len(gone) + len(came) < 8 else shape if len(shape) < 40 else shape[:18] + " ... " + shape[-18:]
        res.append(dict(kind=kind, group=group, src=near(src, s, lo, hi), was=show(a[max(1, i1 - 1):i2 + 1]), now=show(b[max(1, j1 - 1):j2 + 1]), lost=lost, neg=neg))
    if not res and tone(was) != tone(now):
        for x, y in zip(tone(was), tone(now)):
            if x != y: res.append(dict(kind="интонация", group=f"{x[0]} -> {y[0]}" if x[0] != y[0] else "выделение слова", src=src[:200], was=" ".join(x), now=" ".join(y)))
    return res


def edge(prev, raw, low):
    """Имя места, где поменялась граница фразы: сокращение, инициал, слипшееся тире, предел длины куска."""
    mark = (prev + raw if raw == "." else raw).split()[-1]
    if re.search("[-–—]$", mark): return "тире без пробела («" + re.sub(r"\w+|[«»\"“”)]", "", mark).replace("—", "-").replace("–", "-")[-3:] + "»)"
    if raw == "." and low: return "точка перед строчной"
    if raw.endswith(","): return "запятая (предел длины куска)"
    if re.search(r"\d-?[А-ЯЁA-Z]\.$|[A-ZА-ЯЁ]-[A-ZА-ЯЁ]\.$", mark): return "код с буквой в конце («5-Б.»)"
    if re.fullmatch(r"\W*([A-ZА-ЯЁ]\W*)?[A-ZА-ЯЁ]\W*", mark): return "инициал"
    return mark.lower().strip("(«\"") if len(mark) < 9 else "другой знак" if not mark[-1:].isalnum() and mark[-1:] != "." else "слово и точка"


def near(src, s, lo, hi):
    """Место в тексте: замена и по три слова вокруг."""
    return re.sub(r"\s+", " ", src[s[max(0, lo - 2)][0] if lo >= 0 else 0: s[min(len(s) - 1, hi + 2)][1] if s else len(src)]).strip()[:220]


# ---- отчет ----
def places(groups, title, out, most, shown=3):
    if not groups: return
    out.append(f"\n### {title}\n")
    for name, hits in groups[:most]:
        out.append(f"- **{name}** - книг {len({h['book'] for h in hits})}, мест {len(hits)}")
        seen = []
        for h in hits:   # непохожие: другая книга и другой текст замены
            if len(seen) < shown and all(h["book"] != x["book"] and h["was"].lower() != x["was"].lower() for x in seen): seen.append(h)
        for h in seen: out.append(f"  - {h['src']}\n    - было: {h['was']}\n    - стало: {h['now']}  _({h['book']})_")
    if len(groups) > most: out.append(f"- и еще групп: {len(groups) - most}, все в файле .jsonl")


def by_group(hits):
    g = collections.defaultdict(list)
    for h in hits: g[h["group"]].append(h)
    return sorted(g.items(), key=lambda x: (-len({h["book"] for h in x[1]}), -len(x[1]), x[0]))


KINDS = ["число", "сокращение", "слово", "слитно или раздельно", "знак или латиница", "омограф", "ударение", "написание", "деление на фразы", "пауза или знак", "интонация"]


def report(names, files, stat, hits, most):
    out = [f"# Чтение: {names[0]} против {names[1]}\n",
           f"Книг {stat['books']}, абзацев {stat['paras']}, прочитаны иначе {stat['changed']}. Мест {len(hits)}. Счет занял {stat['sec']} с.\n", "## Файлы\n", *files, "\n## Виды отличий\n"]
    for k in KINDS:
        h = [x for x in hits if x["kind"] == k]
        if h: out.append(f"- {k}: книг {len({x['book'] for x in h})}, мест {len(h)}, групп {len({x['group'] for x in h})}")
    out.append("\n## Самое опасное")
    places(by_group([h for h in hits if h.get("lost")]), "Пропало слово текста", out, most)
    places(by_group([h for h in hits if h.get("neg")]), "Стало другим число «не» и «ни»", out, most)
    places(by_group([h for h in hits if h["kind"] == "число"]), "Числа", out, most)
    out.append("\n## Остальное")
    for k in KINDS[1:]: places(by_group([h for h in hits if h["kind"] == k and not h.get("lost") and not h.get("neg")]), k.capitalize(), out, most)
    return "\n".join(out) + "\n"


def sources(built, nets):
    """Какие файлы чем кормили: разница в словарях и сетях - тоже отличие версий."""
    md = [{str(p.relative_to(b / "assets")): hashlib.md5(p.read_bytes()).hexdigest()[:8] for p in sorted((b / "assets").rglob("*")) if p.is_file()} for b in built]
    used = [f for f in sorted(set(md[0]) | set(md[1])) if f.startswith(("dicts", "silero/silero_ru.json", "morph", "eyo", "hard", "emoji_ru", "symbols_ru"))]
    out = [f"- {f}: " + (f"одинаковый ({md[0][f]})" if md[0].get(f) == md[1].get(f) else f"РАЗНЫЙ ({md[0].get(f, 'нет')} и {md[1].get(f, 'нет')})") + ", из git своей версии" for f in used]
    for n in ("accentor", "homo"):
        a, b = (m.md5[n] for m in nets)
        out.append(f"- {n}.ptl (не в git): " + (f"одинаковый ({a[:8]})" if a == b else f"РАЗНЫЙ ({a[:8]} и {b[:8]})") + f", старой версии из {nets[0].files[n].parent}" + ("" if nets[0].files[n] == nets[1].files[n] else f", новой из {nets[1].files[n].parent}"))
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("old"); ap.add_argument("new")
    ap.add_argument("--books", type=int, default=300); ap.add_argument("--skip", type=int, default=0, help="с какой книги выборки начать: следующая часть")
    ap.add_argument("--paras", type=int, default=40, help="абзацев из книги, 0 - вся")
    ap.add_argument("--seed", default="ruvoice"); ap.add_argument("--lib", type=Path, default=RUVOICE / "books/lib")
    ap.add_argument("--models-old", type=Path, default=ROOT / "app/src/main/assets/silero"); ap.add_argument("--models-new", type=Path, default=ROOT / "app/src/main/assets/silero")
    ap.add_argument("--work", type=Path, default=RUVOICE / "tmp/compare", help="сборки версий и промежуточное"); ap.add_argument("--out", type=Path)
    ap.add_argument("--threads", type=int, default=6); ap.add_argument("--groups", type=int, default=25, help="групп каждого вида в отчете")
    a = ap.parse_args()
    a.work = a.work.resolve(); a.work.mkdir(parents=True, exist_ok=True)
    shas = [git("rev-parse", v + "^{commit}") for v in (a.old, a.new)]
    built = [build(s, a.work) for s in shas]
    started = time.time()
    nets = [Models(a.models_old), Models(a.models_new)]
    if nets[0].md5 == nets[1].md5: nets[1] = nets[0]   # и ответы общие
    homos = json.loads((built[1] / "assets/silero/silero_ru.json").read_text()); homos = set(homos["homodict"]) | set(homos["phrases"])
    # по 300 книг: готовая часть лежит рядом, прерванный счет ее не повторяет
    of = hashlib.md5(repr([shas, nets[0].md5, nets[1].md5, a.seed, a.paras, str(a.lib), (built[0] / "probe").read_text(), inspect.getsource(pick), RARE.pattern]).encode()).hexdigest()[:8]
    stat = collections.Counter(); hits = []
    for first in range(a.skip, a.skip + a.books, 300):
        done = a.work / f"part-{of}-{first}-{min(300, a.skip + a.books - first)}.json"
        if not done.exists(): done.write_text(json.dumps(part(a, first, min(300, a.skip + a.books - first), built, nets), ensure_ascii=False), "utf-8")
        p = json.loads(done.read_text("utf-8")); stat.update(p["stat"]); now = [dict(h, book=b) for b, src, x, y in p["changed"] for h in compare(src, x, y, homos)]; hits += now
        print(f"книги {first + 1}-{first + p['stat']['books']}: абзацев {p['stat']['paras']}, иначе {p['stat']['changed']}, мест {len(now)}, {p['stat']['sec']} с", flush=True)
        if not p["stat"]["books"]: break
    out = a.out or a.work / f"{a.old}-{a.new}.md".replace("/", "_")
    out.write_text(report((a.old, a.new), sources(built, nets), stat, hits, a.groups), "utf-8")
    out.with_suffix(".jsonl").write_text("".join(json.dumps(h, ensure_ascii=False) + "\n" for h in hits), "utf-8")
    print(f"{out}: книг {stat['books']}, абзацев {stat['paras']}, иначе {stat['changed']}, мест {len(hits)}, {round(time.time() - started)} с")


def part(a, first, count, built, nets):
    started = time.time()
    text = []; books = 0
    for n, ps in pick(a.lib, a.seed, first, count, a.paras): text += [(n, p) for p in ps]; books += 1
    src = a.work / "in.tsv"
    def both(ids, mode):
        src.write_text("".join(f"{i}\t{text[i][1]}\n" for i in ids), "utf-8")
        with ThreadPoolExecutor(2) as two: return list(two.map(lambda i: run(built[i], src, a.work / f"{i}.tsv", mode, nets[i], a.threads), (0, 1)))
    ids = range(len(text))
    if nets[0] is nets[1]:   # одинаковым сетям разные ответы дает только разный вопрос: сперва без сетей, с ними одни отличия
        x, y = both(ids, "digest"); ids = [i for i in ids if x[str(i)] != y[str(i)]]
    x, y = both(ids, "ask"); changed = [i for i in ids if x[str(i)] != y[str(i)]]
    for f in ("in.tsv", "0.tsv", "1.tsv"): (a.work / f).unlink()   # тексты книг
    return dict(stat=dict(books=books, paras=len(text), changed=len(changed), sec=round(time.time() - started)), changed=[(text[i][0].removesuffix(".txt"), text[i][1], x[str(i)], y[str(i)]) for i in changed])


def check():
    """Группировка на выдуманных строках: python3 tools/compare_versions.py --check"""
    say = lambda *cuts: "\1".join("\2".join(["100", "st", "false", "false", "", c]) for c in cuts)
    def one(src, was, now):
        assert not compare(src, was, was, {"замок"}); r = compare(src, was, now, {"замок"}); assert len(r) == 1, r; return r[0]
    h = one("Старый замок пал.", say("ст+арый з+амок п+ал."), say("ст+арый зам+ок п+ал.")); assert (h["kind"], h["group"]) == ("омограф", "з+амок -> зам+ок"), h
    h = one("Ушел в 1917 году.", say("уш+ел в т+ысяча девятьс+от семн+адцать год+у."), say("уш+ел в т+ысяча девятьс+от семн+адцатом год+у.")); assert h["kind"] == "число" and "1917" in h["src"], h
    h = one("Он не пришел домой.", say("+он н+е приш+ел дом+ой."), say("+он приш+ел дом+ой.")); assert h["lost"] == ["не"] and h["neg"] == ["не"], h
    h = one("Думал о нем. Потом ушел.", say("д+умал о н+ем. пот+ом уш+ел."), say("д+умал о н+ем.", "пот+ом уш+ел.")); assert h["group"] == "нем.: теперь здесь конец фразы", h
    h = one("Слово К и т о тут.", say("сл+ово к +и т +о т+ут."), say("сл+ово к+ито т+ут.")); assert h["group"] == "разрядка пробелами" and not h["lost"], h
    assert not compare("Да, да.", say("д+а, д+а."), say("д+а, д+аа."), set())   # сдвоенная гласная - не другое слово
    print("ок")


if __name__ == "__main__": check() if sys.argv[1:] == ["--check"] else main()
