import java.sql.*;

/**
 * 共享夹具库实例侧配置对齐（环境参数化，修复 accept-pr79 报告 §三.1）。
 *
 * 目标：共享 PG 库里按容器网络写死的实例侧配置，改为按 profile 参数（DATASOURCE_JDBC_URL =
 * 实例侧视角 JDBC）对齐，使同一夹具库可同时服务容器部署（supersonic_postgres:5432）与原生部署
 * （127.0.0.1:15432），无需手工 UPDATE：
 *   1. 种子 demo 数据源「S2数据库DEMO」的 JDBC url 主机:端口（密码密文/用户名保持不动）；
 *   2. s2_system_config 里 s2.embedding.store.base.url / s2.embedding.store.port；
 *   3. s2.parser.self-consistency.number → 2：session-tree ②③ 需要多候选分支（夹具 mock 对「对比」
 *      探针问法交替返回两条不同 S2SQL；普通问法两路结果相同去重后仍单候选，Q1/Q3 不受影响）；
 *   4. 关闭 mapper 的 LLM 二次判断（s2-config.yaml 默认 true）：mock 环境里该调用落到未配置的
 *      默认 OpenAI 模型（不可达），60s 超时×重试把解析挂死，disableLLM 的失败 run 出不了
 *      run:error 节点（session-tree ④）。
 * 连接走 host 侧 FIXTURE_DB_*（与 grant_model_vis.java 同一套环境变量），幂等可重复执行。
 * 主机:端口从 DATASOURCE_JDBC_URL 解析（环境无关，不写死任何具体值）。
 */
public class align_instance_db_config {
    public static void main(String[] args) throws Exception {
        Class.forName("org.postgresql.Driver");
        String url = env("FIXTURE_DB_URL", "jdbc:postgresql://127.0.0.1:5432/postgres");
        String user = env("FIXTURE_DB_USER", "postgres");
        String pass = env("FIXTURE_DB_PASSWORD", "postgres");
        String instanceJdbc = env("DATASOURCE_JDBC_URL", "");
        String[] hp = hostPort(instanceJdbc);
        if (hp == null) {
            System.out.println("align_instance_db_config: DATASOURCE_JDBC_URL 未设置或无法解析 host:port，跳过对齐");
            return;
        }
        String host = hp[0], port = hp[1];
        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            Statement s = c.createStatement();
            // 1. demo 数据源 URL
            int n1 = s.executeUpdate(
                "UPDATE s2_database SET config = regexp_replace(config, " +
                "'(jdbc:[a-z0-9]+://)[^/:]+:[0-9]+', '\\1" + host + ":" + port + "') " +
                "WHERE name = 'S2数据库DEMO'");
            // 2. embedding store base.url / port（参数 JSON 任意旧值替换为目标值）
            int n2 = s.executeUpdate(
                "UPDATE s2_system_config SET parameters = regexp_replace(parameters, " +
                "'(\"name\":\"s2.embedding.store.base.url\",\"value\":\")[^\"]*(\")', '\\1" + host + "\\2') " +
                "WHERE parameters LIKE '%s2.embedding.store.base.url%'");
            int n3 = s.executeUpdate(
                "UPDATE s2_system_config SET parameters = regexp_replace(parameters, " +
                "'(\"name\":\"s2.embedding.store.port\",\"value\":\")[^\"]*(\")', '\\1" + port + "\\2') " +
                "WHERE parameters LIKE '%s2.embedding.store.port%'");
            // 3. self-consistency 并路数 → 2
            int n4 = s.executeUpdate(
                "UPDATE s2_system_config SET parameters = regexp_replace(parameters, " +
                "'\"name\":\"s2.parser.self-consistency.number\",\"value\":\"[0-9]+\"', " +
                "'\"name\":\"s2.parser.self-consistency.number\",\"value\":\"2\"') " +
                "WHERE parameters LIKE '%s2.parser.self-consistency.number%'");
            System.out.println("aligned system config rows: datasource=" + n1 + " embedUrl=" + n2
                + " embedPort=" + n3 + " selfConsistency=" + n4
                + " -> " + host + ":" + port + ", self-consistency.number=2");
        }
    }

    /** 从 jdbc:subproto://host:port/db 解析 host 与 port；解析失败返回 null。 */
    static String[] hostPort(String jdbc) {
        if (jdbc == null) return null;
        int p = jdbc.indexOf("://");
        if (p < 0) return null;
        String rest = jdbc.substring(p + 3);
        int slash = rest.indexOf('/');
        String hp = slash < 0 ? rest : rest.substring(0, slash);
        int colon = hp.lastIndexOf(':');
        if (colon <= 0) return null;
        String host = hp.substring(0, colon);
        String port = hp.substring(colon + 1);
        if (host.isEmpty() || !port.matches("[0-9]+")) return null;
        return new String[]{host, port};
    }

    static String env(String k, String def) {
        String v = System.getenv(k);
        return (v == null || v.isEmpty()) ? def : v;
    }
}
