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
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import org.apache.commons.dbcp2.BasicDataSource;

import michael.slf4j.investment.model.Timeseries;

/**
 * 基准统计：每个周末的"最大涨跌幅"（相对周五收盘价）按 0.1% 区间分桶，
 * 并额外出明细：最大涨跌幅 >= 1% 的周末，显示北京时间和具体涨跌幅。
 */
public class XAUUSDTWeekendMaxAmplitudeBucketStat {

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

    private static final long MAX_REFERENCE_GAP_MINUTES = 60L;

    /** 每个统计区间的宽度：0.1% */
    private static final double BUCKET_STEP = 0.1D;

    /** 不显示周末数为 0 的区间 */
    private static final boolean PRINT_EMPTY_BUCKETS = false;

    /** 是否打印每个周末的明细 */
    private static final boolean PRINT_DETAIL = false;

    /** 明细输出的阈值：最大涨跌幅 >= 1% */
    private static final double DETAIL_THRESHOLD_PCT = 1.0D;

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static void main(String[] args) throws SQLException {
        List<Timeseries> all = loadTimeseries();
        System.out.printf("加载 %s %s 数据 %d 条%n", SECURITY, FREQ, all.size());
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
                wd = new WeekendData(friday, lastBeforeWeekend);
                weekendMap.put(friday, wd);
            }
            wd.add(ts);
        }

        NavigableMap<Integer, List<WeekendAmpRecord>> buckets = new TreeMap<>();
        List<WeekendAmpRecord> aboveThresholdList = new ArrayList<>();
        int total = 0;
        int validWeekends = 0;
        for (WeekendData wd : weekendMap.values()) {
            if (!wd.referenceValid || wd.bars.isEmpty() || wd.referencePrice == null) {
                continue;
            }
            validWeekends++;
            MaxAmpResult result = computeMaxAmplitudePct(wd);
            if (result.maxBar == null) {
                continue;
            }
            int bucket = (int) Math.floor(result.maxAmp / BUCKET_STEP + 1e-12D);
            WeekendAmpRecord rec = new WeekendAmpRecord(
                    wd.friday, wd.referencePrice, result.maxAmp, bucket, result.maxBar);
            buckets.computeIfAbsent(bucket, k -> new ArrayList<>()).add(rec);
            if (result.maxAmp >= DETAIL_THRESHOLD_PCT) {
                aboveThresholdList.add(rec);
            }
            total++;
        }

        printStatistics(weekendMap.size(), validWeekends, total, buckets);
        printAboveThresholdDetail(aboveThresholdList);
    }

    /** 该周末所有有效K线相对参考价的振幅最大值 + 对应K线 */
    private static MaxAmpResult computeMaxAmplitudePct(WeekendData wd) {
        BigDecimal ref = wd.referencePrice;
        double max = 0.0D;
        Timeseries maxBar = null;
        for (Timeseries ts : wd.bars) {
            if (ts.getHigh() == null || ts.getLow() == null) {
                continue;
            }
            double amp = amplitudePct(ts, ref);
            if (maxBar == null || amp > max) {
                max = amp;
                maxBar = ts;
            }
        }
        return new MaxAmpResult(max, maxBar);
    }

    /** 相对参考价的振幅 = max((high-ref)/ref, (ref-low)/ref) * 100% */
    private static double amplitudePct(Timeseries ts, BigDecimal ref) {
        if (ts.getHigh() == null || ts.getLow() == null
                || ref == null || ref.signum() == 0) {
            return 0.0D;
        }
        BigDecimal up = ts.getHigh().subtract(ref)
                .divide(ref, 10, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));
        BigDecimal down = ref.subtract(ts.getLow())
                .divide(ref, 10, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));
        return Math.max(up.doubleValue(), down.doubleValue());
    }

    private static void printStatistics(int totalWeekends, int validWeekends, int total,
                                        NavigableMap<Integer, List<WeekendAmpRecord>> buckets) {
        System.out.println("==================================================");
        System.out.println("周末：伦敦周五22:00 ~ 周日23:00（不含周日23:00）");
        System.out.println("参考价：伦敦周五22:00收盘价（周五21:00那根K线的close）");
        System.out.println("每个周末去掉第 1 根小时K线（伦敦周五22:00那条），其余参与统计");
        System.out.println("每周末最大涨跌幅 = 该周末所有有效K线相对参考价振幅的最大值");
        System.out.println("==================================================");
        System.out.printf("总周末数=%d，有效周末=%d%n", totalWeekends, validWeekends);
        System.out.println("==================================================");

        if (total == 0) {
            System.out.println("（无有效周末数据）");
            return;
        }

        int firstBucket = buckets.firstKey();
        int lastBucket = buckets.lastKey();
        int cumulative = 0;

        System.out.println("--------------------------------------------------");
        System.out.printf("%-20s %10s %10s %12s%n", "区间", "周末数", "占比", "累计占比");
        System.out.println("--------------------------------------------------");
        for (int b = firstBucket; b <= lastBucket; b++) {
            List<WeekendAmpRecord> list = buckets.get(b);
            int cnt = list == null ? 0 : list.size();
            if (cnt == 0 && !PRINT_EMPTY_BUCKETS) {
                continue;
            }
            cumulative += cnt;
            double from = b * BUCKET_STEP;
            double to = (b + 1) * BUCKET_STEP;
            System.out.printf(Locale.US, "%-20s %10d %9.2f%% %11.2f%%%n",
                    String.format(Locale.US, "%.1f%% - %.1f%%", from, to),
                    cnt,
                    cnt * 100.0D / total,
                    cumulative * 100.0D / total);
        }
        System.out.println("--------------------------------------------------");
        System.out.printf(Locale.US, "%-20s %10d %9.2f%% %11.2f%%%n",
                "总计", total, 100.00D, 100.00D);
        System.out.println("==================================================");

        WeekendAmpRecord maxRec = null;
        for (List<WeekendAmpRecord> list : buckets.values()) {
            for (WeekendAmpRecord rec : list) {
                if (maxRec == null || rec.maxAmpPct > maxRec.maxAmpPct) {
                    maxRec = rec;
                }
            }
        }
        if (maxRec != null) {
            System.out.printf(Locale.US, "最大振幅：周五=%s, ref=%s, maxAmp=%.4f%%%n",
                    maxRec.friday,
                    maxRec.referencePrice.toPlainString(),
                    maxRec.maxAmpPct);
        }

        if (PRINT_DETAIL) {
            System.out.println("---------------- detail ----------------");
            for (Map.Entry<Integer, List<WeekendAmpRecord>> entry : buckets.entrySet()) {
                for (WeekendAmpRecord rec : entry.getValue()) {
                    System.out.printf(Locale.US, "%s ref=%s maxAmp=%.4f%% bucket=%d%n",
                            rec.friday, rec.referencePrice.toPlainString(),
                            rec.maxAmpPct, rec.bucket);
                }
            }
        }
    }

    /** 输出最大涨跌幅 >= 1% 的周末明细：北京时间、伦敦时间、最大涨跌幅 */
    private static void printAboveThresholdDetail(List<WeekendAmpRecord> list) {
        System.out.println();
        System.out.printf("【每周末最大涨跌幅 >= %.1f%% 明细（按 K 线时间正序）】%n", DETAIL_THRESHOLD_PCT);
        if (list.isEmpty()) {
            System.out.println("（无符合条件的周末）");
            return;
        }
        // 按 K 线 trade_ts 升序
        list.sort(Comparator.comparing(r -> r.maxBar.getTradeTs()));

        System.out.println("=================================================================================");
        System.out.printf("%-12s %-20s %-20s %12s%n",
                "周五", "北京K线时间", "伦敦K线时间", "最大涨跌幅");
        System.out.println("=================================================================================");
        for (WeekendAmpRecord rec : list) {
            LocalDateTime bjLdt = rec.maxBar.getTradeTs().toLocalDateTime();
            ZonedDateTime london = toLondon(rec.maxBar.getTradeTs());
            System.out.printf(Locale.US, "%-12s %-20s %-20s %11.4f%%%n",
                    rec.friday,
                    bjLdt.format(FMT),
                    london.toLocalDateTime().format(FMT),
                    rec.maxAmpPct);
        }
        System.out.println("=================================================================================");
        System.out.printf("共 %d 个周末%n", list.size());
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

    private static class MaxAmpResult {
        final double maxAmp;
        final Timeseries maxBar;

        MaxAmpResult(double maxAmp, Timeseries maxBar) {
            this.maxAmp = maxAmp;
            this.maxBar = maxBar;
        }
    }

    private static class WeekendData {
        final LocalDate friday;
        final Timeseries referenceTs;
        final BigDecimal referencePrice;
        final boolean referenceValid;
        final long referenceGapMinutes;

        int totalBars;
        Timeseries skippedFirstBar;
        final List<Timeseries> bars = new ArrayList<>();

        WeekendData(LocalDate friday, Timeseries ref) {
            this.friday = friday;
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
            if (totalBars == 1) {
                skippedFirstBar = ts;
                return;
            }
            bars.add(ts);
        }
    }

    private static class WeekendAmpRecord {
        final LocalDate friday;
        final BigDecimal referencePrice;
        final double maxAmpPct;
        final int bucket;
        final Timeseries maxBar;

        WeekendAmpRecord(LocalDate friday, BigDecimal referencePrice,
                         double maxAmpPct, int bucket, Timeseries maxBar) {
            this.friday = friday;
            this.referencePrice = referencePrice;
            this.maxAmpPct = maxAmpPct;
            this.bucket = bucket;
            this.maxBar = maxBar;
        }
    }
}