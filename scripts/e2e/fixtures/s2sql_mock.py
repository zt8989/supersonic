#!/usr/bin/env python3
"""E2E mock LLM（OpenAI 兼容，支持 SSE 流式）—— golden 精样回放版（accept item 31 + REWRITE_MULTI_TURN 覆盖）。

应答优先级：
1. §5 调用点确定性应答（缺口 #3）：MemoryReviewTask/LLMSqlCorrector/LLMPhysicalSqlCorrector/
   DataInterpret/ErrorMsgRewrite 按 prompt 标记返回固定应答（须在 S2SQL 分支前按标记分流，
   部分 prompt 带 S2SQL 格式后缀但响应形状不同）。
2. S2SQL 解析调用 golden 回放（默认）：加载同目录 golden/llm-golden.json（由 extract_golden.java 从夹具库
   提取的真实 LLM 返回），按问题匹配后逐字段回放 thinking 文本与 SQL；多候选问法按调用
   次数在候选 SQL 间轮替（与 self-consistency 多路调用对齐）。无 golden 匹配退关键词兜底。
3. REWRITE_MULTI_TURN 多轮改写调用 golden 回放：识别改写调用两种 prompt 形态——
   a) dev 默认改写指令形态（含 "#Current Question:"/"#Rewritten Question:" 标记，从中提取当前问题）；
   b) 夹具恒等透传形态（prompt="{{current_question}}"，整条 user 消息即当前问题），
   按 golden rewrites 段回放：mode=identity 返回问题原文（恒等透传），mode=rewrite 返回金样
   改写文（非透传，改写文必须命中 questions 金样以保证改写后 S2SQL 仍可零真实 LLM 回放）。
   无 golden 命中时恒等透传兜底（返回当前问题原文，绝不回显改写指令文本污染 queryText）。
   多轮场景因此零真实 LLM 可跑。
4. 关键词兜底：S2SQL 调用 golden 未覆盖的问题按关键词表返回固定 S2SQL（历史行为，保底不挂）。
5. 其余自由文本调用（mapper LLM filter 等）原样回显（历史行为，filter 非数组响应快速失败）。

用法: python3 s2sql_mock.py [port] [request_log]   （缺省 18001、/tmp/s2sql_mock_requests.log）
环境变量: E2E_LLM_GOLDEN_FILE 覆盖 golden 文件路径（缺省随仓库 scripts/e2e/fixtures/golden/）。
"""
import json
import os
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer

_HERE = os.path.dirname(os.path.abspath(__file__))

def _load_golden():
    path = os.environ.get("E2E_LLM_GOLDEN_FILE") or os.path.join(_HERE, "golden", "llm-golden.json")
    try:
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
        questions = data.get("questions") or []
        rewrites = data.get("rewrites") or []
        print(f"golden loaded: {len(questions)} questions, {len(rewrites)} rewrites from {path}", flush=True)
        return questions, rewrites
    except Exception as e:  # golden 缺失不致命：S2SQL 退关键词兜底、改写退恒等透传兜底
        print(f"golden not available ({e}); keyword fallback + rewrite identity fallback only", flush=True)
        return [], []

GOLDEN, REWRITES = _load_golden()
_SEQ = {"n": 0}
_REQUEST_LOG = '/tmp/s2sql_mock_requests.log'

# 关键词兜底表（与原 supersonic-deploy 版一致；golden 未覆盖时保底）
_SQL_A = ("SELECT 公司名称, SUM(探测金额) FROM `E2E join 探测数据集` "
          "GROUP BY 公司名称 LIMIT 200 OFFSET 0")
_SQL_B = ("SELECT 公司名称, SUM(探测金额) FROM `E2E join 探测数据集` "
          "WHERE probe_date >= '2026-01-01' GROUP BY 公司名称 LIMIT 100 OFFSET 0")
SQLS = [
    ("对比", None),  # 占位：无 golden 匹配时按调用次数交替返回 _SQL_A/_SQL_B
    ("消息", "SELECT user_name, COUNT(user_name) FROM `超音数数据集` "
            "WHERE imp_date >= '2026-11-26' GROUP BY user_name LIMIT 10 OFFSET 0"),
    ("会话", "SELECT imp_date AS 数据日期, COUNT(DISTINCT user_name) AS 会话数 FROM `超音数数据集` "
            "WHERE imp_date >= '2026-12-18' AND imp_date < '2026-12-25' "
            "GROUP BY imp_date LIMIT 31 OFFSET 0"),
    ("会话数", "SELECT imp_date AS 数据日期, COUNT(DISTINCT user_name) AS 会话数 FROM `超音数数据集` "
            "WHERE imp_date >= '2026-12-18' AND imp_date < '2026-12-25' "
            "GROUP BY imp_date LIMIT 31 OFFSET 0"),
    ("总数", "SELECT COUNT(user_name) AS 消息总数 FROM `超音数数据集` "
            "WHERE imp_date >= '2026-11-26' LIMIT 1 OFFSET 0"),
    ("探测金额", "SELECT 公司名称, SUM(探测金额) FROM `E2E join 探测数据集` "
               "GROUP BY 公司名称 LIMIT 200 OFFSET 0"),
]
FALLBACK = ("SELECT user_name, COUNT(user_name) FROM `超音数数据集` "
            "GROUP BY user_name LIMIT 10 OFFSET 0")

# ---- §5 未覆盖调用点的确定性应答（Round C 复盘缺口 #3）：
# 这些 prompt 不含 S2SQL 格式后缀（或含但响应形状不同），需在 S2SQL 分支前按标记分流，
# 否则会落入原样回显/关键词兜底，响应形状不满足调用点解析器（MemoryReviewTask OUTPUT_PATTERN、
# LLMSqlCorrector/LLMPhysicalSqlCorrector 的 opinion JSON、DataInterpret 的可读文本）。
MEMORY_REVIEW_MARK = "opinion=(POSITIVE|NEGATIVE)"
MEMORY_REVIEW_ANSWER = ("opinion=POSITIVE,comment=SQL 语法正确，聚合列与过滤条件均来自 Schema，"
                        "时间过滤合理")
SQL_CORRECTOR_MARKS = ("#InputSQL:", "#OriginalSQL:")
SQL_CORRECTOR_ANSWER = '{"opinion": "POSITIVE", "sql": ""}'
DATA_INTERPRET_MARK = "#Role: You are a data expert"
DATA_INTERPRET_ANSWER = "结果解读：本次查询按所选维度返回聚合结果，关键数据已在结果中呈现。"
ERROR_REWRITE_MARK = "#Role: You are a data business partner"
ERROR_REWRITE_ANSWER = ("暂时没能理解这个问题，可以试试「各公司名称的探测金额是多少」"
                        "这样的具体指标问法")


def answer_call_site(body):
    """§5 调用点分流：命中返回 (content, True)；未命中返回 None。"""
    if MEMORY_REVIEW_MARK in body:
        return MEMORY_REVIEW_ANSWER, True
    if any(mark in body for mark in SQL_CORRECTOR_MARKS):
        return SQL_CORRECTOR_ANSWER, True
    if DATA_INTERPRET_MARK in body:
        return DATA_INTERPRET_ANSWER, True
    if ERROR_REWRITE_MARK in body:
        return ERROR_REWRITE_ANSWER, True
    return None

S2SQL_PROMPT_MARK = "#Query: Question:"
S2SQL_FORMAT_MARK = "You must answer strictly in the following JSON format"


def _question_text(body):
    """取本次问题文本：最后一条 user 消息里 #Query: Question: 之后、Schema 段之前；
    避免 prompt 里的 few-shot 样例文本（含其他问题关键词）污染匹配。"""
    try:
        content = ""
        for m in reversed(body.get("messages") or []):
            if m.get("role") == "user":
                content = m.get("content") or ""
                break
        idx = content.rfind(S2SQL_PROMPT_MARK)
        if idx < 0:
            return ""
        q = content[idx + len(S2SQL_PROMPT_MARK):]
        return q.split(",")[0].split("\n")[0].strip()
    except Exception:
        return ""


def _golden_entry(question):
    """golden 匹配：精确相等优先，其次前缀（app 侧问法可能带尾随标点差异）。"""
    if not question:
        return None
    for entry in GOLDEN:
        if entry.get("question") == question:
            return entry
    for entry in GOLDEN:
        gq = entry.get("question") or ""
        if gq and (question.startswith(gq) or gq.startswith(question)):
            return entry
    return None


def _golden_answer(entry, question):
    """按该问法的调用次数在候选 parsedS2SQL 间轮替（单候选恒定同一条）；thought 回放 thinking 文本。"""
    cands = entry.get("candidates") or []
    if not cands:
        return None
    key = entry.get("question") or question
    _SEQ[key] = _SEQ.get(key, 0) + 1
    sql = cands[(_SEQ[key] - 1) % len(cands)]["sqlInfo"]["parsedS2SQL"]
    return json.dumps({"thought": entry.get("thinkingText") or "e2e mock",
                       "sql": sql}, ensure_ascii=False)


def pick_sql(body):
    question = _question_text(body)
    entry = _golden_entry(question)
    if entry is not None:
        answer = _golden_answer(entry, question)
        if answer is not None:
            return answer, True
    text = question or json.dumps(body, ensure_ascii=False)
    for keyword, sql in SQLS:
        if keyword == "对比" and keyword in text:
            _SEQ["n"] += 1
            return json.dumps({"thought": "e2e mock",
                               "sql": _SQL_A if _SEQ["n"] % 2 == 1 else _SQL_B},
                              ensure_ascii=False), False
        if keyword in text:
            return json.dumps({"thought": "e2e mock", "sql": sql}, ensure_ascii=False), False
    return json.dumps({"thought": "e2e mock", "sql": FALLBACK}, ensure_ascii=False), False


# ---- REWRITE_MULTI_TURN 多轮改写调用点回放（NL2SQLParser.rewriteMultiTurn） ----
# dev 默认改写指令（NL2SQLParser.REWRITE_MULTI_TURN_INSTRUCTION）的段标记：当前问题夹在
# "#Current Question:" 与 "#Current Mapped Schema:" 之间，指令以 "#Rewritten Question:" 结尾。
REWRITE_CUR_MARK = "#Current Question:"
REWRITE_SCHEMA_MARK = "#Current Mapped Schema:"
# mapper LLM filter（EmbeddingMatchStrategy LLM_FILTER_PROMPT）标记：该调用点借用
# REWRITE_MULTI_TURN 的 chatApp 模型配置但语义不同，保持历史回显行为（非数组响应快速失败）。
LLM_FILTER_MARK = "specializing in metrics and dimensions"


def _extract_rewrite_question(prompt_text):
    """从改写 prompt 提取当前问题：dev 指令形态取 #Current Question: 段；
    夹具 {{current_question}} 形态整条 user 消息即问题。返回 (question, is_instruction_form)。"""
    text = prompt_text or ""
    if REWRITE_CUR_MARK in text:
        seg = text[text.index(REWRITE_CUR_MARK) + len(REWRITE_CUR_MARK):]
        if REWRITE_SCHEMA_MARK in seg:
            seg = seg[:seg.index(REWRITE_SCHEMA_MARK)]
        return seg.strip(), True
    return text.strip(), False


def _rewrite_golden_entry(question):
    """改写金样匹配：按当前问题精确匹配 rewrites 段（改写入口问法跨形态唯一）。"""
    if not question:
        return None
    for entry in REWRITES:
        if entry.get("question") == question:
            return entry
    return None


def answer_rewrite(body):
    """REWRITE_MULTI_TURN 调用点应答：返回 (content, from_golden, mode, question)。
    golden 命中：mode=identity 返回问题原文（恒等透传）；mode=rewrite 返回金样改写文
    （非透传，改写文已对齐 questions 金样，改写后 S2SQL 仍零真实 LLM 可回放）。
    未命中：恒等透传兜底——返回当前问题原文（dev 指令形态尤其关键：绝不回显指令文本
    污染 queryText，这是 card-fix2 验收轮 chat-history/Q1-Q3 失败的根因）。"""
    content = ""
    for m in (body.get("messages") or []):
        if m.get("role") == "user":
            content = m.get("content") or ""
    question, is_instruction = _extract_rewrite_question(content)
    entry = _rewrite_golden_entry(question)
    if entry is not None:
        rewritten = entry.get("rewritten") or question
        mode = entry.get("mode") or ("identity" if rewritten == question else "rewrite")
        return rewritten, True, mode, question
    if not question:  # 空消息异常防护：退历史回显行为
        return content[:400], False, "echo", question
    return question, False, "identity-fallback" if is_instruction else "identity", question


def route_answer(body, raw_body):
    """请求分派（与模块 docstring 应答优先级一致），返回 (content, from_golden, rewrite_mode, question_log)。
    独立成模块级函数以便进程内单测（不经 HTTP 即可验证各条路径）。
    §5 调用点须在 S2SQL 分支前分流（corrector 等 prompt 带 S2SQL 格式后缀但响应形状不同）。"""
    call_site = answer_call_site(raw_body)
    if call_site is not None:
        return call_site[0], call_site[1], None, None
    if S2SQL_FORMAT_MARK in raw_body:
        content, from_golden = pick_sql(body)
        return content, from_golden, None, (_question_text(body) or None)
    if LLM_FILTER_MARK in raw_body:
        # mapper LLM filter：原样回显（非数组响应快速失败，历史行为，非多轮改写主链路）
        content = ""
        for m in (body.get("messages") or []):
            if m.get("role") == "user":
                content = m.get("content") or ""
        return content[:400], False, "llm-filter-echo", None
    return answer_rewrite(body)


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get('Content-Length', 0))
        body = self.rfile.read(length).decode('utf-8')
        try:
            parsed = json.loads(body)
        except Exception:
            parsed = {}
        with open(_REQUEST_LOG, 'a', encoding='utf-8') as f:
            f.write(body[:800] + '\n---\n')
            f.write(json.dumps({'reasoning_effort': parsed.get('reasoning_effort', '<absent>'),
                                'model': parsed.get('model'), 'stream': parsed.get('stream')},
                               ensure_ascii=False) + '\n')
        # 分派优先级：§5 调用点 → S2SQL golden 回放/关键词兜底 → mapper LLM filter 回显 →
        # REWRITE_MULTI_TURN 多轮改写（rewrites 金样回放，未命中恒等透传兜底，绝不回显指令文本）
        content, from_golden, rewrite_mode, question_log = route_answer(parsed, body)
        with open(_REQUEST_LOG, 'a', encoding='utf-8') as f:
            f.write(json.dumps({'golden': from_golden,
                                'callSite': answer_call_site(body) is not None,
                                'question': question_log,
                                'rewrite': rewrite_mode},
                               ensure_ascii=False) + '\n')
        if parsed.get('stream'):
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream')
            self.end_headers()
            data = (b'data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"m",'
                    b'"choices":[{"index":0,"delta":{"role":"assistant","content":'
                    + json.dumps(content, ensure_ascii=False).encode('utf-8')
                    + b'},"finish_reason":null}]}\n\n'
                    + b'data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"m",'
                    b'"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}\n\n'
                    + b'data: [DONE]\n\n')
            self.wfile.write(data)
        else:
            resp = {"id": "c1", "object": "chat.completion", "created": 1, "model": "m",
                    "choices": [{"index": 0,
                                 "message": {"role": "assistant", "content": content},
                                 "finish_reason": "stop"}],
                    "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}}
            data = json.dumps(resp, ensure_ascii=False).encode('utf-8')
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    def log_message(self, *a):
        pass


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 18001
    if len(sys.argv) > 2:
        _REQUEST_LOG = sys.argv[2]
    print(f's2sql mock (golden replay) listening on {port}', flush=True)
    HTTPServer(('0.0.0.0', port), Handler).serve_forever()
