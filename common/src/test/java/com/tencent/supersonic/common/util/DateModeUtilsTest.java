package com.tencent.supersonic.common.util;

import com.tencent.supersonic.common.pojo.DateConf;
import com.tencent.supersonic.common.pojo.ItemDateResp;
import com.tencent.supersonic.common.pojo.enums.DatePeriodEnum;
import org.junit.jupiter.api.Test;

import static com.tencent.supersonic.common.pojo.Constants.DAY_FORMAT;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Date range filters must be left-closed right-open (col >= start and col < day-after-end) so that
 * rows on the end day carrying a time-of-day are not dropped by the upper bound.
 */
class DateModeUtilsTest {

    private final DateModeUtils dateModeUtils = new DateModeUtils();

    private DateConf betweenDayConf() {
        DateConf dateConf = new DateConf();
        dateConf.setDateField("CREATE_TIME");
        dateConf.setStartDate("2026-12-01");
        dateConf.setEndDate("2026-12-07");
        dateConf.setPeriod(DatePeriodEnum.DAY);
        return dateConf;
    }

    private ItemDateResp itemDateResp() {
        ItemDateResp itemDateResp = ItemDateResp.builder().dateFormat(DAY_FORMAT)
                .startDate("2026-12-01").endDate("2026-12-07")
                .unavailableDateList(new java.util.ArrayList<>()).build();
        return itemDateResp;
    }

    @Test
    void betweenDayRangeShouldBeRightOpen() {
        String where = dateModeUtils.betweenDateStr(betweenDayConf());
        assertTrue(where.contains("CREATE_TIME >= '2026-12-01'"), where);
        assertTrue(where.contains("CREATE_TIME < '2026-12-08'"), where);
        assertFalse(where.contains("2026-12-07"), where);
    }

    @Test
    void betweenWeekRangeShouldBeRightOpen() {
        DateConf dateConf = betweenDayConf();
        dateConf.setPeriod(DatePeriodEnum.WEEK);
        String where = dateModeUtils.betweenDateStr(dateConf);
        assertTrue(where.contains("CREATE_TIME < '2026-12-08'"), where);
    }

    @Test
    void recentDayRangeShouldBeRightOpen() {
        DateConf dateConf = betweenDayConf();
        dateConf.setUnit(7);
        dateConf.setStartDate("2026-12-01");
        dateConf.setEndDate("2026-12-07");
        String where = dateModeUtils.recentDayStr(itemDateResp(), dateConf);
        assertTrue(where.contains("CREATE_TIME >= '2026-12-01'"), where);
        assertTrue(where.contains("CREATE_TIME < '2026-12-08'"), where);
    }

    @Test
    void recentWeekRangeShouldBeRightOpen() {
        DateConf dateConf = betweenDayConf();
        String where = dateModeUtils.recentWeekStr(itemDateResp(), dateConf);
        assertTrue(where.contains("CREATE_TIME >= '2026-12-07'"), where);
        assertTrue(where.contains("CREATE_TIME < '2026-12-08'"), where);
    }

    @Test
    void defaultRecentDayRangeShouldBeRightOpen() {
        DateConf dateConf = new DateConf();
        dateConf.setDateField("CREATE_TIME");
        dateConf.setPeriod(DatePeriodEnum.DAY);
        dateConf.setUnit(7);
        String where = dateModeUtils.defaultRecentDateInfo(dateConf);
        // end is exclusive: strict 'col < today' rather than 'col <= yesterday'
        assertTrue(where.matches(".*CREATE_TIME >= '\\d{4}-\\d{2}-\\d{2}' and "
                + "CREATE_TIME < '\\d{4}-\\d{2}-\\d{2}'\\).*"), where);
        assertFalse(where.contains("<="), where);
    }

    @Test
    void exclusiveEndDateShouldKeepFormat() {
        assertTrue(dateModeUtils.exclusiveEndDate("2026-12-07", DAY_FORMAT).equals("2026-12-08"));
        assertTrue(dateModeUtils.exclusiveEndDate("20261231", "yyyyMMdd").equals("20270101"));
    }
}
