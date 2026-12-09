"""生成 eval_v2 用的独立语料（不改动 02-tuning）。

产物在 tools/data/eval_v2/fixtures/：
  L01/L02  两份同名、近重复的「场馆运营手册」（2026 版 / 2024 版）→ 考同名消歧
  L03      消防检查记录（干扰项）
  B01      属于 eval-B 的内部审计报告 → 考账号隔离
  F01      布展流程培训 PPTX（5 页）→ 考多格式解析与页码定位
  F02      器材清单 XLSX → 考表格解析
  F03      夏季开放时间通知 HTML

TXT 用 \\f 分页，解析层会按页切分，因此页码断言是真页码。

    python tools/make_eval_fixtures.py [--force]
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
OUT = HERE / "data" / "eval_v2" / "fixtures"


def page(*lines: str) -> str:
    return "\n".join(lines)


L01_PAGES = [
    page(
        "场馆运营手册（2026 版）",
        "",
        "1. 本手册适用于市文化中心场馆的日常运营。",
        "2. 场馆运营由运营部统一负责，各小组按排班执行。",
        "3. 手册每年修订一次，修订记录见附则。",
        "4. 遇重大活动，运营部可临时调整开放安排。",
        "5. 所有工作人员须在首次上岗前完成培训。",
        "6. 本手册自 2026 年 1 月 1 日起施行。",
    ),
    page(
        "第二章 开放时间",
        "",
        "1. 开馆时间为每日 09:00。",
        "2. 闭馆时间为每日 21:30。",
        "3. 节假日开放时间另行公告。",
        "4. 闭馆前 30 分钟停止入场。",
        "5. 团体参观须提前三个工作日预约。",
        "6. 夜间布展须在闭馆后 22:00 前完成。",
    ),
    page(
        "第三章 布展规范",
        "",
        "1. 布展通道限宽 1.2 米，任何展具不得占用。",
        "2. 展位电源由场馆统一提供，禁止私拉电线。",
        "3. 明火、易燃品一律禁止入场。",
        "4. 高空作业须两人以上并佩戴安全绳。",
        "5. 布展完成后由运营部验收。",
        "6. 撤展须在闭馆后进行，次日 08:00 前清空。",
    ),
    page(
        "第四章 设备借用",
        "",
        "1. 录音笔、投影仪等设备在器材室借用。",
        "2. 借用人须出示工牌并填写借用确认单。",
        "3. 单次借用不超过 7 天。",
        "4. 逾期未还暂停借用资格一个月。",
        "5. 设备损坏按原价赔偿。",
        "6. 借用记录每月归档一次。",
    ),
    page(
        "第五章 消防安全",
        "",
        "1. 消防通道宽度不得小于 1.5 米。",
        "2. 灭火器每月检查一次，记录留存两年。",
        "3. 疏散指示标志每季度校验。",
        "4. 发现隐患立即上报安保组。",
        "5. 每半年组织一次消防演练。",
        "6. 演练记录与整改结果一并归档。",
    ),
    page(
        "第六章 值班交接",
        "",
        "1. 值班分为早班 08:30-16:00 与晚班 15:30-22:00。",
        "2. 交接须当面完成，并在交接本签字。",
        "3. 交接内容包括钥匙、设备、遗留事项。",
        "4. 未完成交接不得离岗。",
        "5. 交接异常当日上报值班主管。",
        "6. 交接记录保存一年。",
    ),
    page(
        "第七章 票务",
        "",
        "1. 普通票 30 元，学生票 15 元。",
        "2. 团体票 20 人以上八折。",
        "3. 退票须在参观日前一天 17:00 前办理。",
        "4. 票务系统故障时启用手工登记。",
        "5. 每日票款当日结清并存入专用账户。",
        "6. 票务数据每月核对一次。",
    ),
    page(
        "第八章 附则",
        "",
        "1. 本手册由运营部负责解释。",
        "2. 修订须经场馆负责人批准。",
        "3. 旧版手册自新版施行之日起废止。",
        "4. 手册电子版存放于资料库，编号 OPS-2026。",
        "5. 咨询电话 021-5550-0100。",
        "6. 本手册自 2026 年 1 月 1 日起施行。",
    ),
]

L02_PAGES = [
    page(
        "场馆运营手册（2024 版）",
        "",
        "1. 本手册适用于市文化中心场馆的日常运营。",
        "2. 场馆运营由运营部统一负责。",
        "3. 手册每两年修订一次。",
        "4. 所有工作人员须在首次上岗前完成培训。",
        "5. 本手册自 2024 年 1 月 1 日起施行。",
    ),
    page(
        "第二章 开放时间",
        "",
        "1. 开馆时间为每日 09:00。",
        "2. 闭馆时间为每日 22:00。",
        "3. 节假日开放时间另行公告。",
        "4. 闭馆前 30 分钟停止入场。",
        "5. 团体参观须提前三个工作日预约。",
    ),
    page(
        "第三章 布展规范",
        "",
        "1. 布展通道限宽 1.0 米，任何展具不得占用。",
        "2. 展位电源由场馆统一提供，禁止私拉电线。",
        "3. 明火、易燃品一律禁止入场。",
        "4. 布展完成后由运营部验收。",
        "5. 撤展须在闭馆后进行。",
    ),
    page(
        "第四章 设备借用",
        "",
        "1. 录音笔、投影仪等设备在器材室借用。",
        "2. 借用人须填写借用确认单。",
        "3. 单次借用不超过 3 天。",
        "4. 设备损坏按原价赔偿。",
    ),
    page(
        "第五章 票务",
        "",
        "1. 普通票 25 元，学生票 12 元。",
        "2. 团体票 20 人以上八折。",
        "3. 退票须在参观日前一天 17:00 前办理。",
        "4. 票务数据每月核对一次。",
    ),
    page(
        "第六章 附则",
        "",
        "1. 本手册由运营部负责解释。",
        "2. 旧版手册自新版施行之日起废止。",
        "3. 手册电子版存放于资料库，编号 OPS-2024。",
        "4. 本手册自 2024 年 1 月 1 日起施行。",
    ),
]

L03_PAGES = [
    page(
        "2026 年第一季度消防检查记录",
        "",
        "1. 检查日期 2026-03-12，检查人：安保组。",
        "2. 消防通道宽度实测 1.6 米，符合要求。",
        "3. 灭火器压力正常，共 24 只。",
        "4. 疏散指示标志 18 处，全部有效。",
        "5. 发现隐患 2 项：配电箱遮挡、应急灯故障。",
    ),
    page(
        "整改记录",
        "",
        "1. 配电箱遮挡已于 2026-03-15 整改完成。",
        "2. 应急灯已于 2026-03-18 更换。",
        "3. 复查结果合格。",
        "4. 下次检查计划 2026-06-10。",
    ),
    page(
        "附：检查依据",
        "",
        "1. 依据《场馆运营手册》第五章消防安全条款执行。",
        "2. 消防通道不得小于 1.5 米，本场馆实测 1.6 米。",
        "3. 演练记录另册归档。",
    ),
]

B01_PAGES = [
    page(
        "2026 年度内部审计报告（机密）",
        "",
        "1. 审计范围：票务收入、设备采购、合同履约。",
        "2. 审计结论：票务收入账实相符，未发现重大差错。",
        "3. 设备采购存在 2 笔超预算，已要求补充说明。",
        "4. 本报告仅限审计委员会成员查阅。",
    ),
]


def write_text(path: Path, pages: list[str]) -> None:
    path.write_text("\f".join(pages) + "\n", encoding="utf-8")


def make_pptx(path: Path) -> None:
    from pptx import Presentation  # type: ignore
    from pptx.util import Inches, Pt  # type: ignore

    prs = Presentation()
    slides = [
        ("布展流程培训", "运营部 · 2026 年"),
        ("第一步：预约布展时间", "1. 在运营系统提交布展日期。\n2. 提前 3 个工作日预约。"),
        ("第二步：提交展具清单", "1. 展具清单与用电申请一并提交。\n2. 用电申请须提前 5 个工作日提交。"),
        ("第三步：现场验收", "1. 运营部现场验收。\n2. 验收通过后领取布展证。"),
        ("撤展要求", "1. 撤展须在闭馆后进行。\n2. 次日 08:00 前清空展位。"),
    ]
    for title, body in slides:
        slide = prs.slides.add_slide(prs.slide_layouts[1])
        slide.shapes.title.text = title
        frame = slide.placeholders[1].text_frame
        frame.text = body
        for para in frame.paragraphs:
            for run in para.runs:
                run.font.size = Pt(20)
        slide.shapes.title.left = Inches(0.8)
        slide.shapes.title.top = Inches(0.6)
    prs.save(str(path))


def make_xlsx(path: Path) -> None:
    from openpyxl import Workbook  # type: ignore

    wb = Workbook()
    ws = wb.active
    ws.title = "器材清单"
    ws.append(["器材名称", "数量", "存放位置", "负责人"])
    ws.append(["录音笔", 12, "器材室", "王敏"])
    ws.append(["投影仪", 4, "器材室", "王敏"])
    ws.append(["对讲机", 20, "安保室", "李强"])
    ws.append(["警戒带", 8, "安保室", "李强"])
    ws2 = wb.create_sheet("借用规则")
    ws2.append(["规则", "说明"])
    ws2.append(["单次借用", "不超过 7 天"])
    ws2.append(["逾期", "暂停借用资格一个月"])
    wb.save(str(path))


HTML = """<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><title>夏季开放时间通知</title>
<style>body{font-family:sans-serif}</style></head>
<body>
  <h1>夏季开放时间调整通知</h1>
  <p>为配合暑期活动，<strong>2026 年 7 月 1 日至 8 月 31 日</strong>期间，场馆闭馆时间延长至 <strong>22:00</strong>。</p>
  <p>开馆时间仍为 09:00，闭馆前 30 分钟停止入场。</p>
  <ul><li>团体预约不受影响。</li><li>夜间布展须在 23:00 前完成。</li></ul>
  <p>本通知自 2026 年 6 月 20 日起生效。</p>
</body></html>
"""


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--force", action="store_true")
    args = parser.parse_args()

    if OUT.exists() and not args.force:
        existing = list(OUT.iterdir())
        if existing:
            print(f"已存在 {len(existing)} 个文件，跳过（--force 重新生成）")
            return 0
    OUT.mkdir(parents=True, exist_ok=True)

    write_text(OUT / "L01_venue_manual_2026.txt", L01_PAGES)
    write_text(OUT / "L02_venue_manual_2024.txt", L02_PAGES)
    write_text(OUT / "L03_fire_inspection_2026.txt", L03_PAGES)
    write_text(OUT / "B01_internal_audit.txt", B01_PAGES)
    (OUT / "F03_summer_notice.html").write_text(HTML, encoding="utf-8")
    make_pptx(OUT / "F01_exhibition_training.pptx")
    make_xlsx(OUT / "F02_equipment_list.xlsx")

    for f in sorted(OUT.iterdir()):
        print(f"  {f.name:<34}{f.stat().st_size:>8} bytes")
    print(f"\n共 {len(list(OUT.iterdir()))} 个文件 -> {OUT}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
