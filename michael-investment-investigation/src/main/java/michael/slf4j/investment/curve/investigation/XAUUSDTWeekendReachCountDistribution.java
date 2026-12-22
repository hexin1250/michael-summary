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
import java.util.NavigableMap;
import java.util.TreeMap;

import org.apache.commons.dbcp2.BasicDataSource;

import michael.slf4j.investment.model.Timeseries;

/**
 * 统计 XAUUSDT 1H 数据中：
 * 每个周末（伦敦周五22:00 ~ 周日23:00，不含周日23:00）内，
 * 有效 K 线"到过"周五收盘价（伦敦周五22:00收盘价）的次数分布。
 *
 * 到过判定：有效 K 线的价格区间与容差区间有交集，容差默认 ±0.05%。
 *   容差区间 = [ref*(1-tol), ref*(1+tol)]
 *   bar.high >= ref*(1-tol) && bar.low <= ref*(1+tol)
 * 次数：该周末内满足上述条件的有效 K 线根数（被跳过的 K 线不计入）。
 *
 * 周末定义：伦敦时间 周五22:00 ~ 周日23:00（不含周日23:00）
 * 参考价  ：伦敦周五22:00收盘价（伦敦周五21:00那根K线的close），
 *           由 java.time 自动处理伦敦夏令时/冬令时。
 *
 * 可配置：
 *   1) 周末开始后跳过前 N 根 K 线（默认 1，即去掉伦敦周五22:00那根）。
 *   2) 容差百分比（默认 0.05，即 ±0.05%）。
 *   命令行覆盖：
 *      java ... XAUUSDTWeekendReachCountDistribution 2 0.1
 *      表示跳过前 2 根、容差 ±0.1%。
 *
 * 输出：到过次数 -> 周末数 的分布，按次数正序（0,1,2,...），含占比与累计占比。
 */
public class XAUUSDTWeekendReachCountDistribution {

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

    /** "到过"的容差百分比，默认 0.05 表示 ±0.05% */
    private static final double DEFAULT_TOLERANCE_PCT = 0.05D;

    /** 不显示周末数为 0 的次数行 */
    private static final boolean PRINT_EMPTY_COUNTS = false;

    /** 是否打印每个周末的到过次数明细 */
    private static final boolean PRINT_DETAIL = false;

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

        // 每个有效周末的到过次数
        List<ReachCountInfo> infos = new ArrayList<>();
        int validWeekends = 0;
        for (WeekendData wd : weekendMap.values()) {
            if (!wd.referenceValid || wd.bars.isEmpty() || wd.referencePrice == null) {
                continue;
            }
            validWeekends++;
            BigDecimal tolFrac = BigDecimal.valueOf(tol)
                    .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
            BigDecimal lower = wd.referencePrice.multiply(BigDecimal.ONE.subtract(tolFrac));
            BigDecimal upper = wd.referencePrice.multiply(BigDecimal.ONE.add(tolFrac));

            int count = 0;
            for (Timeseries ts : wd.bars) {
                if (ts.getLow() == null || ts.getHigh() == null) {
                    continue;
                }
                if (ts.getHigh().compareTo(lower) >= 0 && ts.getLow().compareTo(upper) <= 0) {
                    count++;
                }
            }
            infos.add(new ReachCountInfo(wd.friday, wd.referencePrice, count, wd.bars.size()));
        }

        printStatistics(weekendMap.size(), validWeekends, infos, tol);

        if (PRINT_DETAIL && !infos.isEmpty()) {
            printDetail(infos);
        }
    }

    private static void printStatistics(int totalWeekends, int validWeekends,
                                        List<ReachCountInfo> infos, double tolerancePct) {
        System.out.println("==================================================");
        System.out.println("周末：伦敦周五22:00 ~ 周日23:00（不含周日23:00）");
        System.out.println("参考价：伦敦周五22:00 收盘价（周五21:00那根K线的close）");
        System.out.printf("到过判定：有效K线价格区间与 [ref*(1%+.4f%%), ref*(1%+.4f%%)] 有交集%n",
                -tolerancePct, tolerancePct);
        System.out.println("统计对象：每个有效周末内到过参考价的有效 K 线根数");
        System.out.println("==================================================");
        System.out.printf("总周末数=%d, 有效周末=%d%n", totalWeekends, validWeekends);
        System.out.println("==================================================");
        System.out.println();

        if (infos.isEmpty()) {
            System.out.println("（无有效周末，跳过次数分布）");
            return;
        }

        // 次数分布
        NavigableMap<Integer, Integer> countDist = new TreeMap<>();
        int reachedWeekends = 0;
        long totalCount = 0;
        int maxCount = 0;
        for (ReachCountInfo info : infos) {
            countDist.merge(info.reachCount, 1, Integer::sum);
            if (info.reachCount > 0) {
                reachedWeekends++;
            }
            totalCount += info.reachCount;
            if (info.reachCount > maxCount) {
                maxCount = info.reachCount;
            }
        }
        int n = infos.size();

        System.out.printf(Locale.US, "到过比例=%.2f%%（%d/%d）%n",
                reachedWeekends * 100.0D / n, reachedWeekends, n);
        System.out.printf(Locale.US, "平均到过次数=%.2f 根/周末，最大到过次数=%d 根%n",
                totalCount * 1.0D / n, maxCount);
        System.out.println();

        System.out.println("【每个周末到过周五收盘价（容差±" + tolerancePct + "%）的次数分布（按次数正序）】");
        System.out.printf("%-12s %10s %10s %12s%n", "到过次数", "周末数", "占比", "累计占比");
        System.out.println("------------------------------------------------------------------");
        int cumulative = 0;
        for (int c = 0; c <= maxCount; c++) {
            int cnt = countDist.getOrDefault(c, 0);
            if (cnt == 0 && !PRINT_EMPTY_COUNTS) {
                continue;
            }
            cumulative += cnt;
            System.out.printf(Locale.US, "%-12s %10d %9.2f%% %11.2f%%%n",
                    c + " 次", cnt, cnt * 100.0D / n, cumulative * 100.0D / n);
        }
        System.out.println("------------------------------------------------------------------");
        System.out.printf(Locale.US, "%-12s %10d %9.2f%% %11.2f%%%n",
                "总计", n, 100.00D, 100.00D);
        System.out.println("累计占比含义：到过次数 ≤ 当前次数的周末占比");
        System.out.println("==================================================");
    }

    private static void printDetail(List<ReachCountInfo> infos) {
        System.out.println("---------------- 明细（有效周末） ----------------");
        System.out.printf("%-12s %-11s %10s %10s%n",
                "周五", "参考价", "有效K线数", "到过次数");
        for (ReachCountInfo info : infos) {
            System.out.printf("%-12s %-11s %10d %10d%n",
                    info.friday,
                    info.referencePrice.toPlainString(),
                    info.validBars,
                    info.reachCount);
        }
        System.out.println("==================================================");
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

    private static class ReachCountInfo {
        final LocalDate friday;
        final BigDecimal referencePrice;
        final int reachCount;
        final int validBars;

        ReachCountInfo(LocalDate friday, BigDecimal referencePrice, int reachCount, int validBars) {
            this.friday = friday;
            this.referencePrice = referencePrice;
            this.reachCount = reachCount;
            this.validBars = validBars;
        }
    }
}