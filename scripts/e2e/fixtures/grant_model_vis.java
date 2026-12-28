import java.sql.*;

/**
 * 夹具模型可见性授权（环境参数化：FIXTURE_DB_* 环境变量，缺省 = 本机部署）。
 * 按【名称前缀】匹配（环境无关，不依赖具体 id）：
 *   winbuddy % / E2E join % 三类夹具模型 → is_open=1，admin/viewer 追加 e2e_bot。
 * 关键性：夹具模型的 admin 列若为空，语义校验对非管理员用户会丢指标列
 * （症状：chatbi Q1 queryState=SUCCESS 但结果 0 行/缺计数列）。
 *
 * 三张表的列格式不同，授权必须按表区分（2026-12-26 record 验收修复）：
 *   - s2_model.admin/viewer   —— 纯逗号分隔（ModelConverter split(",")），写 JSON 会失效；
 *   - s2_chat_model.admin/viewer、s2_agent.admin/viewer —— JSON 数组（JsonUtil.toList）。
 *
 * 空列回归修复（record 第 1 轮验收暴露）：JSON 表的空串/'null'/空数组 '[]' 走旧 regexp
 * 追加会写出 [,"e2e_bot"] 非法 JSON → JsonUtil.toList 抛异常 → getAgents 500 →
 * 全部浏览器用例挂。现在：
 *   1) JSON 表：空/blank/'null'/空数组按"空列"写入完整合法数组；历史 [,"…"] 坏形态自愈；
 *   2) s2_model：纯逗号格式去重追加，先归一化首尾/连续逗号；
 *   3) 授权后按表格式做回归检查（JSON 列 ::jsonb 强转、s2_model 逗号列表形态校验），
 *      任何非法值整批失败报错。
 */
public class grant_model_vis {
    public static void main(String[] args) throws Exception {
        Class.forName("org.postgresql.Driver");
        String url = env("FIXTURE_DB_URL", "jdbc:postgresql://127.0.0.1:5432/postgres");
        String user = env("FIXTURE_DB_USER", "postgres");
        String pass = env("FIXTURE_DB_PASSWORD", "postgres");
        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            Statement s = c.createStatement();
            // 0a) 自愈 JSON 表历史坏形态：'[,"x"]' / '[ , "x"]' → 剥掉数组首部逗号
            int healed = 0;
            for (String t : new String[] {"s2_chat_model", "s2_agent"}) {
                for (String col : new String[] {"admin", "viewer"}) {
                    healed += s.executeUpdate(
                        "UPDATE " + t + " SET " + col + " = regexp_replace(" + col + ", '^\\[\\s*,\\s*', '[') " +
                        "WHERE " + col + " ~ '^\\[\\s*,'");
                }
            }
            // 0b) 归一化 s2_model 逗号列表：折叠连续逗号、去首尾逗号/空白；含旧脚本污染的 JSON 数组形态先转纯逗号
            for (String col : new String[] {"admin", "viewer"}) {
                healed += s.executeUpdate(
                    "UPDATE s2_model SET " + col + " = replace(regexp_replace(btrim(" + col + "), '^\\[\\s*|\\s*]$', '', 'g'), '\"', '') " +
                    "WHERE btrim(" + col + ") ~ '^\\[.*\\]$'");
            }
            for (String col : new String[] {"admin", "viewer"}) {
                healed += s.executeUpdate(
                    "UPDATE s2_model SET " + col + " = regexp_replace(regexp_replace(" + col + ", ',{2,}', ','), '^[,\\s]+|[\\s,]+$', '') " +
                    "WHERE " + col + " ~ '^[,\\s]+' OR " + col + " ~ '[\\s,]+$' OR " + col + " ~ ',{2,}'");
            }
            if (healed > 0) {
                System.out.println("healed malformed cells: " + healed);
            }
            // 1) 夹具模型（s2_model：纯逗号格式；is_open=1 让非管理员可见全列）
            int n = s.executeUpdate(
                "UPDATE s2_model SET is_open = 1, " +
                "admin = CASE WHEN " + blankCell("admin") + " THEN 'admin,e2e_bot' " +
                "            WHEN admin NOT LIKE '%e2e_bot%' THEN admin || ',e2e_bot' " +
                "            ELSE admin END, " +
                "viewer = CASE WHEN " + blankCell("viewer") + " THEN 'e2e_bot' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN viewer || ',e2e_bot' " +
                "             ELSE viewer END " +
                "WHERE (name LIKE 'winbuddy %' OR name LIKE 'E2E join %')");
            System.out.println("granted model vis for rows: " + n);
            // 2) demo 模型可见性（id<=7：超音数/歌手库等；不授权则 e2e_bot 解析不到 demo 数据集）
            int m = s.executeUpdate(
                "UPDATE s2_model SET viewer = CASE WHEN " + blankCell("viewer") + " THEN 'e2e_bot' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN viewer || ',e2e_bot' " +
                "             ELSE viewer END " +
                "WHERE id <= 7 AND name NOT LIKE 'winbuddy %' AND name NOT LIKE 'E2E join %'");
            // 3) chat model / agent（JSON 数组格式）
            int cm = s.executeUpdate(
                "UPDATE s2_chat_model SET viewer = CASE WHEN " + emptyJsonCell("viewer") + " THEN '[\"e2e_bot\"]' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN regexp_replace(viewer, '\\]$', ',\"e2e_bot\"]') " +
                "             ELSE viewer END");
            int ag = s.executeUpdate(
                "UPDATE s2_agent SET viewer = CASE WHEN " + emptyJsonCell("viewer") + " THEN '[\"e2e_bot\"]' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN regexp_replace(viewer, '\\]$', ',\"e2e_bot\"]') " +
                "             ELSE viewer END " +
                "WHERE id <= 6");
            System.out.println("granted demo vis: models=" + m + " chatModels=" + cm + " agents=" + ag);
            // 回归检查：按表格式校验，任何非法值整批失败
            checkFormats(s);
        }
    }

    /** 纯逗号列表空列判定（s2_model）：NULL / blank / 字面 'null'。 */
    static String blankCell(String col) {
        return "(" + col + " IS NULL OR btrim(" + col + ") IN ('null', ''))";
    }

    /** JSON 列空列判定（s2_chat_model / s2_agent）：NULL / blank / 'null' / 空数组（仅空白差异）。 */
    static String emptyJsonCell(String col) {
        return "(" + col + " IS NULL OR btrim(" + col + ") IN ('null', '') "
                + "OR btrim(" + col + ") ~ '^\\[\\s*\\]$')";
    }

    /**
     * 回归检查（按表格式）：
     *   - s2_model.admin/viewer：空或纯逗号列表（无括号/引号/空段）；
     *   - s2_chat_model、s2_agent 两列：空或合法 JSON（::jsonb 强转，坏形态在 cast 抛错）。
     * 历史事故：s2_agent.viewer 空数组被追加成 [,"e2e_bot"] → getAgents 500。
     */
    static void checkFormats(Statement s) throws Exception {
        int validated = 0;
        for (String col : new String[] {"admin", "viewer"}) {
            ResultSet rs = s.executeQuery(
                "SELECT count(*) FROM s2_model WHERE " + col + " IS NOT NULL AND btrim(" + col + ") <> '' "
                + "AND (btrim(" + col + ") LIKE '%[%' OR btrim(" + col + ") LIKE '%]%' "
                + "     OR btrim(" + col + ") LIKE '%\"%' OR btrim(" + col + ") LIKE '%,,%' "
                + "     OR btrim(" + col + ") LIKE ',%' OR btrim(" + col + ") LIKE '%,')");
            rs.next();
            int bad = rs.getInt(1);
            rs.close();
            if (bad > 0) {
                throw new IllegalStateException(
                    "[grant_model_vis] 回归检查失败：s2_model." + col + " 有 " + bad
                    + " 行存在非法逗号列表形态（含括号/引号/空段）。请修复后重跑授权。");
            }
        }
        // s2_chat_model.admin：应用按纯字符串消费（admin.equals(userName)），仅要求无 JSON 杂质
        {
            ResultSet rs = s.executeQuery(
                "SELECT count(*) FROM s2_chat_model WHERE admin IS NOT NULL AND btrim(admin) <> '' "
                + "AND (btrim(admin) LIKE '%[%' OR btrim(admin) LIKE '%]%')");
            rs.next();
            int badAdmin = rs.getInt(1);
            rs.close();
            if (badAdmin > 0) {
                throw new IllegalStateException(
                    "[grant_model_vis] 回归检查失败：s2_chat_model.admin 含 JSON 形态值"
                    + "（该列应用侧按纯字符串消费）。请修复后重跑授权。");
            }
        }
        for (String[] tc : new String[][] {{"s2_chat_model", "viewer"}, {"s2_agent", "admin"}, {"s2_agent", "viewer"}}) {
            String t = tc[0], col = tc[1];
            try {
                    ResultSet rs = s.executeQuery(
                        "SELECT count(*) FROM " + t + " WHERE " + col + " IS NOT NULL "
                        + "AND btrim(" + col + ") <> '' AND " + col + "::jsonb IS NOT NULL");
                    rs.next();
                    validated += rs.getInt(1);
                    rs.close();
                } catch (SQLException e) {
                    throw new IllegalStateException(
                        "[grant_model_vis] 回归检查失败：" + t + "." + col
                        + " 存在非法 JSON（如历史遗留 [,\"e2e_bot\"] 形态）：" + e.getMessage()
                        + "。请修复该列后重跑授权。", e);
            }
        }
        System.out.println("regression check ok: " + validated + " cell(s) format-valid");
    }

    static String env(String k, String def) {
        String v = System.getenv(k);
        return (v == null || v.isEmpty()) ? def : v;
    }
}
