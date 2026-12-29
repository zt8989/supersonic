import com.tencent.supersonic.common.calcite.Configuration;
import com.tencent.supersonic.common.pojo.enums.EngineType;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.pretty.SqlPrettyWriter;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * ORA-00907（缺失右括号）修复验证器：容器 Oracle 直连验证，环境无关（全部走环境变量）。
 *
 * <p>背景：owner 2026-12-28 进件数据集 join 模型案例。语义层最终执行 SQL 含
 * FROM (SELECT ...) AS t2 派生表别名 AS；Calcite 的 SqlAsOperator 按
 * dialect.allowsAs() 决定是否输出 AS。修复（commit 94ce23114）让
 * SemanticOracleDialect.allowsAs() 返回 false。
 *
 * <p>用法：把同一份 common jar（修复前 = 94ce23114^，修复后 = 94ce23114）分别放到
 * classpath 上各跑一次：
 * <pre>
 *   javac -encoding UTF-8 VerifyOra00907.java
 *   java -cp .:&lt;common.jar&gt;:&lt;common依赖cp&gt;:&lt;ojdbc11.jar&gt; VerifyOra00907
 * </pre>
 * 环境变量：
 *   ORACLE_JDBC_URL       默认 jdbc:oracle:thin:@//localhost:15216/FREEPDB1
 *   ORACLE_MWEIS_USER     默认 MWEIS
 *   ORACLE_MWEIS_PASSWORD 必填，无默认值（值见未入库的 docker/oracle-free/.env 中 MWEIS_SCHEMA_PASSWORD）
 * 输出：
 *   - 经方言管线（SqlParser + SqlPrettyWriter，与生产 SqlBuilder 同口径）渲染后的 SQL；
 *   - 该 SQL 在容器 Oracle 上的执行结果（EXEC_OK 行数/聚合值，或 EXEC_FAIL ORA-xxxxx）。
 * 判定：渲染含 ") AS T2" 且执行报 ORA-00907 = 复现修复前问题；
 *       渲染无表别名 AS 且执行返回期望聚合（rows=1 且各聚合值正确）= 修复生效。
 */
public class VerifyOra00907 {

    private static final String EXPECTED_UPDATE_DAY = "2026-12-01";
    private static final String EXPECTED_CREATE_DAY = "2026-12-01";
    private static final long EXPECTED_CREDIT_APPLY_CNT = 7L;
    private static final long EXPECTED_LOAN_APPLY_CNT = 7L;
    private static final BigDecimal EXPECTED_LOAN_AMOUNT = new BigDecimal("300000");
    private static final long EXPECTED_CUST_CNT = 5L;

    /** owner 2026-12-28 进件数据集 join 模型最终执行 SQL（原样，含 ROWNUM 行数包装）。 */
    private static final String OWNER_SQL =
            "WITH t_5 AS (SELECT t3.AMOUNT, t2.HX_ORG_CUS_ID, t2.CREATE_TIME, t2.UPDATE_TIME, "
                    + "t3.TASK_ID FROM (SELECT * FROM MWEIS.MWEIS_CREDIT_APPLY) AS t2 "
                    + "LEFT JOIN (SELECT * FROM MWEIS.MWEIS_LOAN_APPLY) AS t3 "
                    + "ON t2.HX_ORG_CUS_ID = t3.HX_ORG_CUS_ID) "
                    + "SELECT * FROM (SELECT TO_CHAR(TRUNC(UPDATE_TIME, 'DD'), 'YYYY-MM-DD'), "
                    + "TO_CHAR(TRUNC(CREATE_TIME, 'DD'), 'YYYY-MM-DD'), "
                    + "COUNT(TASK_ID) AS credit_apply_cnt, COUNT(TASK_ID) AS loan_apply_cnt, "
                    + "SUM(AMOUNT) AS loan_apply_amount, "
                    + "count(DISTINCT HX_ORG_CUS_ID) AS credit_apply_cust_cnt FROM t_5 "
                    + "WHERE CREATE_TIME >= TO_DATE('2026-12-01', 'YYYY-MM-DD') "
                    + "AND CREATE_TIME < TO_DATE('2026-12-02', 'YYYY-MM-DD') "
                    + "GROUP BY TO_CHAR(TRUNC(UPDATE_TIME, 'DD'), 'YYYY-MM-DD'), "
                    + "TO_CHAR(TRUNC(CREATE_TIME, 'DD'), 'YYYY-MM-DD')) WHERE ROWNUM <= 200";

    public static void main(String[] args) throws Exception {
        String url = env("ORACLE_JDBC_URL", "jdbc:oracle:thin:@//localhost:15216/FREEPDB1");
        String user = env("ORACLE_MWEIS_USER", "MWEIS");
        String password = requiredEnv("ORACLE_MWEIS_PASSWORD",
                "值见未入库的 docker/oracle-free/.env 中 MWEIS_SCHEMA_PASSWORD");

        String rendered = render(OWNER_SQL);
        String normalized = rendered.replaceAll("\\s+", " ").toUpperCase();
        boolean hasTableAliasAs =
                normalized.contains("MWEIS_CREDIT_APPLY) AS T2")
                        || normalized.contains("MWEIS_LOAN_APPLY) AS T3");
        System.out.println("=== RENDERED SQL (dialect pipeline, "
                + (hasTableAliasAs ? "CONTAINS table-alias AS (pre-fix form)"
                        : "no table-alias AS (fixed form)") + ") ===");
        System.out.println(rendered);
        System.out.println();

        try (Connection cn = DriverManager.getConnection(url, user, password);
             Statement st = cn.createStatement()) {
            try (ResultSet rs = st.executeQuery(rendered)) {
                System.out.println("=== EXEC_OK on " + url + " ===");
                int rows = 0;
                boolean allRowsExpected = true;
                while (rs.next()) {
                    rows++;
                    String updateDay = rs.getString(1);
                    String createDay = rs.getString(2);
                    long creditCnt = rs.getLong(3);
                    long loanCnt = rs.getLong(4);
                    BigDecimal amount = rs.getBigDecimal(5);
                    long custCnt = rs.getLong(6);
                    System.out.println("row " + rows + ": update_day=" + updateDay
                            + " create_day=" + createDay
                            + " credit_apply_cnt=" + creditCnt
                            + " loan_apply_cnt=" + loanCnt
                            + " loan_apply_amount=" + amount
                            + " credit_apply_cust_cnt=" + custCnt);
                    boolean rowExpected = EXPECTED_UPDATE_DAY.equals(updateDay)
                            && EXPECTED_CREATE_DAY.equals(createDay)
                            && creditCnt == EXPECTED_CREDIT_APPLY_CNT
                            && loanCnt == EXPECTED_LOAN_APPLY_CNT
                            && amount != null
                            && amount.compareTo(EXPECTED_LOAN_AMOUNT) == 0
                            && custCnt == EXPECTED_CUST_CNT;
                    if (!rowExpected) {
                        allRowsExpected = false;
                    }
                }
                boolean resultOk = rows == 1 && allRowsExpected;
                System.out.println("rows=" + rows);
                if (hasTableAliasAs) {
                    System.out.println("VERDICT=unexpected: pre-fix rendering should have failed"
                            + " with ORA-00907");
                    System.exit(3);
                }
                if (!resultOk) {
                    System.out.println("VERDICT=UNEXPECTED_RESULT (expected rows=1 with "
                            + "update_day=" + EXPECTED_UPDATE_DAY
                            + " create_day=" + EXPECTED_CREATE_DAY
                            + " credit_apply_cnt=" + EXPECTED_CREDIT_APPLY_CNT
                            + " loan_apply_cnt=" + EXPECTED_LOAN_APPLY_CNT
                            + " loan_apply_amount=" + EXPECTED_LOAN_AMOUNT
                            + " credit_apply_cust_cnt=" + EXPECTED_CUST_CNT + ")");
                    System.exit(3);
                }
                System.out.println("VERDICT=FIX_OK (no table-alias AS, expected aggregate result returned)");
            } catch (SQLException e) {
                System.out.println("=== EXEC_FAIL on " + url + " ===");
                System.out.println("ORA error=" + e.getErrorCode()
                        + " sqlState=" + e.getSQLState()
                        + " msg=" + e.getMessage());
                if (hasTableAliasAs && e.getErrorCode() == 907) {
                    System.out.println("VERDICT=ORA_00907_REPRODUCED"
                            + " (missing right parenthesis, as expected pre-fix)");
                    System.exit(2);
                }
                System.out.println("VERDICT=UNEXPECTED_ORA_ERROR");
                System.exit(3);
            }
        }
    }

    /** 与 SqlDialectFactoryTest.toSql / 生产 SqlBuilder 相同的方言渲染管线。 */
    private static String render(String sql) throws Exception {
        SqlParser.Config parserConfig = Configuration.getParserConfig(EngineType.ORACLE);
        SqlNode sqlNode = SqlParser.create(sql, parserConfig).parseQuery();
        SqlPrettyWriter writer = new SqlPrettyWriter(Configuration.getSqlWriterConfig(EngineType.ORACLE));
        writer.setNeedWhitespace(false);
        sqlNode.unparse(writer, 0, 0);
        return writer.toString();
    }

    private static String env(String name, String def) {
        String v = System.getenv(name);
        return (v == null || v.isEmpty()) ? def : v;
    }

    private static String requiredEnv(String name, String hint) {
        String v = System.getenv(name);
        if (v == null || v.isEmpty()) {
            System.err.println("ERROR: 环境变量 " + name + " 未设置（" + hint + "）");
            System.exit(1);
        }
        return v;
    }
}
