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
 * 在"到过"周五收盘价（伦敦周五22:00收盘价）的周末里，
 * 最后一次触及该价格发生在伦敦时间的哪个小时槽位（如 周六10:00、周日21:00）。
 *
 * 与 XAUUSDTWeekendLastReachTime 的区别：
 * "到过"的判定放宽为"容差区间相交"，容差由 TOLERANCE_PCT 配置（默认 0.05%）。
 *   容差区间 = [fridayClose * (1 - tol), fridayClose * (1 + tol)]
 *   某根有效 K 线满足 high >= fridayClose*(1-tol) 且 low <= fridayClose*(1+tol)
 *   即视为该根"到过"（价格区间与容差区间有交集）。
 *
 * 周末定义：伦敦时间 周五22:00 ~ 周日23:00（不含周日23:00）
 * 参考价  ：伦敦周五22:00收盘价（伦敦周五21:00那根K线的close），
 *           由 java.time 自动处理伦敦夏令时/冬令时。
 * 最后一次：取所有有效 K 线中最后一根"到过"的 K 线，记录其伦敦时间槽位。
 *
 * 可配置：
 *   1) 周末开始后跳过前 N 根 K 线（默认 1，即去掉伦敦周五22:00那根），
 *      被跳过的 K 线即使"到过"也不计入。
 *   2) 容差百分比（默认 0.05，即 ±0.05%）。
 *   命令行覆盖：
 *      java ... XAUUSDTWeekendLastReachTimeTolerance 2 0.1
 *      表示跳过前 2 根、容差 ±0.1%。
 *
 * 输出：时间分布按时间倒序（周日22:00 -> 周五22:00），并给出累计占比；
 *       只显示 count > 0 的时间槽位。
 */
public class XAUUSDTWeekendLastReachTimeTolerance {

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

    /** 周末开始后跳过前 N 根 K 线（默认 1，去掉伦敦周五22:00那根） */
    private static final int DEFAULT_SKIP_FIRST_BARS = 1;
    private static final long MAX_REFERENCE_GAP_MINUTES = 60L;

    /**
     * 【可配置】"到过"的容差百分比，默认 0.05 表示 ±0.05%。
     * 容差区间 = [fridayClose * (1 - tol/100), fridayClose * (1 + tol/100)]
     */
    private static final double DEFAULT_TOLERANCE_PCT = 0.05D;

    /** 小时槽位编码：dayIndex*24 + hour，dayIndex: 周五=0, 周六=1, 周日=2 */
    private static final String[] DAY_LABELS = {"周五", "周六", "周日"};
    private static final int SLOT_MIN = 22; // 周五22:00
    private static final int SLOT_MAX = 70; // 周日22:00

    /** 不显示次数为 0 的槽位 */
    private static final boolean PRINT_EMPTY_SLOTS = false;

    /** 是否打印每个到过周末的明细 */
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
        System.out.printf("加载 %s %s 数据 %d 条，skipFirstBars=%d，tolerance=±%.4f%%%n",
                SECURITY, FREQ, all.size(), skipFirstBars, tol);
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

        Map<Integer, Integer> slotCount = new TreeMap<>();
        int validWeekends = 0;
        int reachedWeekends = 0;
        List<ReachInfo> details = new ArrayList<>();

        for (WeekendData wd : weekendMap.values()) {
            if (!wd.referenceValid || wd.bars.isEmpty() || wd.referencePrice == null) {
                continue;
            }
            validWeekends++;
            ReachInfo info = findLastReach(wd, tol);
            if (info == null) {
                continue;
            }
            reachedWeekends++;
            slotCount.merge(info.dayIndex * 24 + info.hour, 1, Integer::sum);
            details.add(info);
        }

        printStatistics(weekendMap.size(), validWeekends, reachedWeekends, slotCount, tol);
        if (PRINT_DETAIL && !details.isEmpty()) {
            printDetail(details, tol);
        }
    }

    /**
     * 在有效 K 线中找最后一根与容差区间有交集的 K 线，返回其伦敦时间槽位。
     * 容差区间 = [ref*(1-tol), ref*(1+tol)]
     * 交集条件：bar.high >= ref*(1-tol) && bar.low <= ref*(1+tol)
     */
    private static ReachInfo findLastReach(WeekendData wd, double tolerancePct) {
        BigDecimal ref = wd.referencePrice;
        BigDecimal tolFrac = BigDecimal.valueOf(tolerancePct)
                .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
        BigDecimal lower = ref.multiply(BigDecimal.ONE.subtract(tolFrac));
        BigDecimal upper = ref.multiply(BigDecimal.ONE.add(tolFrac));

        Timeseries last = null;
        for (Timeseries ts : wd.bars) {
            if (ts.getLow() == null || ts.getHigh() == null) {
                continue;
            }
            // 区间相交：high >= lower && low <= upper
            if (ts.getHigh().compareTo(lower) >= 0 && ts.getLow().compareTo(upper) <= 0) {
                last = ts;
            }
        }
        if (last == null) {
            return null;
        }
        ZonedDateTime london = toLondon(last.getTradeTs());
        int dayIndex = londonDayIndex(london.getDayOfWeek());
        // 关键修复：构造时把 ref 一并传入，不再留 null 占位
        return new ReachInfo(wd.friday, ref, last, london, dayIndex,
                london.getHour(), lower, upper);
    }

    private static void printStatistics(int totalWeekends, int validWeekends,
                                        int reachedWeekends, Map<Integer, Integer> slotCount,
                                        double tolerancePct) {
        int missed = validWeekends - reachedWeekends;
        System.out.println("==================================================");
        System.out.println("周末：伦敦周五22:00 ~ 周日23:00（不含周日23:00）");
        System.out.println("参考价：伦敦周五22:00 收盘价（周五21:00那根K线的close）");
        System.out.printf("到过判定：有效K线价格区间与 [ref*(1%+.4f%%), ref*(1%+.4f%%)] 有交集%n",
                -tolerancePct, tolerancePct);
        System.out.println("统计对象：每个周末最后一次到过的 K 线所属伦敦小时槽位");
        System.out.println("==================================================");
        System.out.printf("总周末数=%d, 有效周末=%d, 到过=%d, 未到过=%d%n",
                totalWeekends, validWeekends, reachedWeekends, missed);
        if (validWeekends > 0) {
            System.out.printf(Locale.US, "到过比例=%.2f%%（%d/%d）%n",
                    reachedWeekends * 100.0D / validWeekends, reachedWeekends, validWeekends);
        }
        System.out.println();

        if (reachedWeekends == 0) {
            System.out.println("（无到过周末，跳过时间分布）");
            return;
        }

        System.out.println("【最后一次到过周五收盘价（容差±" + tolerancePct
                + "%）的时间分布（伦敦时间，按时间倒序）】");
        System.out.printf("%-12s %8s %10s %12s%n", "slot", "笔数", "占比", "累计占比");
        int[] dayTotals = new int[3];
        int cumulative = 0;
        // 倒序遍历：周日22:00 -> 周五22:00
        for (int key = SLOT_MAX; key >= SLOT_MIN; key--) {
            int cnt = slotCount.getOrDefault(key, 0);
            int dayIndex = key / 24;
            dayTotals[dayIndex] += cnt;
            if (cnt == 0 && !PRINT_EMPTY_SLOTS) {
                continue;
            }
            cumulative += cnt;
            System.out.printf(Locale.US, "%-12s %8d %9.2f%% %11.2f%%%n",
                    slotLabel(key), cnt, cnt * 100.0D / reachedWeekends,
                    cumulative * 100.0D / reachedWeekends);
        }
        System.out.println("--------------------------------------------------");
        System.out.printf(Locale.US, "%-12s %8d %9.2f%% %11.2f%%%n",
                "总计", reachedWeekends, 100.00D, 100.00D);
        System.out.println("--------------------------------------------------");
        System.out.println("【按天汇总（倒序）】");
        String[] names = {"周五", "周六", "周日"};
        for (int i = 2; i >= 0; i--) {
            System.out.printf(Locale.US, "%s: %d (%.2f%%)%n",
                    names[i], dayTotals[i], dayTotals[i] * 100.0D / reachedWeekends);
        }
        System.out.println("==================================================");
    }

    private static void printDetail(List<ReachInfo> details, double tolerancePct) {
        System.out.println("---------------- 明细（到过的周末，容差±" + tolerancePct + "%） ----------------");
        System.out.printf("%-12s %-10s %-14s %-14s %-12s %-20s %-10s%n",
                "周五", "参考价", "容差下界", "容差上界",
                "最后触及K线ts", "最后触及伦敦时间", "slot");
        for (ReachInfo info : details) {
            System.out.printf("%-12s %-10s %-14s %-14s %-12s %-20s %-10s%n",
                    info.friday,
                    info.referencePrice.toPlainString(),
                    info.lower.toPlainString(),
                    info.upper.toPlainString(),
                    info.bar.getTradeTs(),
                    info.londonTime.toString(),
                    slotLabel(info.dayIndex * 24 + info.hour));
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

    private static class ReachInfo {
        final LocalDate friday;
        final BigDecimal referencePrice;
        final Timeseries bar;
        final ZonedDateTime londonTime;
        final int dayIndex;
        final int hour;
        final BigDecimal lower;
        final BigDecimal upper;

        ReachInfo(LocalDate friday, BigDecimal referencePrice, Timeseries bar,
                  ZonedDateTime londonTime, int dayIndex, int hour,
                  BigDecimal lower, BigDecimal upper) {
            this.friday = friday;
            this.referencePrice = referencePrice;
            this.bar = bar;
            this.londonTime = londonTime;
            this.dayIndex = dayIndex;
            this.hour = hour;
            this.lower = lower;
            this.upper = upper;
        }
    }
}