package michael.slf4j.investment.curve.investigation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.TextStyle;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 统计 XAUUSD 周线数据中，相邻 K 线涨跌幅绝对值超过 0.5% 时，
 * 对应的伦敦时间（星期几 + 小时），并输出每个时间段内的最大涨跌幅。
 *
 * 输出按伦敦时间顺序排序（周一 → 周日，小时 00 → 23）。
 * 如果某个“星期+小时”组合从未出现过超过阈值的涨跌幅，则不显示。
 */
public class XAUUSDGapLondonTimeStat {

    private static final Logger log = LoggerFactory.getLogger(XAUUSDGapLondonTimeStat.class);

    /** 涨跌幅阈值：0.5% */
    private static final double THRESHOLD = 0.005;

    /** 伦敦时区（自动处理 GMT/BST 夏令时） */
    private static final ZoneId LONDON_ZONE = ZoneId.of("Europe/London");

    /**
     * 执行统计并打印结果。
     *
     * @param dataSource 数据库连接池，查询 freq='w' 且 security='XAUUSD' 的周线数据
     */
    public void stat(DataSource dataSource) throws SQLException {
        String sql = "SELECT trade_ts, open, close " +
                     "FROM timeseries " +
                     "WHERE freq = 'w' AND security = 'XAUUSD' " +
                     "ORDER BY trade_date";

        // TreeMap 保证按 TimeKey 的自然顺序（星期 → 小时）输出
        Map<TimeKey, Double> maxGapMap = new TreeMap<>();

        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {

            Double prevClose = null;

            while (rs.next()) {
                Timestamp ts = rs.getTimestamp("trade_ts");
                double open = rs.getDouble("open");
                double close = rs.getDouble("close");

                if (prevClose != null && prevClose != 0.0) {
                    double gap = Math.abs((open - prevClose) / prevClose);

                    if (gap > THRESHOLD) {
                        ZonedDateTime londonTime = ts.toInstant().atZone(LONDON_ZONE);
                        TimeKey key = new TimeKey(londonTime.getDayOfWeek(), londonTime.getHour());
                        // 同一个“星期+小时”只保留最大涨跌幅
                        maxGapMap.merge(key, gap, Math::max);
                    }
                }

                prevClose = close;
            }
        }

        if (maxGapMap.isEmpty()) {
            log.info("没有找到涨跌幅超过 {}% 的记录。", THRESHOLD * 100);
            return;
        }

        log.info("涨跌幅超过 {}% 的伦敦时间分布（按时间顺序）：", THRESHOLD * 100);
        maxGapMap.forEach((key, gap) -> {
            String dayName = key.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH);
            System.out.printf("%s %02d:00 -> 最大涨跌幅 %.2f%%%n",
                    dayName, key.hour, gap * 100);
        });
    }

    /**
     * 用于 TreeMap 排序的键：先按星期（Mon=1 … Sun=7），再按小时（0…23）。
     */
    private static class TimeKey implements Comparable<TimeKey> {

        final DayOfWeek dayOfWeek;
        final int hour;

        TimeKey(DayOfWeek dayOfWeek, int hour) {
            this.dayOfWeek = dayOfWeek;
            this.hour = hour;
        }

        @Override
        public int compareTo(TimeKey other) {
            int cmp = Integer.compare(this.dayOfWeek.getValue(), other.dayOfWeek.getValue());
            if (cmp != 0) return cmp;
            return Integer.compare(this.hour, other.hour);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TimeKey)) return false;
            TimeKey that = (TimeKey) o;
            return hour == that.hour && dayOfWeek == that.dayOfWeek;
        }

        @Override
        public int hashCode() {
            return 31 * dayOfWeek.hashCode() + hour;
        }
    }
}