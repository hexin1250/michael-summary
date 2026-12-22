package michael.slf4j.investment.curve.investigation;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import org.apache.commons.dbcp2.BasicDataSource;

import michael.slf4j.investment.model.Timeseries;

/**
 * 分析 XAUUSDT 1H 数据：
 * 周末（伦敦时间周五22:00 ~ 周日23:00）的 K 线，是否触及"周五22:00收盘价"（参考价）。
 *
 * 可配置：跳过周末开始的前 N 根 K 线（默认 N=1，即去掉伦敦周五22:00那根），
 *         这些 K 线不参与"是否触及"的判断，但会单独记录用于诊断。
 *
 * 说明：
 * - trade_ts 为北京时间（东八区）字面值，例如 2026-12-07 19:00:00 表示 19:00:00~19:59:59 这根 K 线。
 * - 周末开始：伦敦周五 22:00（冬令时=北京周六06:00，夏令时=北京周六05:00）
 * - 周末结束：伦敦周日 23:00（冬令时=北京周一07:00，夏令时=北京周一06:00）
 * - 参考价：伦敦周五22:00收盘价，即伦敦周五21:00~21:59那根K线的 close，
 *           由 java.time 自动处理伦敦夏令时/冬令时。
 */
public class XAUUSDTWeekendReachStat {

    private static final String url = "jdbc:mysql://localhost:3306/investment?useUnicode=true&characterEncoding=utf-8&serverTimezone=Asia/Shanghai";
    private static final String user = "springuser";
    private static final String password = "springuser";
    private static final String driverClass = "com.mysql.cj.jdbc.Driver";

    private static final String SECURITY = "XAUUSDT";
    private static final String FREQ = "1H";

    private static final String TS_SQL =
            "select variety,security,open,high,low,close,open_interest,trade_date,trade_ts " +
            "from timeseries where freq=? and security=? order by trade_date,trade_ts";

    private static final ZoneId BJ = ZoneId.of("Asia/Shanghai");
    private static final ZoneId LONDON = ZoneId.of("Europe/London");

    /** 周末开始：伦敦时间 周五 22:00 */
    private static final LocalTime WEEKEND_START = LocalTime.of(22, 0);
    /** 周末结束：伦敦时间 周日 23:00（不含） */
    private static final LocalTime WEEKEND_END = LocalTime.of(23, 0);

    /**
     * 【可配置】周末开始后跳过前 N 根 K 线，不参与"是否触及参考价"的判断。
     * 默认 1 = 去掉伦敦周五22:00那根。
     * 可通过命令行参数覆盖：java ... XAUUSDTWeekendReachStat 2
     */
    private static final int DEFAULT_SKIP_FIRST_BARS = 2;

    /** 参考 K 线（伦敦周五21:00那根）到周末开始的最大允许间隔，超过则视为参考价不可靠 */
    private static final long MAX_REFERENCE_GAP_MINUTES = 60L;

    /** 是否打印全部周末 */
    private static final boolean PRINT_ALL = false;

    public static void main(String[] args) throws SQLException {
        int skipFirstBars = DEFAULT_SKIP_FIRST_BARS;
        if (args.length > 0) {
            try {
                skipFirstBars = Integer.parseInt(args[0].trim());
                if (skipFirstBars < 0) {
                    System.err.println("skipFirstBars 不能为负数，回退到默认值 " + DEFAULT_SKIP_FIRST_BARS);
                    skipFirstBars = DEFAULT_SKIP_FIRST_BARS;
                }
            } catch (NumberFormatException e) {
                System.err.println("无法解析参数 [" + args[0] + "]，回退到默认值 " + DEFAULT_SKIP_FIRST_BARS);
            }
        }

        List<Timeseries> all = loadTimeseries();
        System.out.printf("加载 %s %s 数据 %d 条，skipFirstBars=%d%n",
                SECURITY, FREQ, all.size(), skipFirstBars);
        if (all.isEmpty()) {
            return;
        }

        Map<LocalDate, WeekendData> weekendMap = new TreeMap<>();
        Timeseries lastBeforeWeekend = null;

        for (Timeseries ts : all) {
            if (ts.getTradeTs() == null
                    || ts.getHigh() == null
                    || ts.getLow() == null
                    || ts.getClose() == null) {
                continue;
            }
            ZonedDateTime london = toLondon(ts.getTradeTs());
            if (!isWeekend(london)) {
                // 非周末 K 线，作为下一个周末的参考价候选
                lastBeforeWeekend = ts;
                continue;
            }
            LocalDate friday = weekendFriday(london);
            WeekendData wd = weekendMap.get(friday);
            if (wd == null) {
                wd = new WeekendData(friday, lastBeforeWeekend, skipFirstBars);
                weekendMap.put(friday, wd);
            }
            wd.add(ts);
        }

        // 分类统计
        int reach = 0;
        List<WeekendData> missed = new ArrayList<>();
        List<WeekendData> invalidRef = new ArrayList<>();
        List<WeekendData> insufficient = new ArrayList<>();
        for (WeekendData wd : weekendMap.values()) {
            if (!wd.referenceValid) {
                invalidRef.add(wd);
            } else if (wd.bars.isEmpty()) {
                insufficient.add(wd);
            } else if (wd.isReached()) {
                reach++;
            } else {
                missed.add(wd);
            }
        }
        int validTotal = reach + missed.size();

        System.out.println("==================================================");
        System.out.println("周末定义：伦敦时间 周五22:00 ~ 周日23:00（不含周日23:00）");
        System.out.println("参考价  ：伦敦时间 周五22:00 收盘价（伦敦周五21:00那根K线的close）");
        System.out.println("判断规则：跳过周末开始的前 " + skipFirstBars + " 根 K 线，其余 K 线是否触及参考价");
        System.out.printf("总周末数=%d, 满足=%d, 不满足=%d, 参考价无效=%d, 有效K线不足=%d%n",
                weekendMap.size(), reach, missed.size(), invalidRef.size(), insufficient.size());
        if (validTotal > 0) {
            System.out.printf(Locale.US, "触及率=%.2f%%（%d/%d）%n",
                    reach * 100.0D / validTotal, reach, validTotal);
        }
        System.out.println("==================================================");

        if (!missed.isEmpty()) {
            System.out.println("---------------- 不满足的周末 ----------------");
            for (WeekendData wd : missed) {
                BigDecimal closest = wd.closestPrice();
                double dev = (closest == null || wd.referencePrice.signum() == 0)
                        ? Double.NaN
                        : closest.subtract(wd.referencePrice).doubleValue()
                          / wd.referencePrice.doubleValue() * 100.0D;
                System.out.printf(Locale.US,
                        "周五=%s 参考价=%s 周末价格区间=[%s, %s] 最接近价=%s 偏差=%+.4f%% "
                        + "有效K线=%d/%d%s%n",
                        wd.friday,
                        wd.referencePrice.toPlainString(),
                        wd.minLow == null ? "null" : wd.minLow.toPlainString(),
                        wd.maxHigh == null ? "null" : wd.maxHigh.toPlainString(),
                        closest == null ? "null" : closest.toPlainString(),
                        dev,
                        wd.bars.size(), wd.totalBars,
                        wd.skippedTouchedReference() ? " [注意:被跳过的K线曾触及参考价]" : "");
            }
        }

        if (!insufficient.isEmpty()) {
            System.out.println("---------------- 有效K线不足的周末 ----------------");
            for (WeekendData wd : insufficient) {
                System.out.printf("周五=%s 总K线=%d, 跳过%d根后无有效K线，无法判断%n",
                        wd.friday, wd.totalBars, skipFirstBars);
            }
        }

        if (!invalidRef.isEmpty()) {
            System.out.println("---------------- 参考价无效的周末 ----------------");
            for (WeekendData wd : invalidRef) {
                if (wd.referenceTs == null) {
                    System.out.printf("周五=%s 原因=无参考K线（数据起点即为周末或缺失）%n", wd.friday);
                } else {
                    System.out.printf("周五=%s 参考K线ts=%s gap=%d分钟（>%d分钟，参考价不可靠）%n",
                            wd.friday, wd.referenceTs.getTradeTs(),
                            wd.referenceGapMinutes, MAX_REFERENCE_GAP_MINUTES);
                }
            }
        }

        if (PRINT_ALL) {
            System.out.println("---------------- 全部周末 ----------------");
            for (WeekendData wd : weekendMap.values()) {
                String status;
                if (!wd.referenceValid) status = "INVALID_REF";
                else if (wd.bars.isEmpty()) status = "INSUFFICIENT";
                else if (wd.isReached()) status = "REACHED";
                else status = "MISSED";
                System.out.printf(Locale.US,
                        "周五=%s status=%s ref=%s minLow=%s maxHigh=%s 有效K线=%d/%d%n",
                        wd.friday, status,
                        wd.referencePrice == null ? "null" : wd.referencePrice.toPlainString(),
                        wd.minLow == null ? "null" : wd.minLow.toPlainString(),
                        wd.maxHigh == null ? "null" : wd.maxHigh.toPlainString(),
                        wd.bars.size(), wd.totalBars);
            }
        }
    }

    private static List<Timeseries> loadTimeseries() throws SQLException {
        List<Timeseries> list = new ArrayList<>();
        try (BasicDataSource ds = new BasicDataSource()) {
            ds.setUrl(url);
            ds.setUsername(user);
            ds.setPassword(password);
            ds.setDriverClassName(driverClass);

            try (Connection conn = ds.getConnection();
                 PreparedStatement ps = conn.prepareStatement(TS_SQL)) {
                ps.setString(1, FREQ);
                ps.setString(2, SECURITY);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Timeseries model = new Timeseries();
                        model.setVariety(rs.getString("variety"));
                        model.setSecurity(rs.getString("security"));
                        model.setClose(rs.getBigDecimal("close"));
                        model.setOpen(rs.getBigDecimal("open"));
                        model.setHigh(rs.getBigDecimal("high"));
                        model.setLow(rs.getBigDecimal("low"));
                        model.setOpenInterest(rs.getBigDecimal("open_interest"));
                        model.setTradeDate(rs.getString("trade_date"));
                        // 直接取 LocalDateTime，避免 JVM 默认时区对 Timestamp 的二次解释
                        LocalDateTime ldt = rs.getObject("trade_ts", LocalDateTime.class);
                        model.setTradeTs(ldt == null ? null : Timestamp.valueOf(ldt));
                        list.add(model);
                    }
                }
            }
        }
        return list;
    }

    /**
     * 把 trade_ts（北京时区字面值）转成伦敦时间。
     * 加载时用 Timestamp.valueOf(LocalDateTime)、这里用 toLocalDateTime() 还原，
     * 在同一 JVM 时区下是互逆的，因此不依赖 JVM 默认时区。
     */
    private static ZonedDateTime toLondon(Timestamp ts) {
        LocalDateTime ldt = ts.toLocalDateTime();
        return ldt.atZone(BJ).withZoneSameInstant(LONDON);
    }

    /** 是否落在周末：伦敦周五22:00 ~ 周日23:00（不含） */
    private static boolean isWeekend(ZonedDateTime london) {
        DayOfWeek dow = london.getDayOfWeek();
        LocalTime t = london.toLocalTime();
        switch (dow) {
            case FRIDAY:
                return !t.isBefore(WEEKEND_START);
            case SATURDAY:
                return true;
            case SUNDAY:
                return t.isBefore(WEEKEND_END);
            default:
                return false;
        }
    }

    /** 计算周末所属的周五日期（伦敦时间） */
    private static LocalDate weekendFriday(ZonedDateTime london) {
        DayOfWeek dow = london.getDayOfWeek();
        LocalDate d = london.toLocalDate();
        switch (dow) {
            case FRIDAY:
                return d;
            case SATURDAY:
                return d.minusDays(1);
            case SUNDAY:
                return d.minusDays(2);
            default:
                throw new IllegalArgumentException("not a weekend time: " + london);
        }
    }

    private static class WeekendData {
        /** 该周末对应的周五（伦敦时间） */
        final LocalDate friday;
        /** 参考价来源 K 线（伦敦周五21:00那根） */
        final Timeseries referenceTs;
        /** 参考价 = 周五22:00收盘价 */
        final BigDecimal referencePrice;
        /** 参考价是否可靠（参考 K 线距周末开始 ≤ 60 分钟） */
        final boolean referenceValid;
        /** 参考 K 线距周末开始的分钟数 */
        final long referenceGapMinutes;
        /** 跳过前 N 根的配置 */
        final int skipFirstBars;

        /** 该周末内所有 1H K 线总数（含被跳过的） */
        int totalBars;
        /** 被跳过的 K 线（周末开始的前 N 根） */
        final List<Timeseries> skippedBars = new ArrayList<>();
        /** 参与判断的有效 K 线（跳过前 N 根之后） */
        final List<Timeseries> bars = new ArrayList<>();

        BigDecimal minLow;
        BigDecimal maxHigh;

        WeekendData(LocalDate friday, Timeseries ref, int skipFirstBars) {
            this.friday = friday;
            this.skipFirstBars = skipFirstBars;
            if (ref == null || ref.getTradeTs() == null || ref.getClose() == null) {
                this.referenceTs = null;
                this.referencePrice = null;
                this.referenceValid = false;
                this.referenceGapMinutes = -1L;
                return;
            }
            ZonedDateTime refLondon = toLondon(ref.getTradeTs());
            ZonedDateTime startLondon = ZonedDateTime.of(friday, WEEKEND_START, LONDON);
            long gap = Duration.between(refLondon, startLondon).toMinutes();
            this.referenceTs = ref;
            this.referencePrice = ref.getClose();
            this.referenceGapMinutes = gap;
            // 伦敦周五21:00那根距周末开始 60 分钟，视为参考价可靠
            this.referenceValid = gap > 0 && gap <= MAX_REFERENCE_GAP_MINUTES;
        }

        void add(Timeseries ts) {
            totalBars++;
            if (totalBars <= skipFirstBars) {
                skippedBars.add(ts);
                return;
            }
            bars.add(ts);
            if (ts.getLow() != null && (minLow == null || ts.getLow().compareTo(minLow) < 0)) {
                minLow = ts.getLow();
            }
            if (ts.getHigh() != null && (maxHigh == null || ts.getHigh().compareTo(maxHigh) > 0)) {
                maxHigh = ts.getHigh();
            }
        }

        /** 周末有效 K 线整体是否触及参考价：minLow <= ref <= maxHigh */
        boolean isReached() {
            if (referencePrice == null || minLow == null || maxHigh == null) {
                return false;
            }
            return minLow.compareTo(referencePrice) <= 0
                    && maxHigh.compareTo(referencePrice) >= 0;
        }

        /** 被跳过的 K 线中是否有任一根触及过参考价（用于诊断） */
        boolean skippedTouchedReference() {
            if (referencePrice == null || skippedBars.isEmpty()) {
                return false;
            }
            for (Timeseries ts : skippedBars) {
                if (ts.getLow() != null && ts.getHigh() != null
                        && ts.getLow().compareTo(referencePrice) <= 0
                        && ts.getHigh().compareTo(referencePrice) >= 0) {
                    return true;
                }
            }
            return false;
        }

        /** 有效 K 线中离参考价最近的价格（high/low 取距离最小者） */
        BigDecimal closestPrice() {
            if (referencePrice == null || bars.isEmpty()) {
                return null;
            }
            BigDecimal best = null;
            BigDecimal bestDist = null;
            for (Timeseries ts : bars) {
                if (ts.getLow() != null) {
                    BigDecimal d = ts.getLow().subtract(referencePrice).abs();
                    if (bestDist == null || d.compareTo(bestDist) < 0) {
                        bestDist = d;
                        best = ts.getLow();
                    }
                }
                if (ts.getHigh() != null) {
                    BigDecimal d = ts.getHigh().subtract(referencePrice).abs();
                    if (bestDist == null || d.compareTo(bestDist) < 0) {
                        bestDist = d;
                        best = ts.getHigh();
                    }
                }
            }
            return best;
        }
    }
}