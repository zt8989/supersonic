package com.tencent.supersonic.common.jsqlparser;

import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.SelectItem;
import org.apache.commons.collections.CollectionUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Sql Parser valid Helper
 */
@Slf4j
public class SqlValidHelper {

    /**
     * determine if two SQL statements are semantically equivalent.
     * <p>
     * 判等口径是语义结构等价：除字段集合、过滤条件、表名等之外，还要求 SELECT 列表的
     * 函数/表达式形态一致——聚合函数或聚合表达式不同的候选（如 SUM(金额) 与裸列 金额、
     * SUM(x) 与 COUNT(x)）字段集归一化后可能相同，但语义不同，不得判等，
     * 否则多候选去重会发生塌缩（丢失聚合候选）。
     *
     * @param thisSql
     * @param otherSql
     * @return
     */
    public static boolean equals(String thisSql, String otherSql) {
        // 1. select fields
        List<String> thisSelectFields = SqlSelectHelper.getSelectFields(thisSql);
        List<String> otherSelectFields = SqlSelectHelper.getSelectFields(otherSql);

        if (!CollectionUtils.isEqualCollection(thisSelectFields, otherSelectFields)) {
            return false;
        }

        // 2. select 列表的表达式形态（函数/表达式结构，聚合函数不同则形态不同）
        List<String> thisSelectShapes = getSelectExpressionShapes(thisSql);
        List<String> otherSelectShapes = getSelectExpressionShapes(otherSql);

        if (!CollectionUtils.isEqualCollection(thisSelectShapes, otherSelectShapes)) {
            return false;
        }

        // 3. all fields
        List<String> thisAllFields = SqlSelectHelper.getAllSelectFields(thisSql);
        List<String> otherAllFields = SqlSelectHelper.getAllSelectFields(otherSql);

        if (!CollectionUtils.isEqualCollection(thisAllFields, otherAllFields)) {
            return false;
        }

        // 4. where
        List<FieldExpression> thisFieldExpressions = SqlSelectHelper.getFilterExpression(thisSql);
        List<FieldExpression> otherFieldExpressions = SqlSelectHelper.getFilterExpression(otherSql);

        if (!CollectionUtils.isEqualCollection(thisFieldExpressions, otherFieldExpressions)) {
            return false;
        }
        // 5. tableName
        if (!SqlSelectHelper.getDbTableName(thisSql)
                .equalsIgnoreCase(SqlSelectHelper.getDbTableName(otherSql))) {
            return false;
        }
        // 6. having
        List<FieldExpression> thisHavingExpressions = SqlSelectHelper.getHavingExpressions(thisSql);
        List<FieldExpression> otherHavingExpressions =
                SqlSelectHelper.getHavingExpressions(otherSql);

        if (!CollectionUtils.isEqualCollection(thisHavingExpressions, otherHavingExpressions)) {
            return false;
        }
        // 7. orderBy
        List<FieldExpression> thisOrderByExpressions =
                SqlSelectHelper.getOrderByExpressions(thisSql);
        List<FieldExpression> otherOrderByExpressions =
                SqlSelectHelper.getOrderByExpressions(otherSql);

        if (!CollectionUtils.isEqualCollection(thisOrderByExpressions, otherOrderByExpressions)) {
            return false;
        }
        return true;
    }

    /**
     * 提取 SELECT 列表的表达式形态（函数名与参数结构），忽略别名、大小写、空白与
     * 引号/反引号差异；SELECT * / t.* 无表达式形态，不计入。
     */
    private static List<String> getSelectExpressionShapes(String sql) {
        List<PlainSelect> plainSelectList = SqlSelectHelper.getPlainSelect(sql);
        if (CollectionUtils.isEmpty(plainSelectList)) {
            return new ArrayList<>();
        }
        Set<String> shapes = new HashSet<>();
        for (PlainSelect plainSelect : plainSelectList) {
            if (Objects.isNull(plainSelect)) {
                continue;
            }
            for (SelectItem<?> selectItem : plainSelect.getSelectItems()) {
                Expression expression = selectItem.getExpression();
                if (Objects.isNull(expression)) {
                    continue;
                }
                shapes.add(normalizeShape(expression.toString()));
            }
        }
        return new ArrayList<>(shapes);
    }

    private static String normalizeShape(String shape) {
        return shape.toLowerCase().replaceAll("[\\s`\"]", "");
    }

    public static boolean isValidSQL(String sql) {
        try {
            CCJSqlParserUtil.parse(sql);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isComplexSQL(String sql) {
        List<PlainSelect> plainSelect = SqlSelectHelper.getPlainSelect(sql);
        return !CollectionUtils.isEmpty(plainSelect) && plainSelect.size() >= 2;
    }
}
