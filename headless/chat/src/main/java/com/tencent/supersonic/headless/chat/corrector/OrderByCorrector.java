package com.tencent.supersonic.headless.chat.corrector;

import com.tencent.supersonic.common.jsqlparser.SqlRemoveHelper;
import com.tencent.supersonic.common.jsqlparser.SqlSelectFunctionHelper;
import com.tencent.supersonic.common.jsqlparser.SqlSelectHelper;
import com.tencent.supersonic.common.jsqlparser.SqlValidHelper;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Drop invalid ORDER BY items from aggregate S2SQL (acceptance item 23, chatbi Q2).
 *
 * <p>
 * LLM-generated S2SQL sometimes appends ORDER BY on a plain column (typically the primary key
 * surfaced as PrimaryKeyField in the prompt schema) that is neither grouped nor aggregated, e.g.
 * {@code SELECT 数据日期, COUNT(id) FROM t GROUP BY 数据日期 ORDER BY id}. Strict engines such as
 * PostgreSQL reject it with "column id must appear in the GROUP BY clause or be used in an
 * aggregate function".
 *
 * <p>
 * For aggregate-shaped SQL (GROUP BY present, or aggregate functions in SELECT), an ORDER BY item
 * on a bare column is kept only when the column belongs to the GROUP BY set or is a SELECT alias;
 * other bare-column items are removed, and the whole ORDER BY clause is dropped when nothing
 * remains. ORDER BY on aggregate functions ({@code ORDER BY SUM(x)}) or ordinals
 * ({@code ORDER BY 1}) is always kept. Detail queries (no aggregate shape) are left untouched.
 */
@Slf4j
public class OrderByCorrector extends BaseSemanticCorrector {

    @Override
    public void doCorrect(ChatQueryContext chatQueryContext, SemanticParseInfo semanticParseInfo) {
        String correctS2SQL = semanticParseInfo.getSqlInfo().getCorrectedS2SQL();
        if (StringUtils.isBlank(correctS2SQL) || SqlValidHelper.isComplexSQL(correctS2SQL)) {
            return;
        }
        boolean aggregateShaped = SqlSelectHelper.hasGroupBy(correctS2SQL)
                || SqlSelectFunctionHelper.hasAggregateFunction(correctS2SQL);
        if (!aggregateShaped) {
            return;
        }
        List<String> orderByPlainFields = SqlSelectHelper.getOrderByPlainFields(correctS2SQL);
        if (orderByPlainFields.isEmpty()) {
            return;
        }
        // ORDER BY is valid on grouped columns and on SELECT aliases (e.g. aggregate aliases);
        // every other bare column is invalid under strict grouping semantics.
        Set<String> validFieldsIgnoreCase = new HashSet<>();
        SqlSelectHelper.getGroupByFields(correctS2SQL)
                .forEach(field -> validFieldsIgnoreCase.add(field.toLowerCase()));
        SqlSelectHelper.getAliasFields(correctS2SQL)
                .forEach(field -> validFieldsIgnoreCase.add(field.toLowerCase()));
        Set<String> invalidFields = orderByPlainFields.stream()
                .filter(field -> !validFieldsIgnoreCase.contains(field.toLowerCase()))
                .collect(Collectors.toSet());
        if (invalidFields.isEmpty()) {
            return;
        }
        String correctedSql = SqlRemoveHelper.removeOrderByFields(correctS2SQL, invalidFields);
        log.info("OrderByCorrector removed invalid order by fields {} from s2sql: {}",
                invalidFields, correctS2SQL);
        semanticParseInfo.getSqlInfo().setCorrectedS2SQL(correctedSql);
    }
}
