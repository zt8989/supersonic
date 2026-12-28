#!/usr/bin/env python3
"""s2sql_mock.py 行为离线自检（Round C 复盘缺口 #1/#3 验证，铁律内：不起服务、不发网络）。

直接 import 同目录 s2sql_mock.py，对 pick_sql / answer_call_site 逐分支断言：
  1. golden 回放：覆盖问法（含缺口 #1 艺人问法）逐字段命中 golden/llm-golden.json；
  2. 关键词兜底：未覆盖问法回退固定 S2SQL（「对比」按调用次序交替 A/B）；
  3. §5 调用点分流（缺口 #3）：MemoryReviewTask 输出满足 OUTPUT_PATTERN、
     LLMSqlCorrector/LLMPhysicalSqlCorrector 返回可解析 opinion JSON、
     DataInterpret/ErrorMsgRewrite 返回非空可读文本；
  4. 分支优先级：S2SQL prompt 不被调用点分流误捕；无标记自由文本走原样回显（恒等改写）。

用法：python3 fixtures/mock_selftest.py（或 npm run mock:selftest）；退出码 0=全绿。
"""
import importlib.util
import json
import os
import re
import sys

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

HERE = os.path.dirname(os.path.abspath(__file__))

spec = importlib.util.spec_from_file_location(
    "s2sql_mock", os.path.join(HERE, "s2sql_mock.py"))
mock = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mock)

GOLDEN_PATH = os.environ.get("E2E_LLM_GOLDEN_FILE") or os.path.join(
    HERE, "golden", "llm-golden.json")
with open(GOLDEN_PATH, encoding="utf-8") as f:
    GOLDEN = {q["question"]: q for q in json.load(f)["questions"]}

failures = []
checked = 0


def check(name, condition, detail=""):
    global checked
    checked += 1
    if condition:
        print(f"  ✓ {name}")
    else:
        failures.append(f"{name}{(': ' + detail) if detail else ''}")
        print(f"  ✗ {name}")


def s2sql_body(question, schema="DatabaseType=[POSTGRESQL], Table=[x]"):
    return {"messages": [{"role": "user", "content":
            f"#Exemplars: 样例\n#Query: Question:{question},{schema}\n"
            "You must answer strictly in the following JSON format: "
            '{"thought": (s),"sql": (s)}'}]}


def call_site_body(fragment):
    return {"messages": [{"role": "user", "content": fragment}]}


# ---- 1. golden 回放 ----
for question in ["艺人的粉丝数是多少", "各公司名称的探测金额是多少", "哪位用户的消息最多?"]:
    entry = GOLDEN[question]
    content, from_golden = mock.pick_sql(s2sql_body(question))
    parsed = json.loads(content)
    check(f"golden 回放命中：{question}", from_golden is True)
    check(f"  thought 逐字段一致：{question}", parsed["thought"] == entry["thinkingText"])
    check(f"  sql 逐字段一致：{question}",
          parsed["sql"] == entry["candidates"][0]["sqlInfo"]["parsedS2SQL"])

# 多候选轮替：各公司名称的探测金额对比如何（2 候选）
multi = GOLDEN.get("各公司名称的探测金额对比如何")
if multi and len(multi["candidates"]) >= 2:
    seq = [json.loads(mock.pick_sql(s2sql_body("各公司名称的探测金额对比如何"))[0])["sql"]
           for _ in range(2)]
    check("多候选轮替：第1/2次调用分别返回候选1/2",
          seq[0] == multi["candidates"][0]["sqlInfo"]["parsedS2SQL"]
          and seq[1] == multi["candidates"][1]["sqlInfo"]["parsedS2SQL"])

# ---- 2. 关键词兜底（未覆盖问法） ----
content, from_golden = mock.pick_sql(s2sql_body("未覆盖的奇怪问题消息"))
parsed = json.loads(content)
check("关键词兜底：未覆盖问法 from_golden=False", from_golden is False)
check("关键词兜底：命中「消息」固定 S2SQL", "user_name" in parsed["sql"] and "超音数数据集" in parsed["sql"])

# ---- 3. §5 调用点分流（缺口 #3） ----
memory_prompt = ("#Role: You are a senior data engineer experienced in writing SQL.\n"
                 "#Task: Your will be provided with a user question and the SQL written by a junior engineer,"
                 "please take a review and give your opinion.\n#Rules: \n"
                 "1.ALWAYS follow the output format: `opinion=(POSITIVE|NEGATIVE),comment=(your comment)`.\n"
                 "#Question: 超音数总数是多少 #Schema: Metrics=[x] #SQL: SELECT 1 #Response: ")
memory_answer, hit = mock.answer_call_site(memory_prompt)
check("MemoryReviewTask：标记命中", hit is True)
m = re.search(r"opinion=(.*),.*comment=(.*)", memory_answer)
check("MemoryReviewTask：输出满足 OUTPUT_PATTERN", m is not None and m.group(1) in ("POSITIVE", "NEGATIVE"),
      memory_answer)

corrector_prompt = ("#Role: You are a senior data engineer experienced in writing SQL.\n"
                    "#Task: ...please take a review and help correct it if necessary."
                    "#Rules: 1.ALWAYS specify time range...\n"
                    "#Question:q #Schema:s #InputSQL:SELECT 1 #Response:\n"
                    "You must answer strictly in the following JSON format: "
                    '{"opinion": (either positive or negative),"sql": (corrected sql if negative)}')
corrector = json.loads(mock.answer_call_site(corrector_prompt)[0])
check("LLMSqlCorrector：返回可解析 opinion JSON",
      corrector.get("opinion") in ("POSITIVE", "NEGATIVE"), str(corrector))

physical_prompt = ("#Role: You are a senior database performance optimization expert "
                   "experienced in SQL tuning.\n\n#OriginalSQL: SELECT 1")
physical = json.loads(mock.answer_call_site(physical_prompt)[0])
check("LLMPhysicalSqlCorrector：返回可解析 opinion JSON",
      physical.get("opinion") in ("POSITIVE", "NEGATIVE"), str(physical))

di_answer, di_hit = mock.answer_call_site(
    "#Role: You are a data expert who communicates with business users everyday.\n"
    "#Question:q #Data:d #Answer:")
check("DataInterpretProcessor：标记命中且返回非空可读文本", di_hit is True and len(di_answer) > 0)

er_answer, er_hit = mock.answer_call_site(
    "#Role: You are a data business partner who closely interacts with business people.\n"
    "#Input: q #Response: ")
check("ErrorMsgRewriteProcessor：标记命中且返回非空可读文本", er_hit is True and len(er_answer) > 0)

# ---- 4. 分支优先级 ----
check("优先级：S2SQL prompt 不被调用点分流误捕", mock.answer_call_site(
    s2sql_body("各公司名称的探测金额是多少")["messages"][0]["content"]) is None)
# 原样回显分支在 do_POST 内：无任何标记的自由文本 → answer_call_site 为 None，
# 即走原样回显（多轮改写恒等变换 / PlainTextExecutor 闲聊直答固定文本回显）
check("无标记自由文本：不进调用点分流（走原样回显/恒等改写）",
      mock.answer_call_site("请把这句话原样改写") is None)

print()
if failures:
    print(f"自检失败：{len(failures)}/{checked} 项")
    for f in failures:
        print(f"  - {f}")
    sys.exit(1)
print(f"自检通过：{checked}/{checked} 项。")
