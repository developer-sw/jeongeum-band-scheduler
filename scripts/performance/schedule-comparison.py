"""Plot the 31-day read results from two verified report.mjs summaries (ReportLab)."""
import argparse
import json
from pathlib import Path

from reportlab.graphics import renderSVG
from reportlab.graphics.charts.barcharts import VerticalBarChart
from reportlab.graphics.shapes import Drawing, Rect, String
from reportlab.lib import colors


def series(path):
    rows = json.loads(path.read_text(encoding="utf-8"))["summary"]
    return {row["users"]: row for row in rows if row["scenario"] == "read31"}


def chart(canvas, x, title, data):
    canvas.add(String(x, 262, title, fontName="Helvetica-Bold", fontSize=13))
    plot = VerticalBarChart()
    plot.x, plot.y, plot.width, plot.height = x + 34, 69, 290, 170
    plot.data = data
    plot.categoryAxis.categoryNames = ["1", "5", "10", "30"]
    plot.valueAxis.valueMin = 0
    plot.valueAxis.visibleGrid = True
    plot.valueAxis.gridStrokeColor = colors.HexColor("#e5e7eb")
    plot.bars[0].fillColor = colors.HexColor("#65758b")
    plot.bars[1].fillColor = colors.HexColor("#147b70")
    plot.bars.strokeWidth = 0
    canvas.add(plot)
    canvas.add(String(x + 175, 40, "Concurrent users", textAnchor="middle", fontSize=10))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("before", type=Path)
    parser.add_argument("after", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--before-label", default="Exclusive guard")
    parser.add_argument("--after-label", default="Shared guard")
    args = parser.parse_args()
    arms = [series(args.before), series(args.after)]
    users = [1, 5, 10, 30]
    drawing = Drawing(760, 331)
    drawing.add(Rect(0, 0, 760, 331, fillColor=colors.white, strokeColor=None))
    drawing.add(String(24, 303, "31-day schedule on synthetic PostgreSQL", fontName="Helvetica-Bold", fontSize=18))
    chart(drawing, 24, "p95 response time (ms)", [[a[u]["read"]["p95"]["median"] for u in users] for a in arms])
    chart(drawing, 400, "Throughput (requests/s)", [[a[u]["totalRps"]["median"] for u in users] for a in arms])
    for x, color, label in [(224, "#65758b", args.before_label), (391, "#147b70", args.after_label)]:
        drawing.add(Rect(x, 12, 12, 10, fillColor=colors.HexColor(color), strokeColor=None))
        drawing.add(String(x + 18, 13, label, fontSize=10))
    svg = renderSVG.drawToString(drawing)
    svg = svg.replace("<title>...</title>", "<title>31-day schedule latency and throughput</title>", 1)
    svg = svg.replace("<desc>...</desc>", "<desc>Comparison at 1, 5, 10 and 30 users. Values are medians of repeated synthetic trials.</desc>", 1)
    args.output.write_text(svg, encoding="utf-8")


if __name__ == "__main__":
    main()
