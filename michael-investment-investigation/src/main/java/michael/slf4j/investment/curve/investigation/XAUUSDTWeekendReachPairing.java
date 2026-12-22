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
 * 周末"到过"周五收盘价的 K 线与之前大振幅 K 线配对统计。
 *
 * 规则：
 *  - 周末：伦敦周五22:00 ~ 周日23:00（不含周日23:00），排除前 N 根有效K线。
 *  - 参考价：伦敦周五22:00收盘价（周五21:00那根K线的close）。
 *  - "到过"：有效K线价格区间与 [ref*(1-tol), ref*(1+tol)] 有交集，tol 默认 0.05%。
 *  - 配对：遇到一根"到过"K线时，在它之前尚未被消耗的K线中找"最大幅度"那根；
 *          若该最大幅度 > 阈值（默认 0.2%），则这两根配成一组，并消耗那根最大幅度K线；
 *          否则这根"到过"K线不计数。
 *  - 幅度：max((high-ref)/ref*100, (ref-low)/ref*100)，即涨/跌中更大的那个。
 *  - 当前"到过"K线不参与自己的配对，但会作为后续候选（自身幅度 > 阈值时后续可被选中）。
 *
 * 无配对诊断（pairCount==0）按宏观原因两分类：
 *   1) 整个周末没有任何 K 线幅度 > 阈值（自然无可配对的"大幅K线"）；
 *   2) 有大幅K线，但最后一根大幅K线之后未再出现到过收盘价，可细分为：
 *      2-未到过      : 整个周末从未到过收盘价；
 *      2-到过后无大幅: 到过，但最后一次到过不晚于最后一根大幅K线
 *                      （包括"最后一根到过K线自身幅度>阈值但不能与自己配对"）。
 *
 * 输出：总组数、平均组数/周末、配对数分布（从多到少），以及无配对周末诊断。
 *
 * 可配置：
 *   1) skipFirstBars（默认 1）
 *   2) tolerancePct（默认 0.05）
 *   3) amplitudeThresholdPct（默认 0.2）
 *   命令行：java ... XAUUSDTWeekendReachPairing 2 0.1 0.3
 */
public class XAUUSDTWeekendReachPairing {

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
    private static final double DEFAULT_AMPLITUDE_THRESHOLD_PCT = 0.2D;

    /** 不显示周末数为 0 的配对数行 */
    private static final boolean PRINT_EMPTY_PAIRS = false;
    /** 是否打印每个周末的配对明细 */
    private static final boolean PRINT_DETAIL = false;
    /** 是否输出无配对周末的诊断 */
    private static final boolean PRINT_ZERO_PAIR_DETAIL = true;

    public static void main(String[] args) throws SQLException {
        int skipFirstBars = DEFAULT_SKIP_FIRST_BARS;
        double tolerancePct = DEFAULT_TOLERANCE_PCT;
        double amplitudeThresholdPct = DEFAULT_AMPLITUDE_THRESHOLD_PCT;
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
        if (args.length > 2) {
            try {
                amplitudeThresholdPct = Double.parseDouble(args[2].trim());
                if (amplitudeThresholdPct < 0) {
                    System.err.println("amplitudeThresholdPct 不能为负数，回退到默认值 " + DEFAULT_AMPLITUDE_THRESHOLD_PCT);
                    amplitudeThresholdPct = DEFAULT_AMPLITUDE_THRESHOLD_PCT;
                }
            } catch (NumberFormatException e) {
                System.err.println("无法解析 amplitudeThresholdPct [" + args[2] + "]，回退到默认值 " + DEFAULT_AMPLITUDE_THRESHOLD_PCT);
            }
        }
        final double tol = tolerancePct;
        final double ampThreshold = amplitudeThresholdPct;

        List<Timeseries> all = loadTimeseries();
        System.out.printf("加载 %s %s 数据 %d 条，skipFirstBars=%d，tolerance=±%.4f%%，amplitudeThreshold=%.4f%%%n",
                SECURITY, FREQ, all.size(), skipFirstBars, tol, ampThreshold);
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

        List<PairingInfo> infos = new ArrayList<>();
        int validWeekends = 0;
        for (WeekendData wd : weekendMap.values()) {
            if (!wd.referenceValid || wd.bars.isEmpty() || wd.referencePrice == null) {
                continue;
            }
            validWeekends++;
            infos.add(computePairing(wd, tol, ampThreshold));
        }

        printStatistics(weekendMap.size(), validWeekends, infos, tol, ampThreshold);
        if (PRINT_ZERO_PAIR_DETAIL) {
            printZeroPairDiagnostics(infos, ampThreshold);
        }
        if (PRINT_DETAIL) {
            printDetail(infos);
        }
    }

    /**
     * 单个周末的配对计算。
     * candidates 保存"尚未被消耗"的K线；每次到过时找其中最大幅度那根，若 > 阈值则配成一组并消耗它。
     * 当前到过K线在配成判断之后才加入 candidates，因此不会与自己配对。
     * 同时记录宏观诊断字段：整周最大幅度、最后一根大幅K线下标/引用、最后到过K线下标/引用。
     */
    private static PairingInfo computePairing(WeekendData wd, double tolerancePct,
                                              double amplitudeThresholdPct) {
        BigDecimal ref = wd.referencePrice;
        BigDecimal tolFrac = BigDecimal.valueOf(tolerancePct)
                .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
        BigDecimal lower = ref.multiply(BigDecimal.ONE.subtract(tolFrac));
        BigDecimal upper = ref.multiply(BigDecimal.ONE.add(tolFrac));

        List<Timeseries> candidates = new ArrayList<>();
        List<PairRecord> pairs = new ArrayList<>();
        int pairCount = 0;
        int reachedCount = 0;

        // 宏观诊断
        double maxAmpOverall = 0.0D;
        int lastBigIdx = -1;
        Timeseries lastBigBar = null;
        int lastReachIdx = -1;
        Timeseries lastReachBar = null;

        List<Timeseries> bars = wd.bars;
        for (int i = 0; i < bars.size(); i++) {
            Timeseries bar = bars.get(i);
            if (bar.getLow() == null || bar.getHigh() == null) {
                candidates.add(bar);
                continue;
            }
            double amp = amplitudePct(bar, ref);
            if (amp > maxAmpOverall) {
                maxAmpOverall = amp;
            }
            if (amp > amplitudeThresholdPct) {
                lastBigIdx = i;
                lastBigBar = bar;
            }

            boolean reached = bar.getHigh().compareTo(lower) >= 0
                    && bar.getLow().compareTo(upper) <= 0;
            if (reached) {
                reachedCount++;
                lastReachIdx = i;
                lastReachBar = bar;
                if (!candidates.isEmpty()) {
                    int maxIdx = -1;
                    double maxAmp = Double.NEGATIVE_INFINITY;
                    for (int k = 0; k < candidates.size(); k++) {
                        double a = amplitudePct(candidates.get(k), ref);
                        if (a > maxAmp) {
                            maxAmp = a;
                            maxIdx = k;
                        }
                    }
                    if (maxIdx >= 0 && maxAmp > amplitudeThresholdPct) {
                        Timeseries ampBar = candidates.remove(maxIdx);
                        pairCount++;
                        if (PRINT_DETAIL) {
                            pairs.add(new PairRecord(ampBar, bar, maxAmp));
                        }
                    }
                }
            }
            candidates.add(bar);
        }
        return new PairingInfo(wd.friday, ref, pairCount, bars.size(),
                candidates.size(), pairs, reachedCount,
                maxAmpOverall, lastBigIdx, lastBigBar, lastReachIdx, lastReachBar);
    }

    /** 幅度 = max((high-ref)/ref*100, (ref-low)/ref*100)，即涨/跌中更大的那个 */
    private static double amplitudePct(Timeseries bar, BigDecimal ref) {
        if (bar.getHigh() == null || bar.getLow() == null) {
            return 0.0D;
        }
        BigDecimal up = bar.getHigh().subtract(ref)
                .divide(ref, 10, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));
        BigDecimal down = ref.subtract(bar.getLow())
                .divide(ref, 10, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));
        return Math.max(up.doubleValue(), down.doubleValue());
    }

    private static void printStatistics(int totalWeekends, int validWeekends,
                                        List<PairingInfo> infos, double tolerancePct,
                                        double amplitudeThresholdPct) {
        System.out.println("==================================================");
        System.out.println("周末：伦敦周五22:00 ~ 周日23:00（不含周日23:00）");
        System.out.println("参考价：伦敦周五22:00 收盘价（周五21:00那根K线的close）");
        System.out.printf("到过判定：有效K线价格区间与 [ref*(1%+.4f%%), ref*(1%+.4f%%)] 有交集%n",
                -tolerancePct, tolerancePct);
        System.out.printf("配对规则：到过K线 + 之前未被消耗K线中幅度最大且 > %.4f%% 的那根 = 一组%n",
                amplitudeThresholdPct);
        System.out.println("==================================================");
        System.out.printf("总周末数=%d, 有效周末=%d%n", totalWeekends, validWeekends);
        System.out.println("==================================================");
        System.out.println();

        if (infos.isEmpty()) {
            System.out.println("（无有效周末，跳过配对统计）");
            return;
        }

        int n = infos.size();
        int totalPairs = 0;
        int maxPairs = 0;
        int weekendsWithPairs = 0;
        NavigableMap<Integer, Integer> pairDist = new TreeMap<>();
        for (PairingInfo info : infos) {
            totalPairs += info.pairCount;
            if (info.pairCount > maxPairs) {
                maxPairs = info.pairCount;
            }
            if (info.pairCount > 0) {
                weekendsWithPairs++;
            }
            pairDist.merge(info.pairCount, 1, Integer::sum);
        }

        System.out.printf(Locale.US, "总组数=%d，平均组数/周末=%.2f%n",
                totalPairs, totalPairs * 1.0D / n);
        System.out.printf(Locale.US, "有配对的周末=%d (%.2f%%)，最多配对=%d 组%n",
                weekendsWithPairs, weekendsWithPairs * 100.0D / n, maxPairs);
        System.out.println();

        System.out.println("【每个周末配对数分布（按配对数从多到少）】");
        System.out.printf("%-12s %10s %10s %12s%n", "配对数", "周末数", "占比", "累计占比");
        System.out.println("------------------------------------------------------------------");
        int cumulative = 0;
        for (int p = maxPairs; p >= 0; p--) {
            int cnt = pairDist.getOrDefault(p, 0);
            if (cnt == 0 && !PRINT_EMPTY_PAIRS) {
                continue;
            }
            cumulative += cnt;
            System.out.printf(Locale.US, "%-12s %10d %9.2f%% %11.2f%%%n",
                    p + " 组", cnt, cnt * 100.0D / n, cumulative * 100.0D / n);
        }
        System.out.println("------------------------------------------------------------------");
        System.out.printf(Locale.US, "%-12s %10d %9.2f%% %11.2f%%%n",
                "总计", n, 100.00D, 100.00D);
        System.out.println("累计占比含义：配对数 ≥ 当前配对数 的周末占比");
        System.out.println("==================================================");
        System.out.println();
    }

    /** 无配对周末的诊断：按宏观两分类输出原因与逐周末明细 */
    private static void printZeroPairDiagnostics(List<PairingInfo> infos, double ampThreshold) {
        List<PairingInfo> zero = new ArrayList<>();
        for (PairingInfo info : infos) {
            if (info.pairCount == 0) {
                zero.add(info);
            }
        }
        if (zero.isEmpty()) {
            System.out.println("（所有有效周末均至少配对 1 组）");
            System.out.println("==================================================");
            return;
        }

        int noBigBar = 0;
        int hasBigButNoReachAfter = 0;
        int neverReach = 0;
        int reachNotAfterLastBig = 0;
        int anomaly = 0;
        for (PairingInfo info : zero) {
            if (info.maxAmpOverall <= ampThreshold) {
                noBigBar++;
            } else if (info.lastReachIdx <= info.lastBigIdx) {
                hasBigButNoReachAfter++;
                if (info.lastReachIdx < 0) {
                    neverReach++;
                } else {
                    reachNotAfterLastBig++;
                }
            } else {
                // 最后一根大幅K线之后有到过却没配对：理论上不应出现
                anomaly++;
            }
        }

        System.out.println("---------------- 无配对周末诊断（共 " + zero.size() + " 个） ----------------");
        System.out.println("宏观原因（pairCount==0 只有以下两种可能）：");
        System.out.printf(Locale.US,
                "  1) 整个周末没有任何 K 线幅度 > %.4f%%                              : %d%n",
                ampThreshold, noBigBar);
        System.out.printf(Locale.US,
                "  2) 有幅度 > %.4f%% 的 K 线，但最后一根大幅K线之后未再出现到过收盘价 : %d%n",
                ampThreshold, hasBigButNoReachAfter);
        System.out.printf(Locale.US,
                "       - 2-未到过      : 整个周末从未到过收盘价               : %d%n", neverReach);
        System.out.printf(Locale.US,
                "       - 2-到过后无大幅: 到过，但最后一次到过不晚于最后一根大幅K线 : %d%n",
                reachNotAfterLastBig);
        if (anomaly > 0) {
            System.out.printf(Locale.US,
                    "  ⚠ 异常（最后一根大幅K线之后有到过却未配对，理论不应出现）: %d%n", anomaly);
        }
        System.out.println();

        System.out.printf("%-12s %-10s %8s %10s %8s %-20s %-20s %-16s%n",
                "周五", "参考价", "有效K线", "最大幅度", "到过次数",
                "最后一根大幅K线ts", "最后到过K线ts", "分类");
        System.out.println("------------------------------------------------------------------------------------------------------------------------------");
        for (PairingInfo info : zero) {
            String category;
            if (info.maxAmpOverall <= ampThreshold) {
                category = "1-无大幅";
            } else if (info.lastReachIdx <= info.lastBigIdx) {
                category = (info.lastReachIdx < 0) ? "2-未到过" : "2-到过后无大幅";
            } else {
                category = "异常";
            }
            String bigTs = info.lastBigBar == null ? "-" : info.lastBigBar.getTradeTs().toString();
            String reachTs = info.lastReachBar == null ? "-" : info.lastReachBar.getTradeTs().toString();
            System.out.printf(Locale.US,
                    "%-12s %-10s %8d %9.4f%% %8d %-20s %-20s %-16s%n",
                    info.friday,
                    info.referencePrice.toPlainString(),
                    info.validBars,
                    info.maxAmpOverall,
                    info.reachedCount,
                    bigTs,
                    reachTs,
                    category);
        }
        System.out.println("==================================================");
        System.out.println();
    }

    private static void printDetail(List<PairingInfo> infos) {
        System.out.println("---------------- 明细（有效周末） ----------------");
        System.out.printf("%-12s %-11s %8s %8s %8s%n",
                "周五", "参考价", "有效K线", "配对数", "剩余候选");
        for (PairingInfo info : infos) {
            System.out.printf("%-12s %-11s %8d %8d %8d%n",
                    info.friday,
                    info.referencePrice.toPlainString(),
                    info.validBars,
                    info.pairCount,
                    info.remainingCandidates);
            for (PairRecord pr : info.pairs) {
                System.out.printf("    [组] 幅度K线ts=%-20s 幅度=%+7.4f%%  <-  到过K线ts=%-20s%n",
                        pr.amplitudeBar.getTradeTs(),
                        pr.amplitudePct,
                        pr.reachedBar.getTradeTs());
            }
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

    private static class PairRecord {
        final Timeseries amplitudeBar;
        final Timeseries reachedBar;
        final double amplitudePct;

        PairRecord(Timeseries amplitudeBar, Timeseries reachedBar, double amplitudePct) {
            this.amplitudeBar = amplitudeBar;
            this.reachedBar = reachedBar;
            this.amplitudePct = amplitudePct;
        }
    }

    private static class PairingInfo {
        final LocalDate friday;
        final BigDecimal referencePrice;
        final int pairCount;
        final int validBars;
        final int remainingCandidates;
        final List<PairRecord> pairs;

        final int reachedCount;
        /** 整个周末最大的单根幅度（相对参考价，涨/跌取大） */
        final double maxAmpOverall;
        /** 最后一根幅度 > 阈值的 K 线下标（-1 表示没有） */
        final int lastBigIdx;
        final Timeseries lastBigBar;
        /** 最后一根"到过"参考价的 K 线下标（-1 表示没到过） */
        final int lastReachIdx;
        final Timeseries lastReachBar;

        PairingInfo(LocalDate friday, BigDecimal referencePrice, int pairCount,
                    int validBars, int remainingCandidates, List<PairRecord> pairs,
                    int reachedCount, double maxAmpOverall,
                    int lastBigIdx, Timeseries lastBigBar,
                    int lastReachIdx, Timeseries lastReachBar) {
            this.friday = friday;
            this.referencePrice = referencePrice;
            this.pairCount = pairCount;
            this.validBars = validBars;
            this.remainingCandidates = remainingCandidates;
            this.pairs = pairs;
            this.reachedCount = reachedCount;
            this.maxAmpOverall = maxAmpOverall;
            this.lastBigIdx = lastBigIdx;
            this.lastBigBar = lastBigBar;
            this.lastReachIdx = lastReachIdx;
            this.lastReachBar = lastReachBar;
        }
    }
}