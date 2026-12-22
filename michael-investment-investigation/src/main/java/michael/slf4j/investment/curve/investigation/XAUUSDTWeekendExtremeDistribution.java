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
 * 统计 XAUUSDT 1H 数据中，每个周末"最大涨幅"和"最大跌幅"本身的幅度分布。
 *
 * 最大涨幅 = 周末最高价相对周五收盘价的百分比 (maxHigh - ref) / ref * 100，可能为负。 最大跌幅 =
 * 周五收盘价相对周末最低价的百分比 (ref - minLow) / ref * 100，可能为负。 - maxGainPct < 0
 * 表示整个周末没有涨过参考价（全程在参考价之下）。 - maxLossPct < 0 表示整个周末没有跌破参考价（全程在参考价之上）。
 *
 * 分布：按 0.1% 宽度分桶，从大到小倒序输出，附累计占比。 累计占比含义："最大涨幅（或最大跌幅）≥ 当前桶下界"的周末占比。
 *
 * 周末定义：伦敦时间 周五22:00 ~ 周日23:00（不含周日23:00） 参考价
 * ：伦敦周五22:00收盘价（伦敦周五21:00那根K线的close）， 由 java.time 自动处理伦敦夏令时/冬令时。
 *
 * 可配置： 1) 周末开始后跳过前 N 根 K 线（默认 1，即去掉伦敦周五22:00那根）。 2) 容差百分比（默认 0.05，即
 * ±0.05%），用于判断周末是否"到过"参考价。 3) REQUIRE_REACHED：是否只统计到过的周末（默认 true，与前面几类分析池一致）。
 * 命令行覆盖： java ... XAUUSDTWeekendExtremeDistribution 2 0.1 表示跳过前 2 根、容差 ±0.1%。
 */
public class XAUUSDTWeekendExtremeDistribution {

	private static final String url = "jdbc:mysql://localhost:3306/investment?useUnicode=true&characterEncoding=utf-8&serverTimezone=Asia/Shanghai";
	private static final String user = "springuser";
	private static final String password = "springuser";
	private static final String driverClass = "com.mysql.cj.jdbc.Driver";

	private static final String SECURITY = "XAUUSDT";
	private static final String FREQ = "1H";

	private static final String TS_SQL = "select variety,security,open,high,low,close,open_interest,trade_date,trade_ts "
			+ "from timeseries where freq=? and security=? order by trade_date,trade_ts";

	private static final ZoneId BJ = ZoneId.of("Asia/Shanghai");
	private static final ZoneId LONDON = ZoneId.of("Europe/London");

	private static final LocalTime WEEKEND_START = LocalTime.of(22, 0);
	private static final LocalTime WEEKEND_END = LocalTime.of(23, 0);

	private static final int DEFAULT_SKIP_FIRST_BARS = 1;
	private static final long MAX_REFERENCE_GAP_MINUTES = 60L;

	private static final double DEFAULT_TOLERANCE_PCT = 0.05D;

	/** 是否只统计"到过"的周末（true 与 XAUUSDTWeekendLastReachTime* 分析池一致） */
	private static final boolean REQUIRE_REACHED = true;

	/** 分桶宽度：0.1% */
	private static final double BUCKET_STEP_PCT = 0.1D;

	/** 不显示笔数为 0 的桶 */
	private static final boolean PRINT_EMPTY_BUCKETS = false;

	/** 是否打印每个周末的最大涨幅/跌幅明细 */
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
		System.out.printf("加载 %s %s 数据 %d 条，skipFirstBars=%d，tolerance=±%.4f%%，requireReached=%s%n", SECURITY, FREQ,
				all.size(), skipFirstBars, tol, REQUIRE_REACHED);
		if (all.isEmpty()) {
			return;
		}

		Map<LocalDate, WeekendData> weekendMap = new TreeMap<>();
		Timeseries lastBeforeWeekend = null;
		for (Timeseries ts : all) {
			if (ts.getTradeTs() == null || ts.getHigh() == null || ts.getLow() == null || ts.getClose() == null) {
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

		int validWeekends = 0;
		int reachedWeekends = 0;
		List<ExtremeInfo> infos = new ArrayList<>();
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
			ExtremeInfo info = computeExtremes(wd);
			if (info != null) {
				infos.add(info);
			}
		}

		printHeader(weekendMap.size(), validWeekends, reachedWeekends, tol, infos.size());
		if (infos.isEmpty()) {
			return;
		}

		printBucketDistribution("【周末最大涨幅分布（相对周五收盘价，按幅度倒序）】", infos, true);
		System.out.println();
		printBucketDistribution("【周末最大跌幅分布（相对周五收盘价，按幅度倒序）】", infos, false);
		System.out.println();
		printSummary(infos);

		if (PRINT_DETAIL) {
			printDetail(infos);
		}
	}

	/** 到过判定：有效K线价格区间与容差区间有交集 */
	private static boolean isReached(WeekendData wd, double tolerancePct) {
		BigDecimal ref = wd.referencePrice;
		BigDecimal tolFrac = BigDecimal.valueOf(tolerancePct).divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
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

	/** 计算周末最高价/最低价相对参考价的百分比幅度 */
	private static ExtremeInfo computeExtremes(WeekendData wd) {
		BigDecimal maxHigh = null;
		BigDecimal minLow = null;
		for (Timeseries ts : wd.bars) {
			if (ts.getHigh() != null && (maxHigh == null || ts.getHigh().compareTo(maxHigh) > 0)) {
				maxHigh = ts.getHigh();
			}
			if (ts.getLow() != null && (minLow == null || ts.getLow().compareTo(minLow) < 0)) {
				minLow = ts.getLow();
			}
		}
		if (maxHigh == null || minLow == null) {
			return null;
		}
		BigDecimal ref = wd.referencePrice;
		// (maxHigh - ref) / ref * 100，可能为负
		BigDecimal maxGainPct = maxHigh.subtract(ref).divide(ref, 10, RoundingMode.HALF_UP)
				.multiply(BigDecimal.valueOf(100));
		// (ref - minLow) / ref * 100，可能为负
		BigDecimal maxLossPct = ref.subtract(minLow).divide(ref, 10, RoundingMode.HALF_UP)
				.multiply(BigDecimal.valueOf(100));
		return new ExtremeInfo(wd.friday, ref, maxHigh, minLow, maxGainPct, maxLossPct);
	}

	private static void printHeader(int totalWeekends, int validWeekends, int reachedWeekends, double tolerancePct,
			int statsWeekends) {
		System.out.println("==================================================");
		System.out.println("周末：伦敦周五22:00 ~ 周日23:00（不含周日23:00）");
		System.out.println("参考价：伦敦周五22:00 收盘价（周五21:00那根K线的close）");
		System.out.printf("到过判定：有效K线价格区间与 [ref*(1%+.4f%%), ref*(1%+.4f%%)] 有交集%n", -tolerancePct, tolerancePct);
		System.out.println("最大涨幅 = (weekendMaxHigh - ref) / ref * 100");
		System.out.println("最大跌幅 = (ref - weekendMinLow) / ref * 100");
		System.out.println("只统计到过的周末 = " + REQUIRE_REACHED);
		System.out.println("==================================================");
		System.out.printf("总周末数=%d, 有效周末=%d, 到过=%d, 进入统计的周末=%d%n", totalWeekends, validWeekends, reachedWeekends,
				statsWeekends);
		System.out.println("==================================================");
		System.out.println();
	}

	private static void printBucketDistribution(String title, List<ExtremeInfo> infos, boolean isGain) {
		if (infos.isEmpty()) {
			return;
		}
		NavigableMap<Integer, Integer> buckets = new TreeMap<>();
		for (ExtremeInfo info : infos) {
			BigDecimal pct = isGain ? info.maxGainPct : info.maxLossPct;
// bucket = floor(pct / 0.1) = floor(pct * 10)
			int b = pct.multiply(BigDecimal.TEN).setScale(0, RoundingMode.FLOOR).intValue();
			buckets.merge(b, 1, Integer::sum);
		}
		int total = infos.size();
		int maxB = buckets.lastKey();
		int minB = buckets.firstKey();

		System.out.println(title);
		System.out.printf("%-26s %8s %10s %12s%n", "区间（相对参考价）", "笔数", "占比", "累计占比");
		System.out.println("------------------------------------------------------------------");
		int cumulative = 0;
// 正序遍历：小桶 -> 大桶
		for (int b = minB; b <= maxB; b++) {
			int cnt = buckets.getOrDefault(b, 0);
			if (cnt == 0 && !PRINT_EMPTY_BUCKETS) {
				continue;
			}
			cumulative += cnt;
			double from = b * BUCKET_STEP_PCT;
			double to = (b + 1) * BUCKET_STEP_PCT;
			System.out.printf(Locale.US, "[%+6.1f%%, %+6.1f%%) %8d %9.2f%% %11.2f%%%n", from, to, cnt,
					cnt * 100.0D / total, cumulative * 100.0D / total);
		}
		System.out.println("------------------------------------------------------------------");
		System.out.printf(Locale.US, "%-26s %8d %9.2f%% %11.2f%%%n", "总计", total, 100.00D, 100.00D);
		System.out.println("累计占比含义：幅度 ≤ 当前桶上界的周末占比");
		System.out.println("==================================================");
	}

	private static void printSummary(List<ExtremeInfo> infos) {
		int n = infos.size();
		double sumGain = 0;
		double sumLoss = 0;
		BigDecimal maxGain = null;
		BigDecimal maxLoss = null;
		BigDecimal minGain = null;
		BigDecimal minLoss = null;
		int gainPositive = 0;
		int lossPositive = 0;
		for (ExtremeInfo info : infos) {
			sumGain += info.maxGainPct.doubleValue();
			sumLoss += info.maxLossPct.doubleValue();
			if (maxGain == null || info.maxGainPct.compareTo(maxGain) > 0)
				maxGain = info.maxGainPct;
			if (maxLoss == null || info.maxLossPct.compareTo(maxLoss) > 0)
				maxLoss = info.maxLossPct;
			if (minGain == null || info.maxGainPct.compareTo(minGain) < 0)
				minGain = info.maxGainPct;
			if (minLoss == null || info.maxLossPct.compareTo(minLoss) < 0)
				minLoss = info.maxLossPct;
			if (info.maxGainPct.signum() > 0)
				gainPositive++;
			if (info.maxLossPct.signum() > 0)
				lossPositive++;
		}
		System.out.println("【幅度小结】");
		System.out.printf(Locale.US, "样本数=%d%n", n);
		System.out.printf(Locale.US, "平均最大涨幅=%.4f%%, 平均最大跌幅=%.4f%%%n", sumGain / n, sumLoss / n);
		System.out.printf(Locale.US, "单周末最大涨幅=%.4f%% (最小 %.4f%%)%n", maxGain.doubleValue(), minGain.doubleValue());
		System.out.printf(Locale.US, "单周末最大跌幅=%.4f%% (最小 %.4f%%)%n", maxLoss.doubleValue(), minLoss.doubleValue());
		System.out.printf(Locale.US, "周末曾涨过参考价（maxGain%%>0）: %d (%.2f%%)%n", gainPositive, gainPositive * 100.0D / n);
		System.out.printf(Locale.US, "周末曾跌破参考价（maxLoss%%>0）: %d (%.2f%%)%n", lossPositive, lossPositive * 100.0D / n);
		System.out.println("==================================================");
	}

	private static void printDetail(List<ExtremeInfo> infos) {
		System.out.println("---------------- 明细（进入统计的周末） ----------------");
		System.out.printf("%-12s %-11s %-11s %-11s %10s %10s%n", "周五", "参考价", "周末最高", "周末最低", "最大涨幅%", "最大跌幅%");
		for (ExtremeInfo info : infos) {
			System.out.printf(Locale.US, "%-12s %-11s %-11s %-11s %+9.4f %+9.4f%n", info.friday,
					info.referencePrice.toPlainString(), info.maxHigh.toPlainString(), info.minLow.toPlainString(),
					info.maxGainPct.doubleValue(), info.maxLossPct.doubleValue());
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

			try (Connection conn = ds.getConnection(); PreparedStatement ps = conn.prepareStatement(TS_SQL)) {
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
		final BigDecimal minLow;
		final BigDecimal maxGainPct;
		final BigDecimal maxLossPct;

		ExtremeInfo(LocalDate friday, BigDecimal referencePrice, BigDecimal maxHigh, BigDecimal minLow,
				BigDecimal maxGainPct, BigDecimal maxLossPct) {
			this.friday = friday;
			this.referencePrice = referencePrice;
			this.maxHigh = maxHigh;
			this.minLow = minLow;
			this.maxGainPct = maxGainPct;
			this.maxLossPct = maxLossPct;
		}
	}
}