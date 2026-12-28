#!/usr/bin/env python3
"""合成 §5 未覆盖 LLM 调用点的指纹金样（Round C 复盘缺口 #3，环境无关离线生成）。

对 5 个模板驱动的 chat-LLM 调用点（DataInterpretProcessor / ErrorMsgRewriteProcessor /
MemoryReviewTask / LLMSqlCorrector / LLMPhysicalSqlCorrector）各生成一份
`fixtures/llm/rec-<call-site>.json`：
- prompt 全文：直接从对应 Java 源码提取 INSTRUCTION 模板字面量（不做人工转写，杜绝转写漂移），
  按处理器实际应用方式代入代表值（PromptTemplate {{var}} 替换 / String.format %s 顺序填充）；
- fingerprint：按 E2eLlmFingerprints 的归一口径重算（ISO 日期→#D# → 截断
  "You must answer strictly" 结构化输出后缀 → 空白折叠 → SHA-256），与 Java 侧
  （E2eGoldenFixtureConsistencyTest 同款）双实现互验；
- response：满足各调用点响应契约的最小确定性形态（详见 CALL_SITES 表）。

生成物为 replay 模式的场景金样种子（source=synthesized）：X-E2E-Scenario 命中文件名；
运行变量与代表值不一致时指纹兜底不命中，验收侧以 record 模式跑一轮即可按真实 prompt
覆盖校准（金样文件与指纹自一致性由 chat/server 与 headless/chat 模块单测钉住）。

用法：python3 scripts/e2e/fixtures/synth_call_site_goldens.py [--check]
  --check 仅校验现有文件与重算结果一致（不重写），供 CI/评审快速复核。
"""
import argparse
import hashlib
import json
import os
import re
import sys

# Windows 控制台缺省 GBK：统一 UTF-8 输出，避免 ✓/中文报 UnicodeEncodeError
if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

HERE = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))

ISO_DATE = re.compile(r"\d{4}-\d{2}-\d{2}")
WHITESPACE = re.compile(r"\s+")
FORMAT_MARKER = "You must answer strictly"
MESSAGE_SEPARATOR = "\n---\n"


def normalize(raw):
    """与 common/src/main/java/.../E2eLlmFingerprints.normalize 严格一致。"""
    text = ISO_DATE.sub("#D#", raw)
    cut = text.find(FORMAT_MARKER)
    if cut >= 0:
        text = text[:cut]
    return WHITESPACE.sub(" ", text).strip()


def fingerprint_single(role, text):
    """单条消息指纹（多消息拼接规则见 E2eLlmFingerprints.fingerprint，本文仅单消息）。"""
    return hashlib.sha256(f"{role}\n{normalize(text)}".encode("utf-8")).hexdigest()


def java_string_literals(source, var_name):
    """从 Java 源码提取 `var_name = ""` 后相邻字符串字面量拼接的模板（含 Java 转义还原）。"""
    m = re.search(re.escape(var_name) + r"\s*=\s*(.*?);", source, re.S)
    if not m:
        raise SystemExit(f"{var_name} 未找到")
    body = m.group(1)
    lits = re.findall(r'"((?:[^"\\]|\\.)*)"', body)
    if not lits:
        raise SystemExit(f"{var_name} 中没有字符串字面量")
    out = []
    for lit in lits:
        s = lit.replace('\\n', '\n').replace('\\t', '\t').replace('\\"', '"') \
               .replace("\\'", "'").replace('\\\\', '\\')
        out.append(s)
    return "".join(out)


def apply_prompt_template(template, variables):
    """对齐 langchain4j PromptTemplate 的 {{var}} 替换。"""
    def sub(match):
        key = match.group(1)
        if key not in variables:
            raise SystemExit(f"模板变量 {key} 缺少代表值")
        return str(variables[key])
    return re.sub(r"\{\{(\w+)\}\}", sub, template)


def apply_string_format(template, values):
    """对齐 MemoryReviewTask.createPromptString 的 String.format 顺序填充。"""
    out = template
    for v in values:
        idx = out.find("%s")
        if idx < 0:
            raise SystemExit("模板 %s 占位符少于代表值个数")
        out = out[:idx] + str(v) + out[idx + 2:]
    if "%s" in out:
        raise SystemExit("模板仍有未填充的 %s 占位符")
    return out


def ai_message_json(text):
    return json.dumps({"text": text, "toolExecutionRequests": [], "type": "AI"},
                      ensure_ascii=False)


def build_record(prompt, response_text, token_usage=None):
    return {
        "fingerprint": fingerprint_single("USER", prompt),
        "recordedAt": "2026-12-28T00:00:00Z",
        "source": "synthesized:synth_call_site_goldens.py",
        "messages": [{"role": "USER", "text": prompt}],
        "response": {
            "text": response_text,
            "aiMessageJson": ai_message_json(response_text),
            "finishReason": "STOP",
            "tokenUsage": token_usage
            or {"inputTokenCount": 1, "outputTokenCount": 1, "totalTokenCount": 2},
        },
    }


def read_repo(rel):
    with open(os.path.join(REPO_ROOT, rel), encoding="utf-8") as f:
        return f.read()


# ---- 代表值（与 Java 侧单测 ChatLlmCallSiteGoldenTest / CorrectorLlmCallSiteGoldenTest
# ---- 逐字一致；漂移会被单测的 prompt 全文相等断言钉住） ----

DATA_INTERPRET = {
    "file": "chat/server/src/main/java/com/tencent/supersonic/chat/server/processor/"
            "execute/DataInterpretProcessor.java",
    "template_var": "INSTRUCTION",
    "scenario": "rec-data-interpret",
    "variables": {
        "question": "哪位用户的消息最多?",
        "data": "user_name\tcount\n233151\t450\n886001\t120",
    },
    "response": "消息最多的用户是 233151，共 450 条消息；其次是 886001，120 条。",
    "description": "DataInterpretProcessor（结果数据解读，agent DATA_INTERPRETER 启用后触发；"
                   "非流式走 getChatModel，流式走 getChatStreamingModel）代表值金样种子",
}

ERROR_REWRITE = {
    "file": "chat/server/src/main/java/com/tencent/supersonic/chat/server/processor/"
            "parse/ErrorMsgRewriteProcessor.java",
    "template_var": "REWRITE_ERROR_MESSAGE_INSTRUCTION",
    "scenario": "rec-error-msg-rewrite",
    "variables": {
        "user_question": "各公司名称的探测金额趋势",
        "system_message": "解析失败:无法将问题映射到任何已启用的数据集",
        "examples": "",
    },
    "response": "暂时没能理解这个问题，可以试试「各公司名称的探测金额是多少」这样的具体指标问法",
    "description": "ErrorMsgRewriteProcessor（异常提示改写，默认启用；解析失败且非 LLM_CALL_FAILED "
                   "时触发）代表值金样种子",
}

MEMORY_REVIEW = {
    "file": "chat/server/src/main/java/com/tencent/supersonic/chat/server/memory/"
            "MemoryReviewTask.java",
    "template_var": "INSTRUCTION",
    "scenario": "rec-memory-review",
    "format_values": [
        "超音数总数是多少",
        "Metrics=[<消息条数 COMMENT '一段时间内用户的消息条数' AGGREGATE 'COUNT'>],"
        "Dimensions=[<用户>,<数据日期>]",
        "CurrentDate=[2026-12-28]",
        "SELECT COUNT(user_name) AS 消息总数 FROM `超音数数据集` "
        "WHERE imp_date >= '2026-11-26' LIMIT 1 OFFSET 0",
    ],
    "response": "opinion=POSITIVE,comment=SQL 语法正确，聚合列与过滤条件均来自 Schema，时间过滤合理",
    "description": "MemoryReviewTask（记忆启用评估，60s 后台定时；无 X-E2E-Scenario 线程上下文，"
                   "靠指纹兜底匹配）代表值金样种子",
}

LLM_SQL_CORRECTOR = {
    "file": "headless/chat/src/main/java/com/tencent/supersonic/headless/chat/corrector/"
            "LLMSqlCorrector.java",
    "template_var": "INSTRUCTION",
    "scenario": "rec-llm-sql-corrector",
    "variables": {
        "question": "各公司名称的探测金额是多少",
        "schema": "Metrics=[<探测金额 COMMENT '探测金额' AGGREGATE 'SUM'>],"
                  "Dimensions=[<公司名称>]",
        "sql": "SELECT 公司名称, SUM(探测金额) FROM `E2E join 探测数据集` "
               "GROUP BY 公司名称 LIMIT 200 OFFSET 0",
    },
    "response": '{"opinion": "POSITIVE", "sql": ""}',
    "description": "LLMSqlCorrector（语义SQL修正，APP_KEY=S2SQL_CORRECTOR，需 agent 启用且 "
                   "text2SQLType.enableLLM；AiServices 结构化输出，指纹归一截断格式后缀）"
                   "代表值金样种子",
}

LLM_PHYSICAL_SQL_CORRECTOR = {
    "file": "headless/chat/src/main/java/com/tencent/supersonic/headless/chat/corrector/"
            "LLMPhysicalSqlCorrector.java",
    "template_var": "INSTRUCTION",
    "scenario": "rec-llm-physical-sql-corrector",
    "variables": {
        "question": "各公司名称的探测金额是多少",
        "sql": "SELECT company_name, SUM(probe_amount) AS probe_amount FROM t_6 "
               "GROUP BY company_name LIMIT 200 OFFSET 0",
    },
    "response": '{"opinion": "POSITIVE", "sql": ""}',
    "description": "LLMPhysicalSqlCorrector（物理SQL修正，APP_KEY=PHYSICAL_SQL_CORRECTOR，"
                   "需 agent 启用且 text2SQLType.enableLLM）代表值金样种子",
}

CALL_SITES = [DATA_INTERPRET, ERROR_REWRITE, MEMORY_REVIEW,
              LLM_SQL_CORRECTOR, LLM_PHYSICAL_SQL_CORRECTOR]


def build_prompt(spec):
    source = read_repo(spec["file"])
    template = java_string_literals(source, spec["template_var"])
    if "format_values" in spec:
        return apply_string_format(template, spec["format_values"])
    return apply_prompt_template(template, spec["variables"])


def build_file(spec):
    prompt = build_prompt(spec)
    return {
        "scenario": spec["scenario"],
        "description": spec["description"],
        "records": [build_record(prompt, spec["response"])],
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true",
                        help="仅校验现有金样与重算结果一致，不重写")
    args = parser.parse_args()

    failures = []
    for spec in CALL_SITES:
        expected = build_file(spec)
        path = os.path.join(HERE, "llm", spec["scenario"] + ".json")
        if args.check or os.path.exists(path):
            if not os.path.exists(path):
                failures.append(f"{spec['scenario']}: 文件不存在")
                continue
            with open(path, encoding="utf-8") as f:
                current = json.load(f)
            if current != expected:
                failures.append(f"{spec['scenario']}: 现有金样与重算结果不一致"
                                f"（prompt/指纹/响应契约漂移）")
            else:
                print(f"  ✓ {spec['scenario']}.json 与重算一致")
        else:
            with open(path, "w", encoding="utf-8", newline="\n") as f:
                json.dump(expected, f, ensure_ascii=False, indent=2)
                f.write("\n")
            print(f"  + 生成 {spec['scenario']}.json "
                  f"(fingerprint={expected['records'][0]['fingerprint'][:16]}...)")

    if failures:
        for f in failures:
            print(f"  ✗ {f}", file=sys.stderr)
        sys.exit(1)
    print("DONE synth call-site goldens" + ("（check 模式全绿）" if args.check else ""))


if __name__ == "__main__":
    main()
