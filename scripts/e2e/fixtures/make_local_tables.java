import java.sql.*;
import java.util.*;

/**
 * 本地夹具数据（PostgreSQL postgres 库，幂等）：
 * 1) winbuddy_user_message —— chatbi Q1/Q2 数据：用户 233151 消息数 ≥410；会话分布在最近 7 天
 * 2) e2e_join_company / e2e_join_probe / e2e_join_isolated —— agui/Q3 join 探测数据
 * 对应 setup-env.sh 的 mysql 段（本机无 docker/mysql，改用实例同款本地 PG）。
 */
public class make_local_tables {
    public static void main(String[] args) throws Exception {
        Class.forName("org.postgresql.Driver");
        String url = "jdbc:postgresql://127.0.0.1:5432/postgres";
        try (Connection c = DriverManager.getConnection(url, "postgres", "postgres")) {
            Statement s = c.createStatement();

            // ---- winbuddy 用户消息 ----
            s.execute("CREATE TABLE IF NOT EXISTS winbuddy_user_message (" +
                    "id serial PRIMARY KEY, user_id bigint, session_id varchar(64), msg_time timestamp)");
            ResultSet r = s.executeQuery("SELECT COUNT(*) FROM winbuddy_user_message");
            r.next();
            if (r.getInt(1) == 0) {
                // 用户 233151：450 条消息，最近 7 天每天 3 个会话，每会话约 21 条
                // 用户 886001：120 条消息，最近 7 天每天 2 个会话
                String ins = "INSERT INTO winbuddy_user_message (user_id, session_id, msg_time) VALUES (?,?,?)";
                Random rnd = new Random(42);
                int id233 = 0, id886 = 0;
                try (PreparedStatement ps = c.prepareStatement(ins)) {
                    java.time.LocalDate today = java.time.LocalDate.now();
                    for (int d = 6; d >= 0; d--) {
                        java.time.LocalDate day = today.minusDays(d);
                        for (int sess = 0; sess < 3; sess++) {
                            String sid = "233151-s" + d + "-" + sess;
                            int n = (sess == 2 && d == 0) ? 21 : 21 + (rnd.nextInt(3) - 1); // ~21 条/会话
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
            ResultSet q1 = s.executeQuery(
                    "SELECT user_id, COUNT(*) FROM winbuddy_user_message GROUP BY user_id ORDER BY 2 DESC");
            while (q1.next()) System.out.println("  Q1 数据: user=" + q1.getLong(1) + " msgs=" + q1.getInt(2));
            ResultSet q2 = s.executeQuery(
                    "SELECT DATE(msg_time), COUNT(DISTINCT session_id) FROM winbuddy_user_message " +
                    "WHERE msg_time >= CURRENT_DATE - INTERVAL '7 day' GROUP BY 1 ORDER BY 1");
            int days = 0;
            while (q2.next()) { days++; System.out.println("  Q2 数据: " + q2.getDate(1) + " sessions=" + q2.getInt(2)); }
            System.out.println("  Q2 近7天有数据的日期数: " + days);

            // ---- join 探测三表（同 setup-env.sh mysql 段数据） ----
            s.execute("CREATE TABLE IF NOT EXISTS e2e_join_company (id int PRIMARY KEY, company_name varchar(64))");
            s.execute("CREATE TABLE IF NOT EXISTS e2e_join_probe (" +
                    "id serial PRIMARY KEY, company_id int, probe_amount numeric(12,2), created_at date)");
            s.execute("CREATE TABLE IF NOT EXISTS e2e_join_isolated (id serial PRIMARY KEY, note varchar(64))");
            ResultSet rc = s.executeQuery("SELECT COUNT(*) FROM e2e_join_company");
            rc.next();
            if (rc.getInt(1) == 0) {
                s.execute("INSERT INTO e2e_join_company VALUES (1,'微软'),(2,'苹果'),(3,'谷歌')");
                s.execute("INSERT INTO e2e_join_probe (company_id, probe_amount, created_at) VALUES " +
                        "(1,1000,'2026-12-24'),(1,300,'2026-12-25'),(2,2000,'2026-12-24')," +
                        "(2,500,'2026-12-25'),(3,1500,'2026-12-25')");
                s.execute("INSERT INTO e2e_join_isolated (note) VALUES ('孤立数据一'),('孤立数据二')");
                System.out.println("join fixture tables seeded");
            } else {
                System.out.println("join fixture tables already seeded");
            }

            // ---- 艺人夹具表（thinking-levels 透传问答前提，同 setup-env.sh mysql 段数据） ----
            s.execute("CREATE TABLE IF NOT EXISTS e2e_artist (" +
                    "id int PRIMARY KEY, artist_name varchar(64), fan_count bigint, genre varchar(32))");
            ResultSet ra = s.executeQuery("SELECT COUNT(*) FROM e2e_artist");
            ra.next();
            if (ra.getInt(1) == 0) {
                s.execute("INSERT INTO e2e_artist VALUES (1,'周杰伦',80000000,'流行')," +
                        "(2,'邓紫棋',45000000,'流行'),(3,'凤凰传奇',60000000,'民族流行')");
                System.out.println("artist fixture table seeded");
            } else {
                System.out.println("artist fixture table already seeded");
            }
            System.out.println("DONE local tables");
        }
    }
}
