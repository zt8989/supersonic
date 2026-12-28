import java.sql.*;
import java.nio.file.*;
import java.util.*;

/**
 * LLM golden 精样提取（环境无关，accept item 31 + REWRITE_MULTI_TURN 覆盖）。
 *
 * 从共享夹具库提取 e2e 覆盖问法的每次 LLM 调用真实返回，生成 golden 精样 JSON
 * （scripts/e2e/fixtures/golden/llm-golden.json），供 s2sql_mock.py 回放与一致性校验：
 *   - thinking 文本（s2_chat_node a2ui update_data_model thinking.text）
 *   - SQL 三段（s2_chat_parse.parse_info.sqlInfo: parsedS2SQL / correctedS2SQL / querySQL）
 *   - 候选列表（parse_id / score / metrics / queryMode / dataSet）
 *   - 解析结果（query_state）
 *   - REWRITE_MULTI_TURN 改写金样：同一 run 的原始问法（s2_chat_query.query_text）与
 *     解析问法（s2_chat_parse.query_text，NL2SQLParser.rewriteMultiTurn 改写后的 queryText）
 *     相等 → mode=identity（恒等透传）；不等 → mode=rewrite（非透传，rewritten=解析问法）。
 * 数据来源走 host 侧 FIXTURE_DB_*（与 grant_model_vis.java 同一套环境变量，envfix 体系）；
 * 问法清单为 e2e spec 固定常量（各环境一致）；精样内只含 SQL/文本，无任何环境 host/端口。
 *
 * 用法：java -cp extract_golden.java:<pg_jar> extract_golden.java [输出路径]
 *   输出路径缺省 GOLDEN_OUTPUT 环境变量，再缺省 golden/llm-golden.json（相对 cwd）。
 */
public class extract_golden {

    /** e2e 覆盖问法（与 scripts/e2e 用例/HTTP 主链路常量一致，跨环境不变）。 */
    static final String[] QUESTIONS = {
        "哪位用户的消息最多?",
        "最近7天每天有多少会话？",
        "各公司名称的探测金额是多少",
        "超音数总数是多少",
        "各公司名称的探测金额对比如何",
        "最近一天各用户消息条数是多少",
        "艺人的粉丝数是多少",
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.postgresql.Driver");
        String url = env("FIXTURE_DB_URL", "jdbc:postgresql://127.0.0.1:5432/postgres");
        String user = env("FIXTURE_DB_USER", "postgres");
        String pass = env("FIXTURE_DB_PASSWORD", "postgres");
        String out = args.length > 0 ? args[0]
                : env("GOLDEN_OUTPUT", "golden/llm-golden.json");
        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            StringBuilder sb = new StringBuilder();
            sb.append("{\n  \"version\": 2,\n");
            sb.append("  \"_comment\": \"LLM golden 精样：e2e 覆盖问法的真实 LLM 返回（thinking/SQL 三段/候选/解析结果）+ REWRITE_MULTI_TURN 多轮改写金样（恒等透传/非透传）。")
              .append("由 scripts/e2e/fixtures/extract_golden.java 从夹具库提取；s2sql_mock.py 按 E2E_LLM_GOLDEN_FILE 回放；")
              .append("golden-replay.spec.ts 做逐字段一致性校验。环境无关：不含任何 host/端口。rewrites.mode=identity 表示改写为恒等透传（rewritten==question，夹具 prompt {{current_question}} 口径），mode=rewrite 表示非透传改写（rewritten 为解析后的完整问法，且必须命中 questions 金样以保证改写后 S2SQL 仍可零真实 LLM 回放）。\",\n");
            sb.append("  \"questions\": [\n");
            boolean firstQ = true;
            for (String q : QUESTIONS) {
                List<String> rows = new ArrayList<>();
                // 只取该问法【最近一次 run】的候选：共享库跨多轮 e2e 历史累积，golden 必须
                // 反映当前 mock/LLM 行为（随代码/夹具演进重跑提取即可刷新）
                PreparedStatement ps = c.prepareStatement(
                    "SELECT p.parse_id, " +
                    " p.parse_info::jsonb->'sqlInfo'->>'parsedS2SQL' AS parsed, " +
                    " p.parse_info::jsonb->'sqlInfo'->>'correctedS2SQL' AS corrected, " +
                    " p.parse_info::jsonb->'sqlInfo'->>'querySQL' AS query_sql, " +
                    " p.parse_info::jsonb->>'score' AS score, " +
                    " p.parse_info::jsonb->>'queryMode' AS qmode, " +
                    " p.parse_info::jsonb->'dataSet'->>'name' AS dsname, " +
                    " COALESCE((SELECT string_agg(m, ',') FROM jsonb_array_elements_text(p.parse_info::jsonb->'metrics') m), '') AS metrics " +
                    "FROM s2_chat_parse p JOIN s2_chat_query q ON q.question_id = p.question_id " +
                    "WHERE p.query_text = ? AND p.question_id = (" +
                    "  SELECT max(question_id) FROM s2_chat_parse WHERE query_text = ?) " +
                    "ORDER BY p.parse_id");
                ps.setString(1, q);
                ps.setString(2, q);
                ResultSet rs = ps.executeQuery();
                List<String> cands = new ArrayList<>();
                String firstParsed = null;
                while (rs.next()) {
                    String parsed = rs.getString("parsed");
                    if (firstParsed == null) firstParsed = parsed;
                    cands.add(candJson(rs.getInt("parse_id"), rs.getString("score"),
                            rs.getString("qmode"), rs.getString("dsname"), rs.getString("metrics"),
                            parsed, rs.getString("corrected"), rs.getString("query_sql")));
                }
                if (cands.isEmpty()) {
                    System.out.println("SKIP (no parse rows): " + q);
                    continue;
                }
                // thinking 文本：任一会话树该问法 a2ui update_data_model thinking.text
                String thinking = thinkingText(c, q);
                // 解析结果：query_state（1=SUCCESS）
                int queryState = queryState(c, q);
                if (!firstQ) sb.append(",\n");
                firstQ = false;
                sb.append("    {\n");
                sb.append("      \"question\": ").append(qstr(q)).append(",\n");
                sb.append("      \"thinkingText\": ").append(qstr(thinking)).append(",\n");
                sb.append("      \"queryState\": \"").append(queryState == 1 ? "SUCCESS" : "STATE_" + queryState).append("\",\n");
                sb.append("      \"llmSql\": ").append(qstr(firstParsed)).append(",\n");
                sb.append("      \"candidates\": [\n");
                for (int i = 0; i < cands.size(); i++) {
                    sb.append("        ").append(cands.get(i));
                    if (i < cands.size() - 1) sb.append(",");
                    sb.append("\n");
                }
                sb.append("      ]\n");
                sb.append("    }");
                System.out.println("OK: " + q + " candidates=" + cands.size());
            }
            sb.append("\n  ]");
            // ---- rewrites 段：REWRITE_MULTI_TURN 改写金样（恒等透传/非透传） ----
            // 同一 run 内原始问法（s2_chat_query.query_text）与解析问法（s2_chat_parse.query_text）
            // 相等 → identity（夹具 {{current_question}} 透传口径）；不等 → rewrite（非透传，
            // rewritten=解析问法；回放侧要求其命中 questions 金样，保证改写后 S2SQL 仍零真实 LLM）。
            // 提取不到的非透传契约金样从上一份 golden 保留合并：DB 无非透传 run 时提取只会产出
            // identity，直接覆盖会丢失非透传回放覆盖（mock 的 rewrite 模式金样）。
            List<String[]> rewrites = new ArrayList<>();
            for (String q : QUESTIONS) {
                String rewritten = latestParseQueryText(c, q);
                if (rewritten == null) {
                    System.out.println("SKIP rewrite (no parse rows): " + q);
                    continue;
                }
                String mode = rewritten.equals(q) ? "identity" : "rewrite";
                rewrites.add(new String[]{q, rewritten, mode});
                System.out.println("OK rewrite: " + q + " -> " + mode);
            }
            Set<String> seen = new HashSet<>();
            for (String[] r : rewrites) seen.add(r[0]);
            for (String[] prev : previousRewriteGoldens(out)) {
                if (seen.add(prev[0])) {
                    rewrites.add(new String[]{prev[0], prev[1], "rewrite"});
                    System.out.println("KEEP rewrite contract golden (from previous golden): " + prev[0]);
                }
            }
            sb.append(",\n  \"rewrites\": [\n");
            for (int i = 0; i < rewrites.size(); i++) {
                String[] r = rewrites.get(i);
                if (i > 0) sb.append(",\n");
                sb.append("    { \"question\": ").append(qstr(r[0]))
                  .append(", \"rewritten\": ").append(qstr(r[1]))
                  .append(", \"mode\": \"").append(r[2]).append("\" }");
            }
            sb.append("\n  ]\n}\n");
            Files.createDirectories(Paths.get(out).getParent());
            Files.writeString(Paths.get(out), sb.toString());
            System.out.println("written: " + out);
        }
    }

    /** 上一份 golden 中 mode=rewrite 的非透传契约金样（DB 无非透传 run 时提取不到，
     *  保留以免回放侧失去非透传覆盖）；读不到/解析失败返回空列表（不阻塞提取）。 */
    static List<String[]> previousRewriteGoldens(String out) {
        List<String[]> kept = new ArrayList<>();
        try {
            String prev = Files.readString(Paths.get(out));
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "\\{\\s*\"question\":\\s*(\"(?:[^\"\\\\]|\\\\.)*\"),\\s*\"rewritten\":\\s*(\"(?:[^\"\\\\]|\\\\.)*\"),\\s*\"mode\":\\s*\"rewrite\"\\s*\\}")
                    .matcher(prev);
            while (m.find()) {
                kept.add(new String[]{unqstr(m.group(1)), unqstr(m.group(2))});
            }
        } catch (Exception e) {
            System.out.println("no previous golden to merge rewrites from: " + out);
        }
        return kept;
    }

    /** qstr 的逆运算：JSON 字符串字面量 → 原文。 */
    static String unqstr(String s) {
        String body = s.substring(1, s.length() - 1);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < body.length(); i++) {
            char ch = body.charAt(i);
            if (ch == '\\' && i + 1 < body.length()) {
                char n = body.charAt(++i);
                switch (n) {
                    case '"': b.append('"'); break;
                    case '\\': b.append('\\'); break;
                    case 'n': b.append('\n'); break;
                    case 'r': b.append('\r'); break;
                    case 't': b.append('\t'); break;
                    case 'u':
                        b.append((char) Integer.parseInt(body.substring(i + 1, i + 5), 16));
                        i += 4;
                        break;
                    default: b.append(n);
                }
            } else {
                b.append(ch);
            }
        }
        return b.toString();
    }

    static String candJson(int parseId, String score, String qmode, String dsname,
            String metrics, String parsed, String corrected, String querySql) {
        StringBuilder b = new StringBuilder();
        b.append("{ \"parseId\": ").append(parseId);
        b.append(", \"score\": ").append(score == null ? "null" : score.trim());
        b.append(", \"queryMode\": ").append(qstr(qmode));
        b.append(", \"dataSet\": ").append(qstr(dsname));
        b.append(", \"metrics\": [");
        if (metrics != null && !metrics.isEmpty()) {
            String[] ms = metrics.split(",");
            for (int i = 0; i < ms.length; i++) {
                if (i > 0) b.append(", ");
                b.append(qstr(ms[i].trim()));
            }
        }
        b.append(" ],");
        b.append(" \"sqlInfo\": { \"parsedS2SQL\": ").append(qstr(parsed));
        b.append(", \"correctedS2SQL\": ").append(qstr(corrected));
        b.append(", \"querySQL\": ").append(qstr(querySql));
        b.append(" } }");
        return b.toString();
    }

    static String thinkingText(Connection c, String q) throws Exception {
        PreparedStatement ps = c.prepareStatement(
            "SELECT n.payload::jsonb->'body'->'value'->'thinking'->>'text' AS t " +
            "FROM s2_chat_node n JOIN s2_chat_parse p ON p.chat_id = n.chat_id " +
            "WHERE p.query_text = ? AND n.type = 'custom' " +
            "AND n.payload::text LIKE '%update_data_model%' " +
            "AND n.payload::jsonb->'body'->'value'->'thinking'->>'text' IS NOT NULL " +
            "ORDER BY n.seq LIMIT 1");
        ps.setString(1, q);
        ResultSet rs = ps.executeQuery();
        return rs.next() ? rs.getString(1) : "";
    }

    static int queryState(Connection c, String q) throws Exception {
        PreparedStatement ps = c.prepareStatement(
            "SELECT query_state FROM s2_chat_query WHERE query_text = ? ORDER BY question_id DESC LIMIT 1");
        ps.setString(1, q);
        ResultSet rs = ps.executeQuery();
        return rs.next() ? rs.getInt(1) : -1;
    }

    /** 最近一次 run 的解析问法（改写后的 queryText）：无 parse 行返回 null；
     *  多 parse 行取最小 parse_id 对应行（与 questions 段同 run）。
     *  run 以原始问法定位（s2_chat_query.query_text 在解析前落库，不受改写影响；
     *  s2_chat_parse.query_text 是 rewriteMultiTurn 改写后的解析问法）。 */
    static String latestParseQueryText(Connection c, String q) throws Exception {
        PreparedStatement ps = c.prepareStatement(
            "SELECT p.query_text FROM s2_chat_parse p WHERE p.question_id = (" +
            "  SELECT max(question_id) FROM s2_chat_query WHERE query_text = ?) " +
            "ORDER BY p.parse_id LIMIT 1");
        ps.setString(1, q);
        ResultSet rs = ps.executeQuery();
        return rs.next() ? rs.getString(1) : null;
    }

    /** JSON 字符串字面量（含转义），null/空 → ""。 */
    static String qstr(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch));
                    else b.append(ch);
            }
        }
        return b.append('"').toString();
    }

    static String env(String k, String def) {
        String v = System.getenv(k);
        return (v == null || v.isEmpty()) ? def : v;
    }
}
