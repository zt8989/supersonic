import java.sql.*;

/**
 * 夹具模型/助理可见性授权（环境参数化：FIXTURE_DB_* 环境变量，缺省 = 本机部署）。
 * 按【名称前缀】匹配（环境无关，不依赖具体 id）：
 *   winbuddy % / E2E join % 三类夹具模型 → is_open=1，admin/viewer 追加 e2e_bot。
 * 关键性：夹具模型的 admin 列若为空，语义校验对非管理员用户会丢指标列
 * （症状：chatbi Q1 queryState=SUCCESS 但结果 0 行/缺计数列）。
 *
 * 追加用户必须生成合法 JSON 数组（accept-pr79 复盘）：历史上对空数组 `[]` 直接把结尾 `]`
 * 替换成 `,"e2e_bot"]`，产生非法 JSON `[,"e2e_bot"]`，getAgentList 反序列化 500、整套 E2E 挂掉。
 * 统一走 appendUser() 的 CASE：空/NULL → '["e2e_bot"]'；已含 → 原样；非空 → 逗号追加。
 */
public class grant_model_vis {
    public static void main(String[] args) throws Exception {
        Class.forName("org.postgresql.Driver");
        String url = env("FIXTURE_DB_URL", "jdbc:postgresql://127.0.0.1:5432/postgres");
        String user = env("FIXTURE_DB_USER", "postgres");
        String pass = env("FIXTURE_DB_PASSWORD", "postgres");
        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            Statement s = c.createStatement();
            // 历史脏数据修复：'[,' 开头的非法 JSON 数组 → 恢复为合法数组（列名白名单，防注入）
            for (String col : new String[]{"viewer", "admin"}) {
                int fixed = s.executeUpdate(
                    "UPDATE s2_agent SET " + col + " = replace(" + col + ", '[,', '[\"') " +
                    "WHERE " + col + " LIKE '[,%'");
                fixed += s.executeUpdate(
                    "UPDATE s2_model SET " + col + " = replace(" + col + ", '[,', '[\"') " +
                    "WHERE " + col + " LIKE '[,%'");
                if (fixed > 0) System.out.println("repaired invalid '" + col + "' JSON arrays: " + fixed);
            }
            int n = s.executeUpdate(
                "UPDATE s2_model SET is_open = 1, " +
                "admin = " + appendUser("admin") + ", " +
                "viewer = " + appendUser("viewer") + " " +
                "WHERE (name LIKE 'winbuddy %' OR name LIKE 'E2E join %')");
            System.out.println("granted model vis for rows: " + n);
            // demo 数据可见性（新库种子自带 admin,tom,jack，无 e2e_bot）：
            // 不授权则 e2e_bot 看不到超音数等 demo 模型/LLM 列表 → agui 单值指标卡 + management /llm 用例失败
            int m = s.executeUpdate(
                "UPDATE s2_model SET viewer = " + appendUser("viewer") + " " +
                "WHERE id <= 7 AND name NOT LIKE 'winbuddy %' AND name NOT LIKE 'E2E join %'");
            int cm = s.executeUpdate(
                "UPDATE s2_chat_model SET viewer = " + appendUser("viewer"));
            int ag = s.executeUpdate(
                "UPDATE s2_agent SET viewer = " + appendUser("viewer") + " " +
                "WHERE id <= 6");
            System.out.println("granted demo vis: models=" + m + " chatModels=" + cm + " agents=" + ag);
        }
    }

    /** 向 PG 文本型 JSON 数组列追加 e2e_bot：空/NULL → '["e2e_bot"]'；已含 → 原样；非空 → 逗号追加（合法 JSON）。 */
    static String appendUser(String col) {
        return "CASE WHEN " + col + " IS NULL OR " + col + " IN ('null', '', '[]') THEN '[\"e2e_bot\"]' " +
               "WHEN " + col + " LIKE '%e2e_bot%' THEN " + col + " " +
               "WHEN " + col + " LIKE '[%' THEN regexp_replace(" + col + ", '\\]$', ',\"e2e_bot\"]') " +
               "ELSE " + col + " || ',e2e_bot' END";
    }

    static String env(String k, String def) {
        String v = System.getenv(k);
        return (v == null || v.isEmpty()) ? def : v;
    }
}
