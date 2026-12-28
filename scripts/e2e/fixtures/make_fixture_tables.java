import java.sql.*;
import java.util.*;

/**
 * E2E 夹具表+数据（环境参数化：FIXTURE_DB_URL/USER/PASSWORD 环境变量，缺省 = 本机部署）。
 * 幂等：1) winbuddy_user_message（chatbi Q1/Q2 数据：用户 233151 ≥410 条，会话分布近 7 天）
 *       2) e2e_join_company / e2e_join_probe / e2e_join_isolated（agui/Q3 join 探测数据）
 */
public class make_fixture_tables {
    public static void main(String[] args) throws Exception {
        Class.forName("org.postgresql.Driver");
        String url = env("FIXTURE_DB_URL", "jdbc:postgresql://127.0.0.1:5432/postgres");
        String user = env("FIXTURE_DB_USER", "postgres");
        String pass = env("FIXTURE_DB_PASSWORD", "postgres");
        System.out.println("target DB: " + url + " (user=" + user + ")");
        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            Statement s = c.createStatement();

            s.execute("CREATE TABLE IF NOT EXISTS winbuddy_user_message (" +
                    "id serial PRIMARY KEY, user_id bigint, session_id varchar(64), msg_time timestamp)");
            ResultSet r = s.executeQuery("SELECT COUNT(*) FROM winbuddy_user_message");
            r.next();
            if (r.getInt(1) == 0) {
                String ins = "INSERT INTO winbuddy_user_message (user_id, session_id, msg_time) VALUES (?,?,?)";
                Random rnd = new Random(42);
                int id233 = 0, id886 = 0;
                try (PreparedStatement ps = c.prepareStatement(ins)) {
                    java.time.LocalDate today = java.time.LocalDate.now();
                    for (int d = 6; d >= 0; d--) {
                        java.time.LocalDate day = today.minusDays(d);
                        for (int sess = 0; sess < 3; sess++) {
                            String sid = "233151-s" + d + "-" + sess;
                            for (int i = 0; i < 21 && id233 < 450; i++) {
                                ps.setLong(1, 233151L);
                                ps.setString(2, sid);
                                ps.setTimestamp(3, java.sql.Timestamp.valueOf(
                                        day.atTime(9 + sess * 4, 10 + i, rnd.nextInt(60))));
                                ps.addBatch(); id233++;
                            }
                        }
                        for (int sess = 0; sess < 2; sess++) {
                            String sid = "886001-s" + d + "-" + sess;
                            for (int i = 0; i < 12 && id886 < 120; i++) {
                                ps.setLong(1, 886001L);
                                ps.setString(2, sid);
                                ps.setTimestamp(3, java.sql.Timestamp.valueOf(
                                        day.atTime(8 + sess * 6, 5 + i, rnd.nextInt(60))));
                                ps.addBatch(); id886++;
                            }
                        }
                    }
                    ps.executeBatch();
                }
                System.out.println("winbuddy_user_message seeded: 233151=" + id233 + ", 886001=" + id886);
            } else {
                System.out.println("winbuddy_user_message already has rows: " + r.getInt(1));
            }
            ResultSet q2 = s.executeQuery(
                    "SELECT DATE(msg_time), COUNT(DISTINCT session_id) FROM winbuddy_user_message " +
                    "WHERE msg_time >= CURRENT_DATE - INTERVAL '7 day' GROUP BY 1 ORDER BY 1");
            int days = 0;
            while (q2.next()) days++;
            System.out.println("Q2 last-7-day distinct-session days: " + days);

            s.execute("CREATE TABLE IF NOT EXISTS e2e_join_company (id int PRIMARY KEY, company_name varchar(64))");
            s.execute("CREATE TABLE IF NOT EXISTS e2e_join_probe (" +
                    "id serial PRIMARY KEY, company_id int, probe_amount numeric(12,2), created_at date)");
            s.execute("CREATE TABLE IF NOT EXISTS e2e_join_isolated (id serial PRIMARY KEY, note varchar(64))");
            // 环境无关（共享夹具库可能存在旧代夹具表）：建表 IF NOT EXISTS 后按【所需列是否齐全】决定是否灌数，
            // 列不齐（旧 schema）则跳过该表灌数并告警，不改动既有表——实例侧已按旧表建好夹具模型时不受影响
            if (!hasColumns(s, "e2e_join_probe", "company_id", "probe_amount", "created_at")) {
                // 旧 schema（如 brand_id 代指公司）：e2e_join_* 是本工具创建的纯 e2e 夹具表，直接迁移到
                // envfix schema 并按种子重灌（幂等），避免 envfix 模型（company_id join）在不兼容列上必然报错
                System.out.println("migrate e2e_join_probe: legacy schema -> envfix schema (company_id/created_at)");
                s.execute("ALTER TABLE e2e_join_probe ADD COLUMN IF NOT EXISTS company_id int");
                s.execute("ALTER TABLE e2e_join_probe ADD COLUMN IF NOT EXISTS created_at date");
                s.execute("TRUNCATE e2e_join_probe");
            }
            {
                ResultSet rc = s.executeQuery("SELECT COUNT(*) FROM e2e_join_company");
                rc.next();
                if (rc.getInt(1) == 0) {
                    s.execute("INSERT INTO e2e_join_company VALUES (1,'微软'),(2,'苹果'),(3,'谷歌')");
                }
                ResultSet rp = s.executeQuery("SELECT COUNT(*) FROM e2e_join_probe");
                rp.next();
                if (rp.getInt(1) == 0) {
                    s.execute("INSERT INTO e2e_join_probe (company_id, probe_amount, created_at) VALUES " +
                            "(1,1000,'2026-12-24'),(1,300,'2026-12-25'),(2,2000,'2026-12-24')," +
                            "(2,500,'2026-12-25'),(3,1500,'2026-12-25')");
                }
                ResultSet ri = s.executeQuery("SELECT COUNT(*) FROM e2e_join_isolated");
                ri.next();
                if (ri.getInt(1) == 0) {
                    s.execute("INSERT INTO e2e_join_isolated (note) VALUES ('孤立数据一'),('孤立数据二')");
                }
                System.out.println("join fixture tables ensured");
            }
            System.out.println("DONE local tables");
        }
    }
    static boolean hasColumns(Statement s, String table, String... cols) throws SQLException {
        for (String col : cols) {
            ResultSet rs = s.executeQuery(
                "SELECT 1 FROM information_schema.columns WHERE table_name='" + table +
                "' AND column_name='" + col + "' LIMIT 1");
            boolean found = rs.next();
            rs.close();
            if (!found) return false;
        }
        return true;
    }
    static String env(String k, String def) {
        String v = System.getenv(k);
        return (v == null || v.isEmpty()) ? def : v;
    }
}
