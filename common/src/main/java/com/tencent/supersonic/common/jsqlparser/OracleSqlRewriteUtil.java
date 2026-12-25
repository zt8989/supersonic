package com.tencent.supersonic.common.jsqlparser;

import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.Between;
import net.sf.jsqlparser.expression.operators.relational.ComparisonOperator;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.GreaterThan;
import net.sf.jsqlparser.expression.operators.relational.GreaterThanEquals;
import net.sf.jsqlparser.expression.operators.relational.MinorThan;
import net.sf.jsqlparser.expression.operators.relational.MinorThanEquals;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.WithItem;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Oracle SQL rewrites that cannot be expressed by the Calcite dialect layer alone.
 *
 * <p>
 * Two deterministic rewrites for Oracle targets:
 *
 * <ul>
 * <li>Row caps: Oracle has no MySQL-style LIMIT, and ANSI OFFSET/FETCH needs 12c+. A top-level
 * LIMIT / OFFSET / FETCH clause is converted to the classic ROWNUM / ROW_NUMBER() pagination forms
 * compatible with Oracle 11g and later. cap &gt; 0 additionally caps the rows (keeping the smaller
 * of the cap and an existing row count); cap &le; 0 only normalizes an existing clause.
 * <li>Date literals: a string literal such as '2026-12-01' compared against a date column is
 * subject to NLS_DATE_FORMAT-dependent implicit conversion (ORA-01861). Comparisons between a
 * column and a date-shaped string literal are rewritten to explicit TO_DATE / TO_TIMESTAMP calls.
 * </ul>
 *
 * <p>
 * Both rewrites fall back to the original SQL when the statement cannot be parsed.
 */
@Slf4j
public class OracleSqlRewriteUtil {

    private static final Pattern DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern DATETIME_PATTERN =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}(:\\d{2})?(\\.\\d{1,6})?$");
    private static final Pattern ROWNUM_CAP_PATTERN =
            Pattern.compile("ROWNUM\\s*<=\\s*(\\d+)", Pattern.CASE_INSENSITIVE);

    private OracleSqlRewriteUtil() {}

    /**
     * Normalizes (cap &le; 0) or applies (cap &gt; 0) a top-level row cap using ROWNUM /
     * ROW_NUMBER() forms compatible with Oracle 11g and later.
     */
    public static String rewriteRowLimit(String sql, long cap) {
        if (cap < 0 || StringUtils.isBlank(sql)) {
            return sql;
        }
        String trimmed = StringUtils.removeEnd(sql.trim(), ";");
        boolean alreadyRownumCapped = false;
        if (cap > 0) {
            Matcher rownumMatcher = ROWNUM_CAP_PATTERN.matcher(trimmed);
            alreadyRownumCapped = rownumMatcher.find();
            trimmed = shrinkExistingRownumCap(trimmed, cap);
        }
        try {
            Statement stmt = CCJSqlParserUtil.parse(trimmed);
            if (!(stmt instanceof Select)) {
                return sql;
            }
            Select select =
                    stmt instanceof ParenthesedSelect ? ((ParenthesedSelect) stmt).getSelect()
                            : (Select) stmt;
            if (!(select instanceof PlainSelect)) {
                // set operations and other non-plain top levels are left as-is
                return sql;
            }
            PlainSelect plainSelect = (PlainSelect) select;
            long rowCount = -1;
            long offsetValue = 0;
            if (plainSelect.getFetch() != null) {
                rowCount = plainSelect.getFetch().getRowCount();
            }
            if (plainSelect.getLimit() != null) {
                Limit limitClause = plainSelect.getLimit();
                if (limitClause.getRowCount() instanceof LongValue) {
                    long limitCount = ((LongValue) limitClause.getRowCount()).getValue();
                    rowCount = rowCount < 0 ? limitCount : Math.min(rowCount, limitCount);
                }
                if (limitClause.getOffset() instanceof LongValue) {
                    offsetValue = ((LongValue) limitClause.getOffset()).getValue();
                }
            }
            if (offsetValue <= 0 && plainSelect.getOffset() != null
                    && plainSelect.getOffset().getOffset() instanceof LongValue) {
                offsetValue = ((LongValue) plainSelect.getOffset().getOffset()).getValue();
            }
            if (rowCount < 0 && offsetValue <= 0 && (cap <= 0 || alreadyRownumCapped)) {
                // nothing to normalize, or the SQL already carries a ROWNUM cap
                return alreadyRownumCapped ? trimmed : sql;
            }
            if (rowCount < 0) {
                rowCount = cap;
            } else if (cap > 0) {
                rowCount = Math.min(rowCount, cap);
            }
            plainSelect.setLimit(null);
            plainSelect.setOffset(null);
            plainSelect.setFetch(null);
            // Oracle 不允许 WITH 子句出现在子查询里（ORA-32034）：包裹前把 WITH 提升到语句顶层，
            // 必须在生成 inner 之前摘除 WITH
            String withPrefix = hoistWithItems(select);
            String inner = plainSelect.toString();
            if (offsetValue > 0) {
                return withPrefix + wrapWithRowNumber(inner, plainSelect, offsetValue, rowCount);
            }
            return withPrefix
                    + String.format("SELECT * FROM (%s) WHERE ROWNUM <= %d", inner, rowCount);
        } catch (Exception e) {
            log.warn("failed to rewrite row limit for Oracle, keep the original SQL: {}", sql, e);
            return sql;
        }
    }

    /**
     * Oracle 不允许 WITH 子句出现在子查询里（ORA-32034）：包裹 ROWNUM / ROW_NUMBER 分页前， 把顶层 WITH 子句摘出来并返回其文本（如
     * {@code WITH t_1 AS (...), t_2 AS (...)}）， 由调用方拼在包裹后语句的最前面。无 WITH 时返回空串。
     */
    private static String hoistWithItems(Select select) {
        List<WithItem> withItems = select.getWithItemsList();
        if (CollectionUtils.isEmpty(withItems)) {
            return "";
        }
        String prefix =
                withItems.stream().map(WithItem::toString).collect(Collectors.joining(", "));
        select.setWithItemsList(null);
        return "WITH " + prefix + " ";
    }

    private static String shrinkExistingRownumCap(String sql, long cap) {
        Matcher matcher = ROWNUM_CAP_PATTERN.matcher(sql);
        if (matcher.find()) {
            long existing = Long.parseLong(matcher.group(1));
            if (cap < existing) {
                return new StringBuilder(sql)
                        .replace(matcher.start(1), matcher.end(1), String.valueOf(cap)).toString();
            }
        }
        return sql;
    }

    private static String wrapWithRowNumber(String inner, PlainSelect plainSelect, long offset,
            long rowCount) {
        String orderColumns = "NULL";
        List<OrderByElement> orderByElements = plainSelect.getOrderByElements();
        if (orderByElements != null && !orderByElements.isEmpty()) {
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < orderByElements.size(); i++) {
                if (i > 0) {
                    builder.append(", ");
                }
                builder.append(orderByElements.get(i).toString());
            }
            orderColumns = builder.toString();
        }
        boolean star = plainSelect.getSelectItems().stream()
                .anyMatch(item -> item.getExpression() instanceof AllColumns
                        || item.getExpression() instanceof AllTableColumns);
        String outerItems = star ? "*"
                : plainSelect.getSelectItems().stream().map(SelectItem::toString)
                        .reduce((a, b) -> a + ", " + b).orElse("*");
        if (star) {
            log.warn("ROW_NUMBER pagination on a star select leaks the rn column");
        }
        return String.format(
                "SELECT %s FROM (SELECT t_2.*, ROW_NUMBER() OVER (ORDER BY %s) AS rn "
                        + "FROM (%s) t_2) WHERE rn > %d AND rn <= %d",
                outerItems, orderColumns, inner, offset, offset + rowCount);
    }

    /** Rewrites date-shaped string literals in comparisons to explicit TO_DATE/TO_TIMESTAMP. */
    public static String rewriteDateLiterals(String sql) {
        if (StringUtils.isBlank(sql)) {
            return sql;
        }
        String trimmed = StringUtils.removeEnd(sql.trim(), ";");
        try {
            Statement stmt = CCJSqlParserUtil.parse(trimmed);
            if (stmt instanceof Select) {
                Select select =
                        stmt instanceof ParenthesedSelect ? ((ParenthesedSelect) stmt).getSelect()
                                : (Select) stmt;
                rewriteSelect(select);
                return select.toString();
            }
            return sql;
        } catch (Exception e) {
            log.warn("failed to rewrite date literals for Oracle, keep the original SQL: {}", sql,
                    e);
            return sql;
        }
    }

    private static void rewriteSelect(Select select) {
        if (select instanceof PlainSelect) {
            rewritePlainSelect((PlainSelect) select);
        } else if (select instanceof SetOperationList) {
            ((SetOperationList) select).getSelects().forEach(OracleSqlRewriteUtil::rewriteSelect);
        } else if (select instanceof ParenthesedSelect) {
            rewriteSelect(((ParenthesedSelect) select).getSelect());
        }
    }

    private static void rewritePlainSelect(PlainSelect plainSelect) {
        if (plainSelect.getWhere() != null) {
            plainSelect.setWhere(rewriteExpression(plainSelect.getWhere()));
        }
        if (plainSelect.getHaving() != null) {
            plainSelect.setHaving(rewriteExpression(plainSelect.getHaving()));
        }
        if (plainSelect.getFromItem() instanceof ParenthesedSelect) {
            rewriteSelect(((ParenthesedSelect) plainSelect.getFromItem()).getSelect());
        } else if (plainSelect.getFromItem() instanceof Select) {
            rewriteSelect((Select) plainSelect.getFromItem());
        }
        if (plainSelect.getJoins() != null) {
            plainSelect.getJoins().forEach(join -> {
                if (join.getRightItem() instanceof ParenthesedSelect) {
                    rewriteSelect(((ParenthesedSelect) join.getRightItem()).getSelect());
                } else if (join.getRightItem() instanceof Select) {
                    rewriteSelect((Select) join.getRightItem());
                }
                if (join.getOnExpressions() != null && !join.getOnExpressions().isEmpty()) {
                    List<Expression> rewrittenOn = new java.util.ArrayList<>();
                    join.getOnExpressions().forEach(on -> rewrittenOn.add(rewriteExpression(on)));
                    join.setOnExpressions(rewrittenOn);
                }
            });
        }
    }

    private static Expression rewriteExpression(Expression expression) {
        if (expression instanceof Parenthesis) {
            Parenthesis parenthesis = (Parenthesis) expression;
            parenthesis.setExpression(rewriteExpression(parenthesis.getExpression()));
            return parenthesis;
        }
        if (expression instanceof NotExpression) {
            NotExpression not = (NotExpression) expression;
            not.setExpression(rewriteExpression(not.getExpression()));
            return not;
        }
        if (expression instanceof Between) {
            Between between = (Between) expression;
            between.setLeftExpression(rewriteExpression(between.getLeftExpression()));
            if (isColumnExpression(between.getLeftExpression())) {
                Expression start = unwrapParenthesis(between.getBetweenExpressionStart());
                Expression end = unwrapParenthesis(between.getBetweenExpressionEnd());
                if (start instanceof StringValue && end instanceof StringValue) {
                    String startValue = ((StringValue) start).getValue();
                    String endValue = ((StringValue) end).getValue();
                    Function startFunc = toDateFunction(startValue);
                    Function endFunc = toDateFunction(endValue);
                    if (startFunc != null && endFunc != null) {
                        Expression column = between.getLeftExpression();
                        if (DATE_PATTERN.matcher(endValue).matches()) {
                            // col BETWEEN start AND day -> col >= start AND col < day + 1
                            GreaterThanEquals lower = new GreaterThanEquals();
                            lower.setLeftExpression(column);
                            lower.setRightExpression(startFunc);
                            Addition dayAfter = new Addition();
                            dayAfter.setLeftExpression(endFunc);
                            dayAfter.setRightExpression(new LongValue(1));
                            MinorThan upper = new MinorThan();
                            upper.setLeftExpression(column);
                            upper.setRightExpression(dayAfter);
                            return new AndExpression(lower, upper);
                        }
                        between.setBetweenExpressionStart(startFunc);
                        between.setBetweenExpressionEnd(endFunc);
                    }
                }
            }
            return between;
        }
        if (expression instanceof BinaryExpression) {
            BinaryExpression binary = (BinaryExpression) expression;
            binary.setLeftExpression(rewriteExpression(binary.getLeftExpression()));
            binary.setRightExpression(rewriteExpression(binary.getRightExpression()));
            if (isComparisonOperator(binary)) {
                return rewriteComparison(binary);
            }
            return binary;
        }
        return expression;
    }

    /**
     * Rewrites a column-vs-date-shaped-string comparison to an explicit TO_DATE / TO_TIMESTAMP. An
     * inclusive upper bound against a date-only literal (col &lt;= 'yyyy-MM-dd') becomes a
     * left-closed right-open range (col &lt; TO_DATE(day) + 1) so rows on the end day that carry a
     * time-of-day are not dropped.
     */
    private static Expression rewriteComparison(BinaryExpression binary) {
        Expression left = unwrapParenthesis(binary.getLeftExpression());
        Expression right = unwrapParenthesis(binary.getRightExpression());
        String dateValue = null;
        Expression column = null;
        boolean literalLeft = false;
        if (isColumnExpression(left) && right instanceof StringValue
                && toDateFunction(((StringValue) right).getValue()) != null) {
            column = left;
            dateValue = ((StringValue) right).getValue();
        } else if (isColumnExpression(right) && left instanceof StringValue
                && toDateFunction(((StringValue) left).getValue()) != null) {
            column = right;
            dateValue = ((StringValue) left).getValue();
            literalLeft = true;
        }
        if (dateValue == null) {
            return binary;
        }
        Function function = toDateFunction(dateValue);
        boolean inclusiveUpperDay =
                binary instanceof MinorThanEquals && DATE_PATTERN.matcher(dateValue).matches();
        if (!inclusiveUpperDay) {
            if (literalLeft) {
                binary.setLeftExpression(function);
            } else {
                binary.setRightExpression(function);
            }
            return binary;
        }
        Addition dayAfter = new Addition();
        dayAfter.setLeftExpression(function);
        dayAfter.setRightExpression(new LongValue(1));
        MinorThan upperBound = new MinorThan();
        upperBound.setLeftExpression(column);
        upperBound.setRightExpression(dayAfter);
        if (!literalLeft) {
            return upperBound;
        }
        GreaterThan flipped = new GreaterThan();
        flipped.setLeftExpression(dayAfter);
        flipped.setRightExpression(column);
        return flipped;
    }

    /** Comparison operators whose string side may be a date: =, !=, <, <=, >, >=. */
    private static boolean isComparisonOperator(Expression expression) {
        return expression instanceof ComparisonOperator;
    }

    private static Expression unwrapParenthesis(Expression expression) {
        while (expression instanceof Parenthesis) {
            expression = ((Parenthesis) expression).getExpression();
        }
        return expression;
    }

    private static boolean isColumnExpression(Expression expression) {
        return expression instanceof Column;
    }

    /** Builds TO_DATE/TO_TIMESTAMP for a date-shaped string; null when not date-shaped. */
    private static Function toDateFunction(String value) {
        if (DATE_PATTERN.matcher(value).matches()) {
            Function function = new Function();
            function.setName("TO_DATE");
            function.setParameters(
                    new ExpressionList(new StringValue(value), new StringValue("YYYY-MM-DD")));
            return function;
        }
        if (DATETIME_PATTERN.matcher(value).matches()) {
            String datePart = value.substring(0, 10);
            String timePart = value.substring(11).replace('T', ' ');
            String[] split = timePart.trim().split(" ");
            String[] hm = split[0].split(":");
            String ss = split.length > 1 ? split[1] : null;
            String frac = "000000";
            if (ss != null && ss.contains(".")) {
                String[] secParts = ss.split("\\.");
                ss = secParts[0];
                frac = secParts[1];
            }
            if (ss == null) {
                ss = "00";
            }
            while (frac.length() < 6) {
                frac = frac + "0";
            }
            Function function = new Function();
            function.setName("TO_TIMESTAMP");
            function.setParameters(new ExpressionList(
                    new StringValue(
                            String.format("%s %s:%s:%s.%s", datePart, hm[0], hm[1], ss, frac)),
                    new StringValue("YYYY-MM-DD HH24:MI:SS.FF6")));
            return function;
        }
        return null;
    }
}
