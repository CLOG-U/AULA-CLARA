import re
from dataclasses import dataclass
from io import BytesIO
from math import isfinite
from typing import Any

from openpyxl import Workbook
from openpyxl.formula import Tokenizer
from openpyxl.formula.tokenizer import TokenizerError
from openpyxl.styles import Alignment, Font, PatternFill
from openpyxl.utils import get_column_letter
from pptx import Presentation
from pptx.dml.color import RGBColor
from pptx.enum.text import MSO_AUTO_SIZE
from pptx.util import Inches, Pt


@dataclass(frozen=True)
class Slide:
    title: str
    points: tuple[str, ...]
    notes: str = ""


@dataclass(frozen=True)
class Formula:
    value: str


Cell = str | int | float | bool | None | Formula


@dataclass(frozen=True)
class Sheet:
    name: str
    headers: tuple[str, ...]
    rows: tuple[tuple[Cell, ...], ...]


SHEET_TITLE = re.compile(r"[^\[\]:*?/\\]{1,31}")
INVALID_XML_TEXT = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\ud800-\udfff\ufffe\uffff]")
CELL_REF = re.compile(r"\$?[A-Z]{1,3}\$?[1-9][0-9]{0,6}(?::\$?[A-Z]{1,3}\$?[1-9][0-9]{0,6})?", re.IGNORECASE)
FUNCTIONS = frozenset("SUM AVERAGE MIN MAX COUNT COUNTA IF ROUND ROUNDUP ROUNDDOWN SUMIF COUNTIF MEDIAN ABS AND OR NOT".split())
TOKEN_TYPES = {"OPERATOR-PREFIX", "OPERATOR-INFIX", "OPERATOR-POSTFIX", "PAREN", "WSPACE"}


def checked_text(value: Any, maximum: int, *, empty: bool = False) -> str:
    if not isinstance(value, str) or len(value) > maximum or (not empty and not value.strip()):
        raise ValueError("Invalid Office text")
    if INVALID_XML_TEXT.search(value):
        raise ValueError("Invalid character in Office text")
    return value


def read_slides(data: Any) -> tuple[Slide, ...]:
    if not isinstance(data, list) or not 1 <= len(data) <= 20:
        raise ValueError("Invalid slide count")
    slides = []
    for item in data:
        points = item["points"]
        if not isinstance(points, list) or len(points) > 7:
            raise ValueError("Invalid slide points")
        slides.append(Slide(checked_text(item["title"], 120),
                            tuple(checked_text(point, 200) for point in points),
                            checked_text(item.get("notes", ""), 1_500, empty=True)))
    return tuple(slides)


def checked_formula(value: Any) -> Formula:
    if not isinstance(value, str) or not value.startswith("=") or len(value) > 220:
        raise ValueError("Invalid formula")
    try:
        tokens = Tokenizer(value).items
    except TokenizerError:
        raise ValueError("Invalid formula") from None
    if not tokens:
        raise ValueError("Empty formula")
    for token in tokens:
        if token.type in TOKEN_TYPES or (token.type == "SEP" and token.subtype == "ARG"):
            continue
        if token.type == "FUNC" and (token.subtype == "CLOSE" or token.value[:-1].upper() in FUNCTIONS):
            continue
        if token.type == "OPERAND" and (token.subtype in {"NUMBER", "LOGICAL", "TEXT"}
                                       or (token.subtype == "RANGE" and CELL_REF.fullmatch(token.value))):
            continue
        raise ValueError("Unsupported spreadsheet formula")
    return Formula(value)


def read_cell(value: Any) -> Cell:
    if value is None or type(value) is bool:
        return value
    if type(value) is int and abs(value) < 10**15:
        return value
    if type(value) is float and isfinite(value):
        return value
    if isinstance(value, dict) and set(value) == {"formula"}:
        return checked_formula(value["formula"])
    return checked_text(value, 1_000, empty=True)


def read_sheets(data: Any) -> tuple[Sheet, ...]:
    if not isinstance(data, list) or not 1 <= len(data) <= 8:
        raise ValueError("Invalid sheet count")
    sheets = []
    names = set()
    cell_count = 0
    for item in data:
        name = checked_text(item["name"], 31).strip()
        headers, rows = item["headers"], item["rows"]
        if not SHEET_TITLE.fullmatch(name) or name.startswith("'") or name.endswith("'") or name.casefold() in names:
            raise ValueError("Invalid sheet name")
        if not isinstance(headers, list) or not 1 <= len(headers) <= 32 or not isinstance(rows, list) or len(rows) > 300:
            raise ValueError("Invalid sheet dimensions")
        cell_count += len(headers) * (1 + len(rows))
        if cell_count > 3_200 or any(not isinstance(row, list) or len(row) != len(headers) for row in rows):
            raise ValueError("Invalid sheet rows")
        names.add(name.casefold())
        sheets.append(Sheet(name, tuple(checked_text(header, 100) for header in headers),
                            tuple(tuple(read_cell(value) for value in row) for row in rows)))
    return tuple(sheets)


def file_pptx(title: str, slides: tuple[Slide, ...]) -> tuple[bytes, str]:
    deck = Presentation()
    deck.slide_width = Inches(13.333)
    deck.slide_height = Inches(7.5)
    deck.core_properties.title = title
    preview = []
    for number, item in enumerate(slides, start=1):
        slide = deck.slides.add_slide(deck.slide_layouts[6])
        slide.background.fill.solid()
        slide.background.fill.fore_color.rgb = RGBColor.from_string("F3F8F8")
        title_box = slide.shapes.add_textbox(Inches(0.7), Inches(0.5), Inches(11.9), Inches(1.45)).text_frame
        title_box.word_wrap = True
        title_box.auto_size = MSO_AUTO_SIZE.TEXT_TO_FIT_SHAPE
        heading = title_box.paragraphs[0]
        heading.text = item.title
        heading.font.size = Pt(35)
        heading.font.bold = True
        heading.font.color.rgb = RGBColor.from_string("006F68")
        content = slide.shapes.add_textbox(Inches(0.8), Inches(2.0), Inches(11.6), Inches(4.95)).text_frame
        content.word_wrap = True
        content.auto_size = MSO_AUTO_SIZE.TEXT_TO_FIT_SHAPE
        for index, point in enumerate(item.points):
            paragraph = content.paragraphs[0] if index == 0 else content.add_paragraph()
            paragraph.text = f"•  {point}"
            paragraph.font.size = Pt(21)
            paragraph.font.color.rgb = RGBColor.from_string("16333C")
            paragraph.space_after = Pt(14)
        if item.notes:
            slide.notes_slide.notes_text_frame.text = item.notes
        lines = [f"Diapositiva {number} · {item.title}", *(f"• {p}" for p in item.points)]
        if item.notes:
            lines.append(f"Notas del expositor: {item.notes}")
        preview.append("\n".join(lines))
    output = BytesIO()
    deck.save(output)
    return output.getvalue(), "\n\n".join(preview)


def display_cell(value: Cell) -> str:
    if value is None:
        return ""
    return value.value if isinstance(value, Formula) else str(value)


def file_xlsx(title: str, sheets: tuple[Sheet, ...]) -> tuple[bytes, str]:
    workbook = Workbook()
    workbook.properties.title = title
    workbook.remove(workbook.active)
    preview = []
    for item in sheets:
        sheet = workbook.create_sheet(item.name)
        sheet.freeze_panes = "A2"
        sheet.auto_filter.ref = f"A1:{get_column_letter(len(item.headers))}{len(item.rows) + 1}"
        widths = [len(header) for header in item.headers]
        lines = [f"Hoja · {item.name}"]
        for row_number, values in enumerate((item.headers, *item.rows), start=1):
            for column, value in enumerate(values, start=1):
                cell = sheet.cell(row_number, column, value.value if isinstance(value, Formula) else value)
                if isinstance(value, str):
                    cell.data_type = "s"
                if row_number == 1:
                    cell.fill = PatternFill(fill_type="solid", fgColor="006F68")
                    cell.font = Font(color="FFFFFF", bold=True)
                cell.alignment = Alignment(vertical="top", wrap_text=True)
                widths[column - 1] = max(widths[column - 1], len(display_cell(value)))
            lines.append("  |  ".join(map(display_cell, values)))
        for column, width in enumerate(widths, start=1):
            sheet.column_dimensions[get_column_letter(column)].width = max(11, min(52, width + 3))
        preview.append("\n".join(lines))
    output = BytesIO()
    workbook.save(output)
    return output.getvalue(), "\n\n".join(preview)
