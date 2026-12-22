#!/usr/bin/env python3
"""Образцы офисных книг для тестов плеера: ru.fodt -> LibreOffice -> ru.docx, ru.odt, ru.rtf, ru.doc и те же с паролем "парус".
Запуск: python3 tools/book_samples.py (нужны soffice, python3-uno, Pillow). Пишет в app/src/test/resources/book/."""
import base64, io, os, subprocess, sys, tempfile, time
from pathlib import Path
import uno
from com.sun.star.beans import PropertyValue
from PIL import Image, ImageDraw

OUT = Path(__file__).resolve().parent.parent / "app/src/test/resources/book"

def pic(text, color, fmt, size=(160, 96)):
    im = Image.new("RGB", size, color); ImageDraw.Draw(im).text((8, 8), text, fill="black")
    b = io.BytesIO(); im.save(b, fmt); return base64.b64encode(b.getvalue()).decode()

def frame(name, data, anchor="paragraph", alt=""):
    d = f"<svg:title>{alt}</svg:title><svg:desc>Описание: {alt}</svg:desc>" if alt else ""
    wrap = "Float" if anchor == "paragraph" else "Inline"
    return (f'<draw:frame draw:style-name="{wrap}" draw:name="{name}" text:anchor-type="{anchor}" svg:width="4cm" svg:height="2.4cm">'
            f"<draw:image><office:binary-data>{data}</office:binary-data></draw:image>{d}</draw:frame>")

def note(i, text, cls="footnote"):
    return (f'<text:note text:id="{cls}{i}" text:note-class="{cls}"><text:note-citation>{i}</text:note-citation>'
            f"<text:note-body><text:p>{text}</text:p></text:note-body></text:note>")

P = lambda t, s="Standard": f'<text:p text:style-name="{s}">{t}</text:p>'
H = lambda t, l=1: f'<text:h text:style-name="Heading_20_{l}" text:outline-level="{l}">{t}</text:h>'
S = lambda t, s: f'<text:span text:style-name="{s}">{t}</text:span>'
LI = lambda t: f"<text:list-item>{t}</text:list-item>"

body = (
    '<text:tracked-changes><text:changed-region text:id="d1"><text:deletion><office:change-info><dc:creator>Р</dc:creator>'
    "<dc:date>2026-12-22T00:00:00</dc:date></office:change-info><text:p>УДАЛЕНО</text:p></text:deletion></text:changed-region></text:tracked-changes>"
    + P("Парус", "Title") + H("Глава первая")
    + P("Белеет парус одинокий" + note(1, "Сноска первая: стихотворение М. Ю. Лермонтова, 1832 год.") + " в тумане моря голубом. Это "
        + S("жирное", "B") + " слово и " + S("курсив", "I") + ", мяг\u00adкий перенос, во\u2011первых, H" + S("2", "Sub") + "O.")
    + P("До правки <text:change text:change-id=\"d1\"/>после правки." + S("СКРЫТО", "Hid")
        + "<office:annotation><dc:creator>Р</dc:creator><dc:date>2026-12-22T00:00:00</dc:date><text:p>КОММЕНТАРИЙ</text:p></office:annotation>")
    + P("Белеет парус одинокий<text:line-break/>В тумане моря голубом!..<text:line-break/>Что ищет он в стране далёкой?<text:line-break/>Что кинул он в краю родном?")
    + P("Абзац с плавающей картинкой." + frame("Рис1", pic("BLOCK", "lightblue", "PNG"), alt="Карта острова"))
    + P("Строка с " + frame("Мелкая", pic("i", "yellow", "PNG", (16, 16)), "as-char") + " картинкой внутри.")
    + P(frame("Рис2", pic("JPEG", "orange", "JPEG"), "as-char", alt="Лодка у берега"))
    + H("Раздел о таблицах", 2)
    + '<table:table table:name="T1"><table:table-column table:number-columns-repeated="2"/>'
    + "".join("<table:table-row>" + "".join(f'<table:table-cell office:value-type="string">{P(c)}</table:table-cell>' for c in r) + "</table:table-row>"
              for r in (("Имя", "Возраст"), ("Иван", "30 лет"), ("Мария", "25 лет"))) + "</table:table>"
    + P("После таблицы" + note(1, "Примечание в конце книги.", "endnote") + ".")
    + H("Глава вторая")
    + '<text:list text:style-name="Num">' + LI(P("Первый пункт")) + LI(P("Второй пункт") + "<text:list>" + LI(P("Вложенный раз")) + LI(P("Вложенный два")) + "</text:list>") + LI(P("Третий пункт")) + "</text:list>"
    + '<text:list text:style-name="Bul">' + LI(P("Пункт с точкой")) + "</text:list>"
    + P("Вторая сноска" + note(2, "Вторая сноска, второй текст.") + " в конце. Год " + '<text:a xlink:type="simple" xlink:href="https://ru.wikisource.org/">1832</text:a>.')
)

NS = " ".join(f'xmlns:{p}="urn:oasis:names:tc:opendocument:xmlns:{u}:1.0"' for p, u in dict(
    office="office", style="style", text="text", table="table", draw="drawing", fo="xsl-fo-compatible", svg="svg-compatible", meta="meta").items())
heads = "".join(f'<style:style style:name="Heading_20_{l}" style:display-name="Heading {l}" style:family="paragraph" style:default-outline-level="{l}">'
                f'<style:text-properties fo:font-weight="bold"/></style:style>' for l in (1, 2))
styles = ('<office:styles><style:style style:name="Standard" style:family="paragraph"/><style:style style:name="Title" style:family="paragraph" style:parent-style-name="Standard"/>'
          + heads + "</office:styles>")
auto = ("<office:automatic-styles>"
        '<style:style style:name="B" style:family="text"><style:text-properties fo:font-weight="bold"/></style:style>'
        '<style:style style:name="I" style:family="text"><style:text-properties fo:font-style="italic"/></style:style>'
        '<style:style style:name="Sub" style:family="text"><style:text-properties style:text-position="sub 58%"/></style:style>'
        '<style:style style:name="Hid" style:family="text"><style:text-properties text:display="none"/></style:style>'
        '<style:style style:name="Float" style:family="graphic"><style:graphic-properties style:wrap="parallel" style:horizontal-pos="right" style:horizontal-rel="paragraph"/></style:style>'
        '<style:style style:name="Inline" style:family="graphic"/>'
        '<text:list-style style:name="Num"><text:list-level-style-number text:level="1" style:num-suffix="." style:num-format="1"/>'
        '<text:list-level-style-number text:level="2" style:num-suffix=")" style:num-format="a"/></text:list-style>'
        '<text:list-style style:name="Bul"><text:list-level-style-bullet text:level="1" text:bullet-char="•"/></text:list-style>'
        '<style:page-layout style:name="PL"><style:page-layout-properties fo:page-width="21cm" fo:page-height="29.7cm"/><style:header-style/><style:footer-style/></style:page-layout>'
        "</office:automatic-styles>")
master = ('<office:master-styles><style:master-page style:name="Standard" style:page-layout-name="PL"><style:header><text:p>КОЛОНТИТУЛ</text:p></style:header>'
          "<style:footer><text:p>НИЖНИЙ</text:p></style:footer></style:master-page></office:master-styles>")
fodt = (f'<?xml version="1.0" encoding="UTF-8"?><office:document {NS} xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:xlink="http://www.w3.org/1999/xlink" office:version="1.2" office:mimetype="application/vnd.oasis.opendocument.text">'
        "<office:meta><dc:title>Парус</dc:title><meta:initial-creator>М. Ю. Лермонтов</meta:initial-creator><dc:creator>М. Ю. Лермонтов</dc:creator><dc:language>ru</dc:language></office:meta>"
        f"{styles}{auto}{master}<office:body><office:text>{body}</office:text></office:body></office:document>")

def props(**kw): return tuple(PropertyValue(Name=k, Value=v) for k, v in kw.items())

with tempfile.TemporaryDirectory() as tmp:
    src = Path(tmp) / "ru.fodt"; src.write_text(fodt, encoding="utf-8")
    pipe = f"ruvoice{os.getpid()}"
    office = subprocess.Popen(["soffice", f"-env:UserInstallation=file://{tmp}/lo", "--headless", "--norestore", f"--accept=pipe,name={pipe};urp;"])
    try:
        local = uno.getComponentContext(); resolver = local.ServiceManager.createInstanceWithContext("com.sun.star.bridge.UnoUrlResolver", local)
        for _ in range(60):
            try: ctx = resolver.resolve(f"uno:pipe,name={pipe};urp;StarOffice.ComponentContext"); break
            except Exception: time.sleep(1)
        else: sys.exit("soffice не ответил")
        desktop = ctx.ServiceManager.createInstanceWithContext("com.sun.star.frame.Desktop", ctx)
        doc = desktop.loadComponentFromURL(src.as_uri(), "_blank", 0, props(Hidden=True))
        OUT.mkdir(parents=True, exist_ok=True)
        for ext, flt in (("docx", "MS Word 2007 XML"), ("odt", "writer8"), ("rtf", "Rich Text Format"), ("doc", "MS Word 97")):
            doc.storeToURL((OUT / f"ru.{ext}").as_uri(), props(FilterName=flt))
            if ext != "rtf": doc.storeToURL((OUT / f"ru-pass.{ext}").as_uri(), props(FilterName=flt, Password="парус"))
        doc.close(True)
        try: desktop.terminate()
        except Exception: pass
        office.wait(30)
    finally:
        if office.poll() is None: office.kill()
