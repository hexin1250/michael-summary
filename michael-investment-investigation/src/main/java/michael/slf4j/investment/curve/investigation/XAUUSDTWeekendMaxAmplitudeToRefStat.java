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
 * 每个周末（伦敦周五22:00 ~ 周日23:00，不含周日23:00）先算出该周末的
 * "最大涨跌幅"（相对周五收盘价），只有这个最大值 > 0.5% 时，
 * 才记录该最大值发生在伦敦时间的哪个"星期几 + 小时"槽位。
 *
 * 规则：
 * - 参考价 ref = 伦敦周五22:00收盘价（伦敦周五21:00那根K线的close）。
 * - 每周末最大涨跌幅 = max over 有效K线 of max((high-ref)/ref, (ref-low)/ref) * 100%。
 * - 每个周末固定去掉第一个小时K线（伦敦周五22:00那条）。
 * - 每个周末只有 1 个"最大涨跌幅"，对应 1 根K线、1 个槽位。
 * - 只有该周末的最大涨跌幅 > 阈值（默认 0.5%）时，才把该槽位计入；
 *   同一槽位跨周末取历史最大涨跌幅。
 * - 输出按伦敦时间顺序（周五22:00 -> 周日22:00），只显示有记录的槽位。
 */
public class XAUUSDTWeekendMaxAmplitudeToRefStat {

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
    private static final double AMPLITUDE_THRESHOLD_PCT = 0.5D;

    /** 小时槽位编码：dayIndex*24 + hour，dayIndex: 周五=0, 周六=1, 周日=2 */
    private static final String[] DAY_LABELS = {"周五", "周六", "周日"};
    private static final int SLOT_MIN = 22; // 周五22:00
    private static final int SLOT_MAX = 70; // 周日22:00（周日23:00 不含）

    /** 是否打印每个 slot 最大振幅对应的 K 线明细 */
    private static final boolean PRINT_DETAIL = false;

    public static void main(String[] args) throws SQLException {
        List<Timeseries> all = loadTimeseries();
        System.out.printf("加载 %s %s 数据 %d 条，amplitudeThreshold=%.4f%%%n",
                SECURITY, FREQ, all.size(), AMPLITUDE_THRESHOLD_PCT);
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

        // slot -> 该槽位历史最大振幅（只来自"该周末最大值"的K线）
        NavigableMap<Integer, SlotMaxInfo> slotMap = new TreeMap<>();
        int validWeekends = 0;
        int weekendsAboveThreshold = 0;
        int totalValidBars = 0;

        for (WeekendData wd : weekendMap.values()) {
            if (!wd.referenceValid || wd.bars.isEmpty() || wd.referencePrice == null) {
                continue;
            }
            validWeekends++;
            BigDecimal ref = wd.referencePrice;

            // 找出该周末的最大振幅及对应K线
            double maxAmp = 0.0D;
            Timeseries maxBar = null;
            for (Timeseries ts : wd.bars) {
                totalValidBars++;
                if (ts.getHigh() == null || ts.getLow() == null) {
                    continue;
                }
                double amp = amplitudePct(ts, ref);
                if (maxBar == null || amp > maxAmp) {
                    maxAmp = amp;
                    maxBar = ts;
                }
            }
            if (maxBar == null) {
                continue;
            }

            // 只有该周末的"最大涨跌幅" > 阈值时，才记录该槽位
            if (maxAmp > AMPLITUDE_THRESHOLD_PCT) {
                weekendsAboveThreshold++;
                ZonedDateTime london = toLondon(maxBar.getTradeTs());
                int dayIndex = londonDayIndex(london.getDayOfWeek());
                int slot = dayIndex * 24 + london.getHour();
                SlotMaxInfo existing = slotMap.get(slot);
                if (existing == null || maxAmp > existing.amplitudePct) {
                    slotMap.put(slot, new SlotMaxInfo(slot, maxAmp, maxBar, wd.friday, ref));
                }
            }
        }

        printStatistics(weekendMap.size(), validWeekends, weekendsAboveThreshold,
                totalValidBars, slotMap);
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

    private static void printStatistics(int totalWeekends, int validWeekends,
                                        int weekendsAboveThreshold,
                                        int totalValidBars,
                                        NavigableMap<Integer, SlotMaxInfo> slotMap) {
        System.out.println("==================================================");
        System.out.println("周末：伦敦周五22:00 ~ 周日23:00（不含周日23:00）");
        System.out.println("参考价：伦敦周五22:00收盘价（周五21:00那根K线的close）");
        System.out.println("每个周末去掉第 1 根小时K线（伦敦周五22:00那条）");
        System.out.printf("每周末最大涨跌幅 > %.4f%% 时，记录该最大值所在槽位%n",
                AMPLITUDE_THRESHOLD_PCT);
        System.out.println("按伦敦时间顺序（周五22:00 -> 周日22:00），只显示有记录的槽位");
        System.out.println("==================================================");
        System.out.printf("总周末数=%d，有效周末=%d，最大涨跌幅超阈值的周末=%d，有效 K 线=%d%n",
                totalWeekends, validWeekends, weekendsAboveThreshold, totalValidBars);

        if (slotMap.isEmpty()) {
            System.out.println("没有周末的最大涨跌幅超过 " + AMPLITUDE_THRESHOLD_PCT + "%。");
            return;
        }

        System.out.println("==================================================");
        System.out.printf("%-12s %12s%n", "伦敦时间", "最大涨跌幅");
        System.out.println("------------------------------------------------------------------");
        for (int key = SLOT_MIN; key <= SLOT_MAX; key++) {
            SlotMaxInfo info = slotMap.get(key);
            if (info == null) {
                continue;
            }
            System.out.printf(Locale.US, "%-12s %11.4f%%%n",
                    slotLabel(key), info.amplitudePct);
        }
        System.out.println("==================================================");

        if (PRINT_DETAIL) {
            System.out.println("---------------- 明细 ----------------");
            for (SlotMaxInfo info : slotMap.values()) {
                System.out.printf(Locale.US,
                        "%s: 振幅=%.4f%%, 周五=%s, ref=%s, trade_ts=%s, high=%s, low=%s%n",
                        slotLabel(info.slot), info.amplitudePct, info.friday,
                        info.referencePrice.toPlainString(),
                        info.bar.getTradeTs(),
                        info.bar.getHigh().toPlainString(),
                        info.bar.getLow().toPlainString());
            }
        }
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

    private static class SlotMaxInfo {
        final int slot;
        final double amplitudePct;
        final Timeseries bar;
        final LocalDate friday;
        final BigDecimal referencePrice;

        SlotMaxInfo(int slot, double amplitudePct, Timeseries bar,
                    LocalDate friday, BigDecimal referencePrice) {
            this.slot = slot;
            this.amplitudePct = amplitudePct;
            this.bar = bar;
            this.friday = friday;
            this.referencePrice = referencePrice;
        }
    }
}