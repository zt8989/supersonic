#!/usr/bin/env python3
"""E2E mock LLM（OpenAI 兼容，支持 SSE 流式）—— golden 精样回放版（accept item 31）。

应答优先级：
1. golden 回放（默认）：加载同目录 golden/llm-golden.json（由 extract_golden.java 从夹具库
   提取的真实 LLM 返回），按问题匹配后逐字段回放 thinking 文本与 SQL；多候选问法按调用
   次数在候选 SQL 间轮替（与 self-consistency 多路调用对齐）。e2e 运行时完全回放 golden，
   不依赖任何真实大模型/在线服务。
2. 关键词兜底：golden 未覆盖的问题按关键词表返回固定 S2SQL（历史行为，保底不挂）。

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
        entries = data.get("questions") or []
        print(f"golden loaded: {len(entries)} questions from {path}", flush=True)
        return entries
    except Exception as e:  # golden 缺失不致命，退关键词兜底
        print(f"golden not available ({e}); keyword fallback only", flush=True)
        return []

GOLDEN = _load_golden()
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
        # §5 调用点分流（缺口 #3）→ S2SQL 解析调用（带 JSON 格式约束后缀）→ golden 回放/关键词兜底；
        # 其他调用（多轮改写/mapper LLM filter 等自由文本 prompt）→ 原样回显 prompt，
        # 保证改写是恒等变换、mapper filter 拿到非数组响应即快速失败，不挂起解析主链路
        call_site = answer_call_site(body)
        if call_site is not None:
            content, from_golden = call_site
        elif S2SQL_FORMAT_MARK in body:
            content, from_golden = pick_sql(parsed)
        else:
            content = ""
            for m in (parsed.get("messages") or []):
                if m.get("role") == "user":
                    content = m.get("content") or ""
            content = content[:400]
            from_golden = False
        with open(_REQUEST_LOG, 'a', encoding='utf-8') as f:
            f.write(json.dumps({'golden': from_golden,
                                'callSite': answer_call_site(body) is not None,
                                'question': _question_text(parsed) if S2SQL_FORMAT_MARK in body else None},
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
