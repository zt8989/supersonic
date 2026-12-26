#!/usr/bin/env python3
"""从验收通过的 s2-llm.log（keyPipeline modelReq/modelResp）提取 LLM 金样 fixtures。

用途：e2e 验收 LLM 回放（验收不再调真实大模型）。本脚本把既有验收通过产物中的
OnePassSCSqlGenStrategy 请求/响应对转成 replay 金样（scripts/e2e/fixtures/llm/<scenario>.json）。

用法（示例，从本机部署目录提取）：
  python3 scripts/e2e/fixtures/build_llm_golden_from_logs.py \
    --log "C:/Users/1/Documents/workspace/supersonic_deploy/release-e2e-agui/supersonic-standalone-1.0.0-SNAPSHOT/logs/s2-llm.log" \
    --log "C:/Users/1/Documents/workspace/supersonic_deploy/release/supersonic-standalone-1.0.0-SNAPSHOT.bak-20261226-interim-stream-resume/logs/s2-llm.log"

归一化指纹规则与 common 模块 E2eLlmFingerprints.java 严格一致（改任一侧必须同步另一侧，
并跑 E2eGoldenFixtureConsistencyTest）：
  1. ISO 日期 yyyy-MM-dd -> #D#（CurrentDate/示例日期随验收日期漂移）；
  2. 截断 langchain4j 结构化输出格式说明（"You must answer strictly" 起始）；
  3. 全部空白折叠为单空格并 strip；
  4. 指纹 = SHA-256(role + "\\n" + 归一化文本，消息间 "\\n---\\n")。

产出：--out 目录下每个问题一个 <scenario>.json；同名指纹去重（保留最后一次验收的响应）。
"""

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path

RECORD_LINE = re.compile(
    r"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2},\d+ .*(keyPipeline)\s+\d+ - (\S+) modelReq:$")
ISO_DATE = re.compile(r"\d{4}-\d{2}-\d{2}")
WHITESPACE = re.compile(r"\s+")
FORMAT_MARKER = "You must answer strictly"
QUERY_LINE = re.compile(r"^#Query: Question:(.+?),", re.M)
SEMANTIC_SQL = re.compile(r"SemanticSql\(")
MESSAGE_SEPARATOR = "\n---\n"


def normalize(raw: str) -> str:
    text = ISO_DATE.sub("#D#", raw)
    cut = text.find(FORMAT_MARKER)
    if cut >= 0:
        text = text[:cut]
    return WHITESPACE.sub(" ", text).strip()


def fingerprint(messages):
    joined = MESSAGE_SEPARATOR.join(
        "{}\n{}".format(role, normalize(text)) for role, text in messages)
    return hashlib.sha256(joined.encode("utf-8")).hexdigest()


def slug(scenario: str) -> str:
    cleaned = re.sub(r"[^0-9A-Za-z\u4e00-\u9fa5._-]+", "-", scenario.strip())
    cleaned = re.sub(r"-{2,}", "-", cleaned).strip("-")
    if len(cleaned) > 96:
        cleaned = cleaned[:96]
    return cleaned or "default"


def parse_semantic_sql(body: str):
    """OnePassSCSqlGenStrategy.SemanticSql(thought=..., sql=...) 的 toString 还原。"""
    m = SEMANTIC_SQL.search(body)
    if not m:
        return None
    rest = body[m.end():]
    if not rest.endswith(")"):
        rest = rest.rstrip()
        if not rest.endswith(")"):
            return None
    rest = rest[:-1]
    idx = rest.rfind(", sql=")
    if idx < 0:
        return None
    thought = rest[:idx]
    sql = rest[idx + len(", sql="):]
    return {"thought": thought, "sql": sql}


def parse_pairs(log_text: str, source_name: str):
    pairs = []
    lines = log_text.splitlines()
    i = 0
    while i < len(lines):
        m = RECORD_LINE.match(lines[i])
        if not m:
            i += 1
            continue
        component = m.group(2)
        i += 1
        prompt_lines = []
        while i < len(lines) and not RECORD_LINE.match(lines[i]) and lines[i] != "modelResp:":
            prompt_lines.append(lines[i])
            i += 1
        if i >= len(lines) or lines[i] != "modelResp:":
            continue
        i += 1
        resp_lines = []
        while i < len(lines) and not re.match(r"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2},\d+ ", lines[i]):
            resp_lines.append(lines[i])
            i += 1
        while resp_lines and resp_lines[-1].strip() == "":
            resp_lines.pop()
        prompt = "\n".join(prompt_lines)
        resp = "\n".join(resp_lines)
        pairs.append({"component": component, "prompt": prompt, "resp": resp,
                      "source": source_name, "line": None})
    return pairs


def build_interaction(pair):
    semantic = parse_semantic_sql(pair["resp"])
    if semantic is None:
        return None
    prompt = pair["prompt"]
    qm = QUERY_LINE.search(prompt)
    question = qm.group(1).strip() if qm else "unknown"
    scenario = "seed-" + question
    response_text = json.dumps(semantic, ensure_ascii=False, separators=(",", ":"))
    ai_message_json = json.dumps({"text": response_text, "toolExecutionRequests": [],
                                  "type": "AI"}, ensure_ascii=False)
    fp = fingerprint([("USER", prompt)])
    return {
        "scenario": scenario,
        "interaction": {
            "fingerprint": fp,
            "recordedAt": None,
            "source": "seed:{}:{}".format(pair["source"], pair.get("line") or ""),
            "messages": [{"role": "USER", "text": prompt}],
            "messagesJson": json.dumps([{"contents": [{"text": prompt, "type": "TEXT"}],
                                         "type": "USER"}], ensure_ascii=False),
            "response": {
                "text": response_text,
                "aiMessageJson": ai_message_json,
                "finishReason": "STOP",
                "tokenUsage": None,
            },
            "streamChunks": None,
        },
        "question": question,
    }


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--log", action="append", required=True,
                    help="s2-llm.log 路径，可多次传入")
    ap.add_argument("--out", default=str(Path(__file__).resolve().parent / "llm"),
                    help="金样输出目录（默认 scripts/e2e/fixtures/llm）")
    ap.add_argument("--print-list", action="store_true", help="打印金样清单")
    args = ap.parse_args()

    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)

    merged = {}  # fingerprint -> interaction（保留最后一次验收的响应）
    total = 0
    unparsed = 0
    for log_path in args.log:
        path = Path(log_path)
        if not path.exists():
            print("skip missing log: {}".format(path), file=sys.stderr)
            continue
        pairs = parse_pairs(path.read_text(encoding="utf-8", errors="replace"), path.name)
        total += len(pairs)
        for pair in pairs:
            built = build_interaction(pair)
            if built is None:
                unparsed += 1
                print("unparseable resp in {}: {}".format(path.name,
                                                          pair["resp"][:120]), file=sys.stderr)
                continue
            merged[built["interaction"]["fingerprint"]] = built

    by_scenario = {}
    for entry in merged.values():
        by_scenario.setdefault(entry["scenario"], []).append(entry)

    for scenario, entries in sorted(by_scenario.items()):
        entries.sort(key=lambda e: e["interaction"]["source"])
        records = []
        for entry in entries:
            record = entry["interaction"]
            record["recordedAt"] = None
            records.append(record)
        fixture = {
            "scenario": scenario,
            "description": "seeded from acceptance s2-llm.log (build_llm_golden_from_logs.py)；"
                           "场景 key={}，指纹优先匹配".format(scenario),
            "records": records,
        }
        target = out_dir / (slug(scenario) + ".json")
        target.write_text(json.dumps(fixture, ensure_ascii=False, indent=2) + "\n",
                          encoding="utf-8")

    print("parsed {} pairs from {} logs; kept {} unique fingerprints in {} scenarios; "
          "{} unparseable".format(total, len(args.log), len(merged), len(by_scenario),
                                  unparsed))
    if args.print_list:
        for scenario, entries in sorted(by_scenario.items()):
            print("- {} -> {}.json ({} records)".format(
                scenario, slug(scenario), len(entries)))


if __name__ == "__main__":
    main()
