package com.tencent.supersonic.common.jsqlparser;

import net.sf.jsqlparser.expression.Alias;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SelectItemVisitorAdapter;
import org.apache.commons.lang3.StringUtils;

import java.util.HashMap;
import java.util.Map;

/**
 * Wraps select-item aliases in backticks so engines that reject non-ASCII/unquoted aliases keep
 * working. LLM-generated S2SQL sometimes emits an alias that already carries its own quote layer
 * (e.g. {@code AS "_探测金额_"}). Quoting that raw name again would nest two quote layers and produce
 * {@code AS ""_探测金额_""} after dialect conversion (backticks -> double quotes), which JSqlParser
 * cannot parse. This visitor therefore strips any enclosing quote layers from the alias name before
 * adding backticks, and records the original alias (as well as its bare form) in the replaced map
 * so ORDER BY / GROUP BY / HAVING references stay consistent.
 */
public class FieldAliasReplaceWithBackticksVisitor extends SelectItemVisitorAdapter {

    private Map<String, String> fieldAliasReplacedMap = new HashMap<>();

    @Override
    public void visit(SelectItem selectExpressionItem) {
        Alias alias = selectExpressionItem.getAlias();
        if (alias == null) {
            return;
        }
        String aliasName = alias.getName();
        String replaceValue = addBackticks(aliasName);
        if (StringUtils.isBlank(replaceValue)) {
            return;
        }
        alias.setName(replaceValue);
        if (!replaceValue.equals(aliasName)) {
            fieldAliasReplacedMap.put(aliasName, replaceValue);
        }
        String bareName = unquote(aliasName);
        if (!bareName.equals(aliasName)) {
            // references to the same alias may keep or drop the quote layer, cover both
            fieldAliasReplacedMap.put(bareName, replaceValue);
            // ORDER BY / GROUP BY lookups strip backticks but keep other quote layers
            String backtickStripped =
                    com.tencent.supersonic.common.util.StringUtil.replaceBackticks(aliasName);
            if (!backtickStripped.equals(aliasName) && !backtickStripped.equals(bareName)) {
                fieldAliasReplacedMap.put(backtickStripped, replaceValue);
            }
        }
    }

    private String addBackticks(String aliasName) {
        if (StringUtils.isBlank(aliasName)) {
            return "";
        }
        return "`" + unquote(aliasName) + "`";
    }

    /** Strips symmetric enclosing quote layers ("...", `...`, '...') from the alias name. */
    private String unquote(String aliasName) {
        String name = aliasName;
        while (name.length() >= 2) {
            char first = name.charAt(0);
            char last = name.charAt(name.length() - 1);
            if ((first == '"' && last == '"') || (first == '`' && last == '`')
                    || (first == '\'' && last == '\'')) {
                name = name.substring(1, name.length() - 1);
            } else {
                break;
            }
        }
        return name;
    }

    public Map<String, String> getFieldAliasReplacedMap() {
        return fieldAliasReplacedMap;
    }
}
