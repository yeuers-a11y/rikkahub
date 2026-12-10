"""把 Gradle 的编译错误和失败的单测转成 GitHub 注解，PR 页面上直接能看到出错的文件和行。"""
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

WORKSPACE = os.environ.get("GITHUB_WORKSPACE", os.getcwd()).rstrip("/") + "/"
KOTLIN_ERROR = re.compile(r"^e: (?:file://)?(?P<path>/\S+?\.kts?):(?P<line>\d+):(?P<col>\d+) (?P<msg>.*)$")


def escape(text: str) -> str:
    return text.replace("%", "%25").replace("\r", "").replace("\n", "%0A")


def relative(path: str) -> str:
    return path[len(WORKSPACE):] if path.startswith(WORKSPACE) else path


def emit(path: str, line: str, message: str) -> None:
    print(f"::error file={relative(path)},line={line}::{escape(message)}")


def main(log_path: str) -> None:
    errors = []
    other = []
    with open(log_path, encoding="utf-8", errors="replace") as log:
        lines = log.read().splitlines()
    for raw in lines:
        match = KOTLIN_ERROR.match(raw.strip())
        if match:
            errors.append(match)
        elif raw.startswith("e: "):
            other.append(raw)
    # GitHub 每个步骤最多显示 10 条错误注解，前 9 条单独显示，其余合并成一条
    for match in errors[:9]:
        emit(match["path"], match["line"], match["msg"])
    rest = [f"{relative(m['path'])}:{m['line']}: {m['msg']}" for m in errors[9:]] + other
    failures = []
    for report in glob.glob("**/build/test-results/**/*.xml", recursive=True):
        try:
            root = ET.parse(report).getroot()
        except ET.ParseError:
            continue
        for case in root.iter("testcase"):
            for failure in list(case.findall("failure")) + list(case.findall("error")):
                detail = (failure.get("message") or failure.text or "").strip().splitlines()[:6]
                failures.append(f"{case.get('classname')}.{case.get('name')}: " + " | ".join(detail))
    if failures:
        print(f"::error title=Unit test failures ({len(failures)})::{escape(chr(10).join(failures[:40]))}")
    if rest:
        print(f"::error title=More compile errors ({len(rest)})::{escape(chr(10).join(rest[:60]))}")
    if not errors and not failures and not other:
        wrong = [i for i, l in enumerate(lines) if "What went wrong" in l]
        snippet = "\n".join(lines[wrong[0]:wrong[0] + 25]) if wrong else "\n".join(lines[-40:])
        print(f"::error title=Gradle failed::{escape(snippet)}")


if __name__ == "__main__":
    main(sys.argv[1])
