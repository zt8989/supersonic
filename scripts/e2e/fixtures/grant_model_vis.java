import java.sql.*;

/**
 * 夹具模型可见性授权（环境参数化：FIXTURE_DB_* 环境变量，缺省 = 本机部署）。
 * 按【名称前缀】匹配（环境无关，不依赖具体 id）：
 *   winbuddy % / E2E join % 三类夹具模型 → is_open=1，admin/viewer 追加 e2e_bot。
 * 关键性：夹具模型的 admin 列若为空，语义校验对非管理员用户会丢指标列
 * （症状：chatbi Q1 queryState=SUCCESS 但结果 0 行/缺计数列）。
 *
 * 空列回归修复（2026-12-26 record 第 1 轮验收暴露）：demo 种子里 viewer/admin 可能是
 * 空串、'null' 或空数组 '[]'/'[ ]'。旧实现只防了 NULL/'null'/''，空数组会走
 * regexp_replace 追加路径写出 [,"e2e_bot"] —— 非法 JSON，AgentServiceImpl.convert 的
 * JsonUtil.toList 解析直接抛异常 → getAgents 500 → 全部浏览器用例挂。
 * 现在统一处理：
 *   1) 空/blank/'null'/空数组（仅空白内的 []）视为"空列"→ 写入合法完整数组；
 *   2) 追加前先把历史遗留的 [,"…"] 坏形态自愈（剥掉数组首部多余逗号/空白）；
 *   3) 授权完成后对三表两列做 jsonb 强转回归检查，任何非法 JSON 直接失败报错。
 */
public class grant_model_vis {
    public static void main(String[] args) throws Exception {
        Class.forName("org.postgresql.Driver");
        String url = env("FIXTURE_DB_URL", "jdbc:postgresql://127.0.0.1:5432/postgres");
        String user = env("FIXTURE_DB_USER", "postgres");
        String pass = env("FIXTURE_DB_PASSWORD", "postgres");
        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            Statement s = c.createStatement();
            // 0) 自愈历史坏形态：'[,"x"]' / '[ , "x"]' → 剥掉数组首部逗号（合法化后再走授权）
            int healed = 0;
            for (String t : new String[] {"s2_model", "s2_chat_model", "s2_agent"}) {
                for (String col : new String[] {"admin", "viewer"}) {
                    healed += s.executeUpdate(
                        "UPDATE " + t + " SET " + col + " = regexp_replace(" + col + ", '^\\[\\s*,\\s*', '[') " +
                        "WHERE " + col + " ~ '^\\[\\s*,'");
                }
            }
            if (healed > 0) {
                System.out.println("healed malformed leading-comma arrays: " + healed + " cell(s)");
            }
            int n = s.executeUpdate(
                "UPDATE s2_model SET is_open = 1, " +
                "admin = CASE WHEN " + emptyCol("admin") + " THEN '[\"admin\",\"e2e_bot\"]' " +
                "            WHEN admin NOT LIKE '%e2e_bot%' THEN regexp_replace(admin, '\\]$', ',\"e2e_bot\"]') " +
                "            ELSE admin END, " +
                "viewer = CASE WHEN " + emptyCol("viewer") + " THEN '[\"e2e_bot\"]' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN regexp_replace(viewer, '\\]$', ',\"e2e_bot\"]') " +
                "             ELSE viewer END " +
                "WHERE (name LIKE 'winbuddy %' OR name LIKE 'E2E join %')");
            System.out.println("granted model vis for rows: " + n);
            // demo 数据可见性（新库种子自带 admin,tom,jack，无 e2e_bot）： 
            // 不授权则 e2e_bot 看不到超音数等 demo 模型/LLM 列表 → agui 单值指标卡 + management /llm 用例失败
            int m = s.executeUpdate(
                "UPDATE s2_model SET viewer = CASE WHEN " + emptyCol("viewer") + " THEN '[\"e2e_bot\"]' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN regexp_replace(viewer, '\\]$', ',\"e2e_bot\"]') " +
                "             ELSE viewer END " +
                "WHERE id <= 7 AND name NOT LIKE 'winbuddy %' AND name NOT LIKE 'E2E join %'");
            int cm = s.executeUpdate(
                "UPDATE s2_chat_model SET viewer = CASE WHEN " + emptyCol("viewer") + " THEN '[\"e2e_bot\"]' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN regexp_replace(viewer, '\\]$', ',\"e2e_bot\"]') " +
                "             ELSE viewer END");
            int ag = s.executeUpdate(
                "UPDATE s2_agent SET viewer = CASE WHEN " + emptyCol("viewer") + " THEN '[\"e2e_bot\"]' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN regexp_replace(viewer, '\\]$', ',\"e2e_bot\"]') " +
                "             ELSE viewer END " +
                "WHERE id <= 6");
            System.out.println("granted demo vis: models=" + m + " chatModels=" + cm + " agents=" + ag);
            // 回归检查：三表两列全部值必须可 jsonb 强转（非法 JSON 在此抛错，授权视为失败）
            checkJsonColumns(s);
        }
    }

    /** 空列判定：NULL / blank / 字面 'null' / 空数组（'[]'、'[ ]' 等仅空白差异）。 */
    static String emptyCol(String col) {
        return "(" + col + " IS NULL OR btrim(" + col + ") IN ('null', '') "
                + "OR btrim(" + col + ") ~ '^\\[\\s*\\]$')";
    }

    /**
     * 空列回归检查：对 s2_model / s2_chat_model / s2_agent 的 admin、viewer 逐格做 ::jsonb
     * 强转（'null' 字面量 / '[]' / 正常数组均合法；[,"x"] 这类坏形态在 cast 处直接抛
     * SQLException）。任何一格非法即整批失败——历史上正是这种坏形态把 getAgents 打成 500。
     */
    static void checkJsonColumns(Statement s) throws Exception {
        String[][] tableCols = {
            {"s2_model", "admin"}, {"s2_model", "viewer"},
            {"s2_chat_model", "admin"}, {"s2_chat_model", "viewer"},
            {"s2_agent", "admin"}, {"s2_agent", "viewer"},
        };
        int validated = 0;
        for (String[] tc : tableCols) {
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
        System.out.println("regression check ok: " + validated + " cell(s) are valid JSON arrays/values");
    }

    static String env(String k, String def) {
        String v = System.getenv(k);
        return (v == null || v.isEmpty()) ? def : v;
    }
}
