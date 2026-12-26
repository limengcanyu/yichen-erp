#!/usr/bin/env python3
"""M93 浏览器回归用：手写最小 xlsx（不依赖 openpyxl，本机没装）。

用法：python3 m93-make-xlsx.py <输出目录>

生成 4 个文件：
  m93-material-ok.xlsx    5 行合法物料（编码 E2E-IMP-001..005）
  m93-material-bad.xlsx   3 行，分别踩「文件内重复编码」「缺物料名称」「采购价为负」
  m93-material-nocol.xlsx 只有「物料编码」一列 → 文件级错误（缺必需列）
  m93-supplier-ok.xlsx    2 行合法供应商（编码 E2E-IMP-S01/S02）

写的是 SpreadsheetML 最小集：inlineStr 存文本、纯数字存数值，POI 的 XSSFWorkbook 能直接读。
"""
import sys
import zipfile
from pathlib import Path

CONTENT_TYPES = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
<Default Extension="xml" ContentType="application/xml"/>
<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
</Types>"""

ROOT_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

WORKBOOK = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
          xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
<sheets><sheet name="数据" sheetId="1" r:id="rId1"/></sheets>
</workbook>"""

WORKBOOK_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
</Relationships>"""


def esc(text: str) -> str:
    return (text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace('"', "&quot;"))


def col_name(index: int) -> str:
    name = ""
    index += 1
    while index:
        index, rem = divmod(index - 1, 26)
        name = chr(65 + rem) + name
    return name


def cell(ref: str, value) -> str:
    if value is None or value == "":
        return ""
    if isinstance(value, (int, float)):
        return f'<c r="{ref}"><v>{value}</v></c>'
    return f'<c r="{ref}" t="inlineStr"><is><t xml:space="preserve">{esc(str(value))}</t></is></c>'


def write_xlsx(path: Path, rows):
    body = []
    for r, row in enumerate(rows, start=1):
        cells = "".join(cell(f"{col_name(c)}{r}", v) for c, v in enumerate(row))
        body.append(f'<row r="{r}">{cells}</row>')
    sheet = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
             '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
             f'<sheetData>{"".join(body)}</sheetData></worksheet>')
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("[Content_Types].xml", CONTENT_TYPES)
        z.writestr("_rels/.rels", ROOT_RELS)
        z.writestr("xl/workbook.xml", WORKBOOK)
        z.writestr("xl/_rels/workbook.xml.rels", WORKBOOK_RELS)
        z.writestr("xl/worksheets/sheet1.xml", sheet)


MATERIAL_HEADER = ["物料编码", "物料名称", "分类", "规格型号", "单位", "采购价", "销售价",
                   "安全库存", "采购提前期", "保质期", "追踪方式", "默认供应商编码", "备注"]
SUPPLIER_HEADER = ["供应商编码", "供应商名称", "联系人", "电话", "邮箱", "地址", "账期(天)", "备注"]


def main():
    out = Path(sys.argv[1] if len(sys.argv) > 1 else "/tmp")
    out.mkdir(parents=True, exist_ok=True)

    ok = [MATERIAL_HEADER]
    for i in range(1, 6):
        ok.append([f"E2E-IMP-{i:03d}", f"导入测试物料{i}", "标准件", f"规格{i}", "个",
                   1.25 + i, 2.5 + i, 100, 7, None, "按批次", None, "M93 e2e"])
    write_xlsx(out / "m93-material-ok.xlsx", ok)

    bad = [MATERIAL_HEADER,
           ["E2E-IMP-901", "重复编码物料A", None, None, "个"],
           ["E2E-IMP-901", "重复编码物料B", None, None, "个"],
           ["E2E-IMP-902", None, None, None, "个"],
           ["E2E-IMP-903", "负价物料", None, None, "个", -1]]
    write_xlsx(out / "m93-material-bad.xlsx", bad)

    write_xlsx(out / "m93-material-nocol.xlsx",
               [["物料编码", "分类"], ["E2E-IMP-950", "标准件"]])

    write_xlsx(out / "m93-supplier-ok.xlsx",
               [SUPPLIER_HEADER,
                ["E2E-IMP-S01", "导入测试供应商一", "张三", "13800000001",
                 "s01@example.com", "上海市", 30, "M93 e2e"],
                ["E2E-IMP-S02", "导入测试供应商二", "李四", "13800000002",
                 "s02@example.com", "北京市", 45, "M93 e2e"]])

    for f in sorted(out.glob("m93-*.xlsx")):
        print(f"{f} {f.stat().st_size} bytes")


if __name__ == "__main__":
    main()
