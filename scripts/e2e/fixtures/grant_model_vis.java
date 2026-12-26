import java.sql.*;

/**
 * 夹具模型可见性授权（环境参数化：FIXTURE_DB_* 环境变量，缺省 = 本机部署）。
 * 按【名称前缀】匹配（环境无关，不依赖具体 id）：
 *   winbuddy % / E2E join % 三类夹具模型 → is_open=1，admin/viewer 追加 e2e_bot。
 * 关键性：夹具模型的 admin 列若为空，语义校验对非管理员用户会丢指标列
 * （症状：chatbi Q1 queryState=SUCCESS 但结果 0 行/缺计数列）。
 */
public class grant_model_vis {
    public static void main(String[] args) throws Exception {
        Class.forName("org.postgresql.Driver");
        String url = env("FIXTURE_DB_URL", "jdbc:postgresql://127.0.0.1:5432/postgres");
        String user = env("FIXTURE_DB_USER", "postgres");
        String pass = env("FIXTURE_DB_PASSWORD", "postgres");
        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            Statement s = c.createStatement();
            int n = s.executeUpdate(
                "UPDATE s2_model SET is_open = 1, " +
                "admin = CASE WHEN admin IS NULL OR admin = 'null' THEN '[\"admin\",\"e2e_bot\"]' " +
                "            WHEN admin NOT LIKE '%e2e_bot%' THEN regexp_replace(admin, '\\]$', ',\"e2e_bot\"]') " +
                "            ELSE admin END, " +
                "viewer = CASE WHEN viewer IS NULL OR viewer = 'null' THEN '[\"e2e_bot\"]' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN regexp_replace(viewer, '\\]$', ',\"e2e_bot\"]') " +
                "             ELSE viewer END " +
                "WHERE (name LIKE 'winbuddy %' OR name LIKE 'E2E join %')");
            System.out.println("granted model vis for rows: " + n);
            // demo 数据可见性（新库种子自带 admin,tom,jack，无 e2e_bot）：
            // 不授权则 e2e_bot 看不到超音数等 demo 模型/LLM 列表 → agui 单值指标卡 + management /llm 用例失败
            int m = s.executeUpdate(
                "UPDATE s2_model SET viewer = CASE WHEN viewer IS NULL OR viewer = 'null' OR viewer = '' THEN '[\"e2e_bot\"]' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN regexp_replace(viewer, '\\]$', ',\"e2e_bot\"]') " +
                "             ELSE viewer END " +
                "WHERE id <= 7 AND name NOT LIKE 'winbuddy %' AND name NOT LIKE 'E2E join %'");
            int cm = s.executeUpdate(
                "UPDATE s2_chat_model SET viewer = CASE WHEN viewer IS NULL OR viewer = 'null' OR viewer = '' THEN '[\"e2e_bot\"]' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN regexp_replace(viewer, '\\]$', ',\"e2e_bot\"]') " +
                "             ELSE viewer END");
            int ag = s.executeUpdate(
                "UPDATE s2_agent SET viewer = CASE WHEN viewer IS NULL OR viewer = 'null' OR viewer = '' THEN '[\"e2e_bot\"]' " +
                "             WHEN viewer NOT LIKE '%e2e_bot%' THEN regexp_replace(viewer, '\\]$', ',\"e2e_bot\"]') " +
                "             ELSE viewer END " +
                "WHERE id <= 6");
            System.out.println("granted demo vis: models=" + m + " chatModels=" + cm + " agents=" + ag);
        }
    }
    static String env(String k, String def) {
        String v = System.getenv(k);
        return (v == null || v.isEmpty()) ? def : v;
    }
}
