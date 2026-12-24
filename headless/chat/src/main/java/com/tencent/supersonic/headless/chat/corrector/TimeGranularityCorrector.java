package com.tencent.supersonic.headless.chat.corrector;

import com.tencent.supersonic.common.jsqlparser.SqlSelectHelper;
import com.tencent.supersonic.common.jsqlparser.SqlValidHelper;
import com.tencent.supersonic.common.pojo.enums.DatePeriodEnum;
import com.tencent.supersonic.common.pojo.enums.EngineType;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.MinorThan;
import net.sf.jsqlparser.expression.operators.relational.MinorThanEquals;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.CollectionUtils;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Wrap grouping fields that reference a time dimension with a dialect-specific date truncation
 * expression, so that aggregation on a raw time/timestamp column groups by the granularity declared
 * on the dimension (dateFormat), e.g. by day, instead of by the raw column value (issue #25).
 *
 * <p>
 * Only dimensions of type {@code time}/{@code partition_time} that declare a dateFormat are
 * rewritten, and only the bare field occurrences in SELECT (outside aggregate functions), GROUP BY
 * and ORDER BY are wrapped, so the partition time filters in WHERE are kept untouched.
 */
@Slf4j
public class TimeGranularityCorrector extends BaseSemanticCorrector {

    private static final String MONTH_PATTERN = "yyyy-MM";
    private static final Pattern DAY_STRING_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern DAY_INT_STRING_PATTERN = Pattern.compile("^\\d{8}$");

    /** Target time grain of the question, falling back to the dimension's declared format. */
    private enum Grain {
        DAY, WEEK, MONTH
    }

    @Override
    public void doCorrect(ChatQueryContext chatQueryContext, SemanticParseInfo semanticParseInfo) {
        String correctS2SQL = semanticParseInfo.getSqlInfo().getCorrectedS2SQL();
        if (StringUtils.isBlank(correctS2SQL) || SqlValidHelper.isComplexSQL(correctS2SQL)
                || !SqlSelectHelper.hasGroupBy(correctS2SQL)) {
            return;
        }
        Long dataSetId = semanticParseInfo.getDataSetId();
        DataSetSchema dataSetSchema =
                chatQueryContext.getSemanticSchema().getDataSetSchemaMap().get(dataSetId);
        if (Objects.isNull(dataSetSchema)) {
            return;
        }
        Grain grain = resolveGrain(dataSetSchema, semanticParseInfo);
        Map<String, Expression> fieldToTruncExpr =
                buildTimeTruncationMap(dataSetSchema, correctS2SQL, grain);
        if (fieldToTruncExpr.isEmpty()) {
            return;
        }
        String wrappedSql = wrapTimeFields(correctS2SQL, fieldToTruncExpr);
        wrappedSql = rewriteInclusiveDayUpperBounds(wrappedSql, fieldToTruncExpr.keySet());
        if (!StringUtils.equals(wrappedSql, correctS2SQL)) {
            log.info("TimeGranularityCorrector wrap time fields, before:{}, after:{}",
                    StringUtils.normalizeSpace(correctS2SQL),
                    StringUtils.normalizeSpace(wrappedSql));
            semanticParseInfo.getSqlInfo().setCorrectedS2SQL(wrappedSql);
        }
    }

    /**
     * Grain of the question: the parsed date period (day/week/month) wins, falling back to the
     * dimension's declared dateFormat (yyyy-MM means month). The default is day.
     */
    private Grain resolveGrain(DataSetSchema dataSetSchema, SemanticParseInfo parseInfo) {
        if (parseInfo.getDateInfo() != null) {
            DatePeriodEnum period = parseInfo.getDateInfo().getPeriod();
            if (DatePeriodEnum.WEEK.equals(period)) {
                return Grain.WEEK;
            }
            if (DatePeriodEnum.MONTH.equals(period)) {
                return Grain.MONTH;
            }
        }
        return dataSetSchema.getDimensions().stream().filter(this::isTimeDimension)
                .map(this::getTimeFormat).filter(Objects::nonNull).findFirst()
                .map(format -> MONTH_PATTERN.equalsIgnoreCase(format) ? Grain.MONTH : Grain.DAY)
                .orElse(Grain.DAY);
    }

    private Map<String, Expression> buildTimeTruncationMap(DataSetSchema dataSetSchema, String sql,
            Grain grain) {
        Set<String> queryFields = new HashSet<>(SqlSelectHelper.getAllSelectFields(sql));
        Map<String, Expression> fieldToTruncExpr = new HashMap<>();
        for (SchemaElement dimension : dataSetSchema.getDimensions()) {
            if (!isTimeDimension(dimension)) {
                continue;
            }
            String timeFormat = getTimeFormat(dimension);
            if (StringUtils.isBlank(timeFormat)) {
                continue;
            }
            for (String field : new String[] {dimension.getName(), dimension.getBizName()}) {
                if (StringUtils.isBlank(field) || !containsIgnoreCase(queryFields, field)
                        || fieldToTruncExpr.containsKey(field.toLowerCase())) {
                    continue;
                }
                String truncExpr =
                        getTruncationExpression(dataSetSchema.getDatabaseType(), grain, field);
                if (StringUtils.isBlank(truncExpr)) {
                    continue;
                }
                try {
                    fieldToTruncExpr.put(field.toLowerCase(),
                            CCJSqlParserUtil.parseExpression(truncExpr));
                } catch (Exception e) {
                    log.warn("parse truncation expression failed:{}", truncExpr, e);
                }
            }
        }
        return fieldToTruncExpr;
    }

    private String wrapTimeFields(String sql, Map<String, Expression> fieldToTruncExpr) {
        try {
            Select selectStatement = SqlSelectHelper.getSelect(sql);
            if (!(selectStatement instanceof PlainSelect)) {
                return sql;
            }
            PlainSelect plainSelect = (PlainSelect) selectStatement;
            boolean changed = false;
            // 1. wrap bare select fields (skip aggregate/wrapped ones)
            for (SelectItem<?> selectItem : plainSelect.getSelectItems()) {
                Expression expression = selectItem.getExpression();
                if (expression instanceof Column) {
                    Expression replacement = getReplacement((Column) expression, fieldToTruncExpr);
                    if (Objects.nonNull(replacement)) {
                        ((SelectItem<Expression>) selectItem).setExpression(replacement);
                        changed = true;
                    }
                }
            }
            // 2. wrap group by fields
            if (Objects.nonNull(plainSelect.getGroupBy())
                    && Objects.nonNull(plainSelect.getGroupBy().getGroupByExpressionList())) {
                List<Expression> groupByExpressions = (List<Expression>) (List<?>) plainSelect
                        .getGroupBy().getGroupByExpressionList().getExpressions();
                for (int i = 0; i < groupByExpressions.size(); i++) {
                    Expression expression = groupByExpressions.get(i);
                    if (expression instanceof Column) {
                        Expression replacement =
                                getReplacement((Column) expression, fieldToTruncExpr);
                        if (Objects.nonNull(replacement)) {
                            groupByExpressions.set(i, replacement);
                            changed = true;
                        }
                    }
                }
            }
            // 3. wrap order by fields
            List<OrderByElement> orderByElements = plainSelect.getOrderByElements();
            if (!CollectionUtils.isEmpty(orderByElements)) {
                for (OrderByElement orderByElement : orderByElements) {
                    Expression expression = orderByElement.getExpression();
                    if (expression instanceof Column) {
                        Expression replacement =
                                getReplacement((Column) expression, fieldToTruncExpr);
                        if (Objects.nonNull(replacement)) {
                            orderByElement.setExpression(replacement);
                            changed = true;
                        }
                    }
                }
            }
            return changed ? selectStatement.toString() : sql;
        } catch (Exception e) {
            log.warn("wrap time granularity fields failed:{}", StringUtils.normalizeSpace(sql), e);
            return sql;
        }
    }

    private Expression getReplacement(Column column, Map<String, Expression> fieldToTruncExpr) {
        String columnName = column.getColumnName();
        if (StringUtils.isBlank(columnName)) {
            return null;
        }
        Expression replacement = fieldToTruncExpr.get(columnName.toLowerCase());
        if (Objects.isNull(replacement)) {
            return null;
        }
        // a fresh expression instance per occurrence, so one SQL tree does not share nodes
        try {
            return CCJSqlParserUtil.parseExpression(replacement.toString());
        } catch (Exception e) {
            log.warn("parse truncation expression failed:{}", replacement, e);
            return null;
        }
    }

    private boolean isTimeDimension(SchemaElement dimension) {
        return dimension.isTimeDimension();
    }

    private String getTimeFormat(SchemaElement dimension) {
        String timeFormat = dimension.getTimeFormat();
        if (StringUtils.isBlank(timeFormat) || "null".equalsIgnoreCase(timeFormat)) {
            return null;
        }
        return timeFormat;
    }

    private boolean containsIgnoreCase(Set<String> fields, String field) {
        return fields.stream().anyMatch(candidate -> candidate.equalsIgnoreCase(field));
    }

    /**
     * Build the dialect-specific date truncation expression for the target grain: day (yyyy-MM-dd
     * output), week (ISO Monday-start, yyyy-MM-dd output) or month (yyyy-MM output). Unknown
     * engines and engines without a week truncation are left untouched to avoid breaking queries on
     * dialects that are not covered here. Dates are emitted as formatted strings so the output type
     * stays consistent with the other dialects and string comparisons in WHERE/ORDER BY stay
     * locale-safe.
     */
    private String getTruncationExpression(String engineType, Grain grain, String column) {
        EngineType engine = parseEngine(engineType);
        if (Objects.isNull(engine)) {
            return null;
        }
        switch (engine) {
            case MYSQL:
            case STARROCKS:
                switch (grain) {
                    case WEEK:
                        // WEEKDAY(): Monday=0 .. Sunday=6, so subtracting it lands on Monday
                        return String.format("DATE_FORMAT(DATE_SUB(%s, INTERVAL WEEKDAY(%s) DAY),"
                                + " '%%Y-%%m-%%d')", column, column);
                    case MONTH:
                        return String.format("DATE_FORMAT(%s, '%%Y-%%m')", column);
                    default:
                        return String.format("DATE_FORMAT(%s, '%%Y-%%m-%%d')", column);
                }
            case CLICKHOUSE:
                switch (grain) {
                    case WEEK:
                        return String.format("formatDateTime(toMonday(%s), '%%Y-%%m-%%d')", column);
                    case MONTH:
                        return String.format("formatDateTime(toDate(%s), '%%Y-%%m')", column);
                    default:
                        return String.format("formatDateTime(toDate(%s), '%%Y-%%m-%%d')", column);
                }
            case POSTGRESQL:
                switch (grain) {
                    case WEEK:
                        return String.format("to_char(date_trunc('week', %s), 'yyyy-mm-dd')",
                                column);
                    case MONTH:
                        return String.format("to_char(%s, 'yyyy-mm')", column);
                    default:
                        return String.format("to_char(%s, 'yyyy-mm-dd')", column);
                }
            case ORACLE:
                switch (grain) {
                    case WEEK:
                        // TRUNC(col,'IW'): ISO week starting Monday; TO_CHAR keeps the output a
                        // day-grain string like the other dialects (a bare TRUNC would return a
                        // DATE and push formatting to the result layer)
                        return String.format("TO_CHAR(TRUNC(%s, 'IW'), 'YYYY-MM-DD')", column);
                    case MONTH:
                        return String.format("TO_CHAR(TRUNC(%s, 'MM'), 'YYYY-MM')", column);
                    default:
                        return String.format("TO_CHAR(TRUNC(%s, 'DD'), 'YYYY-MM-DD')", column);
                }
            case H2:
                // H2 (2.x) FORMATDATETIME only accepts a temporal value: date columns are often
                // declared as varchar (demo schema does), so cast explicitly before formatting
                // (issue #39 integration test caught the raw-column form failing on H2).
                switch (grain) {
                    case MONTH:
                        return String.format("FORMATDATETIME(CAST(%s AS TIMESTAMP), 'yyyy-MM')",
                                column);
                    default:
                        return String.format("FORMATDATETIME(CAST(%s AS TIMESTAMP), 'yyyy-MM-dd')",
                                column);
                }
            case PRESTO:
            case TRINO:
                switch (grain) {
                    case WEEK:
                        return String.format("date_format(date_trunc('week', %s), '%%Y-%%m-%%d')",
                                column);
                    case MONTH:
                        return String.format("date_format(%s, '%%Y-%%m')", column);
                    default:
                        return String.format("date_format(%s, '%%Y-%%m-%%d')", column);
                }
            case KYUUBI:
            case HIVE:
                switch (grain) {
                    case WEEK:
                        // dayofweek(): Sunday=1..Saturday=7; pmod(dow+5,7) is the days since Monday
                        return String.format("date_format(date_sub(%s, pmod(dayofweek(%s) + 5, 7)),"
                                + " 'yyyy-MM-dd')", column, column);
                    case MONTH:
                        return String.format("date_format(%s, 'yyyy-MM')", column);
                    default:
                        return String.format("date_format(%s, 'yyyy-MM-dd')", column);
                }
            case DUCKDB:
                switch (grain) {
                    case WEEK:
                        return String.format("strftime(date_trunc('week', %s), '%%Y-%%m-%%d')",
                                column);
                    case MONTH:
                        return String.format("strftime(%s, '%%Y-%%m')", column);
                    default:
                        return String.format("strftime(%s, '%%Y-%%m-%%d')", column);
                }
            default:
                return null;
        }
    }

    /**
     * An inclusive upper bound against a date-only literal (col &lt;= 'yyyy-MM-dd') would drop rows
     * on the end day that carry a time-of-day; rewrite it to the exclusive next day (col &lt;
     * 'yyyy-MM-dd+1'). Bounds on other columns and non-day-shaped literals are kept.
     */
    private String rewriteInclusiveDayUpperBounds(String sql, Set<String> timeFields) {
        try {
            Select selectStatement = SqlSelectHelper.getSelect(sql);
            if (!(selectStatement instanceof PlainSelect)) {
                return sql;
            }
            PlainSelect plainSelect = (PlainSelect) selectStatement;
            if (plainSelect.getWhere() == null) {
                return sql;
            }
            boolean[] changed = {false};
            Expression rewritten = rewriteBound(plainSelect.getWhere(), timeFields, changed);
            if (!changed[0]) {
                return sql;
            }
            plainSelect.setWhere(rewritten);
            return selectStatement.toString();
        } catch (Exception e) {
            log.warn("rewrite inclusive day upper bounds failed:{}",
                    StringUtils.normalizeSpace(sql), e);
            return sql;
        }
    }

    private Expression rewriteBound(Expression expression, Set<String> timeFields,
            boolean[] changed) {
        if (expression instanceof AndExpression || expression instanceof OrExpression) {
            BinaryExpression binary = (BinaryExpression) expression;
            binary.setLeftExpression(rewriteBound(binary.getLeftExpression(), timeFields, changed));
            binary.setRightExpression(
                    rewriteBound(binary.getRightExpression(), timeFields, changed));
            return binary;
        }
        if (expression instanceof MinorThanEquals) {
            BinaryExpression binary = (BinaryExpression) expression;
            if (binary.getLeftExpression() instanceof Column
                    && binary.getRightExpression() instanceof StringValue) {
                Column column = (Column) binary.getLeftExpression();
                String value = ((StringValue) binary.getRightExpression()).getValue();
                if (isTimeField(column, timeFields) && isDayShaped(value)) {
                    String nextDay = nextDay(value);
                    if (nextDay != null) {
                        changed[0] = true;
                        MinorThan exclusiveBound = new MinorThan();
                        exclusiveBound.setLeftExpression(column);
                        exclusiveBound.setRightExpression(new StringValue(nextDay));
                        return exclusiveBound;
                    }
                }
            }
            return binary;
        }
        return expression;
    }

    private boolean isTimeField(Column column, Set<String> timeFields) {
        String name = column.getColumnName();
        return StringUtils.isNotBlank(name) && timeFields.contains(name.toLowerCase());
    }

    private boolean isDayShaped(String value) {
        return DAY_STRING_PATTERN.matcher(value).matches()
                || DAY_INT_STRING_PATTERN.matcher(value).matches();
    }

    /** The day after the given date-only string, keeping the same shape (or null if invalid). */
    private String nextDay(String value) {
        try {
            DateTimeFormatter formatter = DateTimeFormatter.ofPattern(
                    DAY_STRING_PATTERN.matcher(value).matches() ? "yyyy-MM-dd" : "yyyyMMdd");
            return LocalDate.parse(value, formatter).plusDays(1).format(DateTimeFormatter.ofPattern(
                    DAY_STRING_PATTERN.matcher(value).matches() ? "yyyy-MM-dd" : "yyyyMMdd"));
        } catch (Exception e) {
            return null;
        }
    }

    private EngineType parseEngine(String engineType) {
        if (StringUtils.isBlank(engineType)) {
            return null;
        }
        try {
            return EngineType.valueOf(engineType.toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
