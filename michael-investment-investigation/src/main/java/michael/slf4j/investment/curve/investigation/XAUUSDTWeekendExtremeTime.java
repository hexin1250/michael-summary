package michael.slf4j.investment.curve.investigation;

import java.math.BigDecimal;
import java.math.RoundingMode;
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
 * 统计 XAUUSDT 1H 数据中：
 * 对每个"到过"周五收盘价（伦敦周五22:00收盘价）的周末，
 * 找出周末最高价 / 周末最低价分别出现的那根 K 线，
 * 记录其伦敦时间槽位，输出「最大涨幅出现时间」和「最大跌幅出现时间」分布。
 *
 * 周末定义：伦敦时间 周五22:00 ~ 周日23:00（不含周日23:00）
 * 参考价  ：伦敦周五22:00收盘价（伦敦周五21:00那根K线的close），
 *           由 java.time 自动处理伦敦夏令时/冬令时。
 * 到过判定：有效K线价格区间与 [ref*(1-tol), ref*(1+tol)] 有交集（容差默认 0.05%）。
 *           默认只统计"到过"的周末，可通过 REQUIRE_REACHED 切换为全部周末。
 * 最大涨幅：周末最高价相对 ref 的幅度 (maxHigh - ref)/ref，取首次达到 maxHigh 的 K 线时间。
 * 最大跌幅：周末最低价相对 ref 的幅度 (ref - minLow)/ref，取首次达到 minLow 的 K 线时间。
 *
 * 可配置：
 *   1) 周末开始后跳过前 N 根 K 线（默认 1，即去掉伦敦周五22:00那根）。
 *   2) 容差百分比（默认 0.05，即 ±0.05%）。
 *   命令行覆盖：
 *      java ... XAUUSDTWeekendExtremeTime 2 0.1
 *      表示跳过前 2 根、容差 ±0.1%。
 *
 * 输出：每张分布表按时间倒序（周日22:00 -> 周五22:00），含累计占比、总计、按天汇总。
 */
public class XAUUSDTWeekendExtremeTime {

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

    private static final LocalTime WEEKEND_START = LocalTime.of(22, 0);
    private static final LocalTime WEEKEND_END = LocalTime.of(23, 0);

    private static final int DEFAULT_SKIP_FIRST_BARS = 1;
    private static final long MAX_REFERENCE_GAP_MINUTES = 60L;

    private static final double DEFAULT_TOLERANCE_PCT = 0.05D;

    /**
     * 是否只统计"到过"的周末。
     * true  = 只统计到过的周末（与 XAUUSDTWeekendLastReachTime* 分析池一致，默认）
     * false = 统计所有有效周末（参考价有效 + 有效K线非空）
     */
    private static final boolean REQUIRE_REACHED = true;

    /** 小时槽位编码：dayIndex*24 + hour，dayIndex: 周五=0, 周六=1, 周日=2 */
    private static final String[] DAY_LABELS = {"周五", "周六", "周日"};
    private static final int SLOT_MIN = 22; // 周五22:00
    private static final int SLOT_MAX = 70; // 周日22:00

    private static final boolean PRINT_EMPTY_SLOTS = false;

    private static final boolean PRINT_DETAIL = true;

    public static void main(String[] args) throws SQLException {
        int skipFirstBars = DEFAULT_SKIP_FIRST_BARS;
        double tolerancePct = DEFAULT_TOLERANCE_PCT;
        if (args.length > 0) {
            try {
                skipFirstBars = Integer.parseInt(args[0].trim());
                if (skipFirstBars < 0) {
                    System.err.println("skipFirstBars 不能为负数，回退到默认值 " + DEFAULT_SKIP_FIRST_BARS);
                    skipFirstBars = DEFAULT_SKIP_FIRST_BARS;
                }
            } catch (NumberFormatException e) {
                System.err.println("无法解析 skipFirstBars [" + args[0] + "]，回退到默认值 " + DEFAULT_SKIP_FIRST_BARS);
            }
        }
        if (args.length > 1) {
            try {
                tolerancePct = Double.parseDouble(args[1].trim());
                if (tolerancePct < 0) {
                    System.err.println("tolerancePct 不能为负数，回退到默认值 " + DEFAULT_TOLERANCE_PCT);
                    tolerancePct = DEFAULT_TOLERANCE_PCT;
                }
            } catch (NumberFormatException e) {
                System.err.println("无法解析 tolerancePct [" + args[1] + "]，回退到默认值 " + DEFAULT_TOLERANCE_PCT);
            }
        }
        final double tol = tolerancePct;

        List<Timeseries> all = loadTimeseries();
        System.out.printf("加载 %s %s 数据 %d 条，skipFirstBars=%d，tolerance=±%.4f%%，requireReached=%s%n",
                SECURITY, FREQ, all.size(), skipFirstBars, tol, REQUIRE_REACHED);
        if (all.isEmpty()) {
            return;
        }

        Map<LocalDate, WeekendData> weekendMap = new TreeMap<>();
        Timeseries lastBeforeWeekend = null;
        for (Timeseries ts : all) {
            if (ts.getTradeTs() == null || ts.getHigh() == null
                    || ts.getLow() == null || ts.getClose() == null) {
                continue;
            }
            ZonedDateTime london = toLondon(ts.getTradeTs());
            if (!isWeekend(london)) {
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

        // 收集每个周末的极值信息
        List<ExtremeInfo> infos = new ArrayList<>();
        int validWeekends = 0;
        int reachedWeekends = 0;
        for (WeekendData wd : weekendMap.values()) {
            if (!wd.referenceValid || wd.bars.isEmpty() || wd.referencePrice == null) {
                continue;
            }
            validWeekends++;
            boolean reached = isReached(wd, tol);
            if (reached) {
                reachedWeekends++;
            }
            if (REQUIRE_REACHED && !reached) {
                continue;
            }
            ExtremeInfo info = findExtremes(wd);
            if (info != null) {
                infos.add(info);
            }
        }

        printHeader(weekendMap.size(), validWeekends, reachedWeekends, tol, infos.size());
        if (infos.isEmpty()) {
            return;
        }

        // 两张分布表
        Map<Integer, Integer> gainSlotCount = new TreeMap<>();
        Map<Integer, Integer> lossSlotCount = new TreeMap<>();
        for (ExtremeInfo info : infos) {
            gainSlotCount.merge(info.maxGainSlot, 1, Integer::sum);
            lossSlotCount.merge(info.maxLossSlot, 1, Integer::sum);
        }
        printDistribution("【周末达到最大涨幅时的时间分布（伦敦时间，按时间倒序）】",
                gainSlotCount, infos.size());
        System.out.println();
        printDistribution("【周末达到最大跌幅时的时间分布（伦敦时间，按时间倒序）】",
                lossSlotCount, infos.size());

        printDominantSummary(infos);

        if (PRINT_DETAIL) {
            printDetail(infos);
        }
    }

    /** 到过判定：有效K线价格区间与容差区间有交集 */
    private static boolean isReached(WeekendData wd, double tolerancePct) {
        BigDecimal ref = wd.referencePrice;
        BigDecimal tolFrac = BigDecimal.valueOf(tolerancePct)
                .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
        BigDecimal lower = ref.multiply(BigDecimal.ONE.subtract(tolFrac));
        BigDecimal upper = ref.multiply(BigDecimal.ONE.add(tolFrac));
        for (Timeseries ts : wd.bars) {
            if (ts.getLow() == null || ts.getHigh() == null) {
                continue;
            }
            if (ts.getHigh().compareTo(lower) >= 0 && ts.getLow().compareTo(upper) <= 0) {
                return true;
            }
        }
        return false;
    }

    /** 在有效K线中找首次达到 maxHigh / minLow 的 K 线，返回极值信息 */
    private static ExtremeInfo findExtremes(WeekendData wd) {
        Timeseries maxHighBar = null;
        Timeseries minLowBar = null;
        BigDecimal maxHigh = null;
        BigDecimal minLow = null;
        for (Timeseries ts : wd.bars) {
            if (ts.getHigh() != null && (maxHigh == null || ts.getHigh().compareTo(maxHigh) > 0)) {
                maxHigh = ts.getHigh();
                maxHighBar = ts;
            }
            if (ts.getLow() != null && (minLow == null || ts.getLow().compareTo(minLow) < 0)) {
                minLow = ts.getLow();
                minLowBar = ts;
            }
        }
        if (maxHighBar == null || minLowBar == null) {
            return null;
        }
        ZonedDateTime gainLondon = toLondon(maxHighBar.getTradeTs());
        ZonedDateTime lossLondon = toLondon(minLowBar.getTradeTs());
        int gainDayIndex = londonDayIndex(gainLondon.getDayOfWeek());
        int lossDayIndex = londonDayIndex(lossLondon.getDayOfWeek());
        int gainSlot = gainDayIndex * 24 + gainLondon.getHour();
        int lossSlot = lossDayIndex * 24 + lossLondon.getHour();

        BigDecimal ref = wd.referencePrice;
        BigDecimal maxGainPct = maxHigh.subtract(ref)
                .divide(ref, 10, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));
        BigDecimal maxLossPct = ref.subtract(minLow)
                .divide(ref, 10, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));

        return new ExtremeInfo(wd.friday, ref, maxHigh, maxHighBar, gainLondon,
                gainDayIndex, gainLondon.getHour(), gainSlot, maxGainPct,
                minLow, minLowBar, lossLondon,
                lossDayIndex, lossLondon.getHour(), lossSlot, maxLossPct);
    }

    private static void printHeader(int totalWeekends, int validWeekends,
                                    int reachedWeekends, double tolerancePct, int statsWeekends) {
        System.out.println("==================================================");
        System.out.println("周末：伦敦周五22:00 ~ 周日23:00（不含周日23:00）");
        System.out.println("参考价：伦敦周五22:00 收盘价（周五21:00那根K线的close）");
        System.out.printf("到过判定：有效K线价格区间与 [ref*(1%+.4f%%), ref*(1%+.4f%%)] 有交集%n",
                -tolerancePct, tolerancePct);
        System.out.println("统计对象：每个统计周末中，首次达到周末最高价 / 最低价的 K 线所属伦敦小时槽位");
        System.out.println("只统计到过的周末 = " + REQUIRE_REACHED);
        System.out.println("==================================================");
        System.out.printf("总周末数=%d, 有效周末=%d, 到过=%d, 进入统计的周末=%d%n",
                totalWeekends, validWeekends, reachedWeekends, statsWeekends);
        System.out.println("==================================================");
        System.out.println();
    }

    private static void printDistribution(String title, Map<Integer, Integer> slotCount, int total) {
        System.out.println(title);
        System.out.printf("%-12s %8s %10s %12s%n", "slot", "笔数", "占比", "累计占比");
        int[] dayTotals = new int[3];
        int cumulative = 0;
        for (int key = SLOT_MAX; key >= SLOT_MIN; key--) {
            int cnt = slotCount.getOrDefault(key, 0);
            int dayIndex = key / 24;
            dayTotals[dayIndex] += cnt;
            if (cnt == 0 && !PRINT_EMPTY_SLOTS) {
                continue;
            }
            cumulative += cnt;
            System.out.printf(Locale.US, "%-12s %8d %9.2f%% %11.2f%%%n",
                    slotLabel(key), cnt, cnt * 100.0D / total,
                    cumulative * 100.0D / total);
        }
        System.out.println("--------------------------------------------------");
        System.out.printf(Locale.US, "%-12s %8d %9.2f%% %11.2f%%%n",
                "总计", total, 100.00D, 100.00D);
        System.out.println("--------------------------------------------------");
        System.out.println("【按天汇总（倒序）】");
        String[] names = {"周五", "周六", "周日"};
        for (int i = 2; i >= 0; i--) {
            System.out.printf(Locale.US, "%s: %d (%.2f%%)%n",
                    names[i], dayTotals[i], dayTotals[i] * 100.0D / total);
        }
        System.out.println("==================================================");
    }

    private static void printDominantSummary(List<ExtremeInfo> infos) {
        int gainDominant = 0;
        int lossDominant = 0;
        int equal = 0;
        double sumGain = 0;
        double sumLoss = 0;
        double maxGainSeen = Double.NEGATIVE_INFINITY;
        double maxLossSeen = Double.NEGATIVE_INFINITY;
        for (ExtremeInfo info : infos) {
            double g = info.maxGainPct.doubleValue();
            double l = info.maxLossPct.doubleValue();
            sumGain += g;
            sumLoss += l;
            if (g > maxGainSeen) maxGainSeen = g;
            if (l > maxLossSeen) maxLossSeen = l;
            int cmp = info.maxGainPct.compareTo(info.maxLossPct);
            if (cmp > 0) gainDominant++;
            else if (cmp < 0) lossDominant++;
            else equal++;
        }
        int n = infos.size();
        System.out.println("【极值幅度统计】");
        System.out.printf(Locale.US, "平均最大涨幅=%.4f%%, 平均最大跌幅=%.4f%%%n",
                sumGain / n, sumLoss / n);
        System.out.printf(Locale.US, "单周末最大涨幅=%.4f%%, 单周末最大跌幅=%.4f%%%n",
                maxGainSeen, maxLossSeen);
        System.out.printf(Locale.US, "涨幅主导=%d (%.2f%%), 跌幅主导=%d (%.2f%%)%s%n",
                gainDominant, gainDominant * 100.0D / n,
                lossDominant, lossDominant * 100.0D / n,
                equal > 0 ? String.format(", 相等=%d", equal) : "");
        System.out.println("==================================================");
    }

    private static void printDetail(List<ExtremeInfo> infos) {
        System.out.println("---------------- 明细（进入统计的周末） ----------------");
        System.out.printf("%-12s %-10s %-20s %-10s %-10s %-20s %-10s %-10s%n",
                "周五", "参考价",
                "最大涨幅K线(伦敦)", "slot", "涨幅%",
                "最大跌幅K线(伦敦)", "slot", "跌幅%");
        for (ExtremeInfo info : infos) {
            System.out.printf(Locale.US, "%-12s %-10s %-20s %-10s %+10.4f %-20s %-10s %+10.4f%n",
                    info.friday,
                    info.referencePrice.toPlainString(),
                    info.gainLondonTime.toString(), slotLabel(info.maxGainSlot),
                    info.maxGainPct.doubleValue(),
                    info.lossLondonTime.toString(), slotLabel(info.maxLossSlot),
                    info.maxLossPct.doubleValue());
        }
        System.out.println("==================================================");
    }

    private static String slotLabel(int key) {
        int dayIndex = key / 24;
        int hour = key % 24;
        return String.format("%s%02d:00", DAY_LABELS[dayIndex], hour);
    }

    private static int londonDayIndex(DayOfWeek dow) {
        switch (dow) {
            case FRIDAY:   return 0;
            case SATURDAY: return 1;
            case SUNDAY:   return 2;
            default:
                throw new IllegalArgumentException("not a weekend day: " + dow);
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
                        LocalDateTime ldt = rs.getObject("trade_ts", LocalDateTime.class);
                        model.setTradeTs(ldt == null ? null : Timestamp.valueOf(ldt));
                        list.add(model);
                    }
                }
            }
        }
        return list;
    }

    private static ZonedDateTime toLondon(Timestamp ts) {
        LocalDateTime ldt = ts.toLocalDateTime();
        return ldt.atZone(BJ).withZoneSameInstant(LONDON);
    }

    private static boolean isWeekend(ZonedDateTime london) {
        DayOfWeek dow = london.getDayOfWeek();
        LocalTime t = london.toLocalTime();
        switch (dow) {
            case FRIDAY:   return !t.isBefore(WEEKEND_START);
            case SATURDAY: return true;
            case SUNDAY:   return t.isBefore(WEEKEND_END);
            default:       return false;
        }
    }

    private static LocalDate weekendFriday(ZonedDateTime london) {
        DayOfWeek dow = london.getDayOfWeek();
        LocalDate d = london.toLocalDate();
        switch (dow) {
            case FRIDAY:   return d;
            case SATURDAY: return d.minusDays(1);
            case SUNDAY:   return d.minusDays(2);
            default:
                throw new IllegalArgumentException("not a weekend time: " + london);
        }
    }

    private static class WeekendData {
        final LocalDate friday;
        final Timeseries referenceTs;
        final BigDecimal referencePrice;
        final boolean referenceValid;
        final long referenceGapMinutes;
        final int skipFirstBars;

        int totalBars;
        final List<Timeseries> skippedBars = new ArrayList<>();
        final List<Timeseries> bars = new ArrayList<>();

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
            this.referenceValid = gap > 0 && gap <= MAX_REFERENCE_GAP_MINUTES;
        }

        void add(Timeseries ts) {
            totalBars++;
            if (totalBars <= skipFirstBars) {
                skippedBars.add(ts);
                return;
            }
            bars.add(ts);
        }
    }

    private static class ExtremeInfo {
        final LocalDate friday;
        final BigDecimal referencePrice;

        final BigDecimal maxHigh;
        final Timeseries maxHighBar;
        final ZonedDateTime gainLondonTime;
        final int gainDayIndex;
        final int gainHour;
        final int maxGainSlot;
        final BigDecimal maxGainPct;

        final BigDecimal minLow;
        final Timeseries minLowBar;
        final ZonedDateTime lossLondonTime;
        final int lossDayIndex;
        final int lossHour;
        final int maxLossSlot;
        final BigDecimal maxLossPct;

        ExtremeInfo(LocalDate friday, BigDecimal referencePrice,
                    BigDecimal maxHigh, Timeseries maxHighBar, ZonedDateTime gainLondonTime,
                    int gainDayIndex, int gainHour, int maxGainSlot, BigDecimal maxGainPct,
                    BigDecimal minLow, Timeseries minLowBar, ZonedDateTime lossLondonTime,
                    int lossDayIndex, int lossHour, int maxLossSlot, BigDecimal maxLossPct) {
            this.friday = friday;
            this.referencePrice = referencePrice;
            this.maxHigh = maxHigh;
            this.maxHighBar = maxHighBar;
            this.gainLondonTime = gainLondonTime;
            this.gainDayIndex = gainDayIndex;
            this.gainHour = gainHour;
            this.maxGainSlot = maxGainSlot;
            this.maxGainPct = maxGainPct;
            this.minLow = minLow;
            this.minLowBar = minLowBar;
            this.lossLondonTime = lossLondonTime;
            this.lossDayIndex = lossDayIndex;
            this.lossHour = lossHour;
            this.maxLossSlot = maxLossSlot;
            this.maxLossPct = maxLossPct;
        }
    }
}