#!/usr/bin/env python3
"""把 record 模式落盘的 LLM 交互产物去重转成金样 fixtures（build_llm_golden_from_logs.py 的等价物，
消费对象是 record 产物 JSON 而非 s2-llm.log）。

用法：
  python3 scripts/e2e/fixtures/dedup_llm_records_to_golden.py \
    --record-dir <record 模式的 S2_E2E_LLM_FIXTURES_DIR> \
    --out scripts/e2e/fixtures/llm

规则：
  1. 读 record 目录全部 *.json（unscoped-fp-*.json / 场景文件同规则处理）；
  2. 按 fingerprint 去重（同指纹保留最后一条 = 最后一轮验收响应，与 build_llm_golden_from_logs.py 一致）；
  3. 与既有金样（--out 下已存在 *.json）指纹比对：已有金样覆盖的指纹跳过（金样是验收通过产物，
     不被本轮 record 顶掉），只补新增指纹；
  4. 场景名 = prompt 中 `#Query: Question:<question>` 的问题文本（与 seed 提取口径一致），
     提取不到时归入 unscoped；文件名前缀 rec- 与 seed- 区分来源；
  5. 既有文件不动，只新增 rec-*.json。

指纹口径与 common 模块 E2eLlmFingerprints.java 严格一致：record 产物中的 fingerprint 字段即
Java 侧计算值，本脚本直接复用，不重算。
"""

import argparse
import json
import re
import sys
from pathlib import Path

QUERY_LINE = re.compile(r"^#Query: Question:(.+?),", re.M)
SLUG_UNSAFE = re.compile(r"[^0-9A-Za-z\u4e00-\u9fa5._-]+")
SLUG_REPEATS = re.compile(r"-{2,}")


def slug(scenario: str) -> str:
    cleaned = SLUG_UNSAFE.sub("-", scenario.strip())
    cleaned = SLUG_REPEATS.sub("-", cleaned)
    cleaned = cleaned.strip("-")
    if len(cleaned) > 96:
        cleaned = cleaned[:96]
    return cleaned or "unscoped"


def question_of(record) -> str:
    msgs = record.get("messages") or []
    for m in reversed(msgs):
        if (m.get("role") or "").upper() == "USER":
            text = m.get("text") or ""
            qm = QUERY_LINE.search(text)
            if qm:
                return qm.group(1).strip()
            return "unscoped"
    mj = record.get("messagesJson") or ""
    qm = QUERY_LINE.search(mj)
    if qm:
        return qm.group(1).strip()
    return "unscoped"


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--record-dir", required=True, help="record 模式落盘目录（S2_E2E_LLM_FIXTURES_DIR）")
    ap.add_argument("--out", default=str(Path(__file__).resolve().parent / "llm"),
                    help="金样输出目录（默认 scripts/e2e/fixtures/llm）")
    ap.add_argument("--print-list", action="store_true", help="打印新增金样清单")
    args = ap.parse_args()

    record_dir = Path(args.record_dir)
    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)

    # 既有金样指纹集合（保护：金样不被 record 顶掉）
    existing_fps = set()
    existing_files = sorted(out_dir.glob("*.json"))
    for path in existing_files:
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError) as e:
            print("skip unreadable golden {}: {}".format(path.name, e), file=sys.stderr)
            continue
        for rec in data.get("records") or []:
            fp = rec.get("fingerprint")
            if fp:
                existing_fps.add(fp)

    # record 产物去重：fingerprint -> (record, source_file, seq)
    merged = {}
    total = 0
    for path in sorted(record_dir.glob("*.json")):
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError) as e:
            print("skip unreadable record {}: {}".format(path.name, e), file=sys.stderr)
            continue
        for seq, rec in enumerate(data.get("records") or []):
            fp = rec.get("fingerprint")
            if not fp:
                print("skip record without fingerprint in {}: #{}".format(path.name, seq),
                      file=sys.stderr)
                continue
            total += 1
            if fp in existing_fps:
                continue  # 既有金样已覆盖
            merged[fp] = rec

    by_question = {}
    for fp, rec in merged.items():
        q = question_of(rec)
        by_question.setdefault(q, []).append(rec)

    added_files = 0
    added_records = 0
    for question, recs in sorted(by_question.items()):
        recs.sort(key=lambda r: r.get("fingerprint") or "")
        fixture = {
            "scenario": "rec-" + question,
            "description": "recorded live during acceptance record round "
                           "(dedup_llm_records_to_golden.py)；无 X-E2E-Scenario，按指纹匹配",
            "records": recs,
        }
        target = out_dir / ("rec-" + slug(question) + ".json")
        target.write_text(json.dumps(fixture, ensure_ascii=False, indent=2) + "\n",
                          encoding="utf-8")
        added_files += 1
        added_records += len(recs)
        if args.print_list:
            print("{} -> {} record(s)".format(target.name, len(recs)))

    print("read {} record(s); existing goldens cover {} fingerprint(s); "
          "added {} new fingerprint(s) into {} file(s) under {}".format(
              total, len(existing_fps), len(merged), added_files, out_dir))


if __name__ == "__main__":
    main()
