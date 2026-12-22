package michael.slf4j.investment.curve.investigation;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

import michael.slf4j.investment.util.IndicatorUtils;

public class BollBreakoutAnalyzer {

    private static final String url = "jdbc:mysql://localhost:3306/investment?useUnicode=true&characterEncoding=utf-8&serverTimezone=Asia/Shanghai";
    private static final String user = "springuser";
    private static final String password = "springuser";
    private static final String driverClass = "com.mysql.cj.jdbc.Driver";

    private static final String TS_SQL =
            "select close,high,low,trade_ts from timeseries where freq='1H' and security='XAUUSD' order by trade_ts";

    /** 输出 CSV 路径（相对项目根目录） */
    private static final String OUTPUT_CSV = "src/data/xauusd/boll.csv";

    /** BOLL 周期 */
    private static final int BOLL_PERIOD = 26;
    /** BOLL 倍数 */
    private static final int BOLL_MULTIPLIER = 2;
    /** 触发后向前观察的条数（5 小时） */
    private static final int FORWARD_BARS = 5;

    /** 强制小数点使用 '.'，避免某些 Locale 下输出逗号 */
    private static final DecimalFormat DECIMAL_FORMAT =
            new DecimalFormat("0.######", new DecimalFormatSymbols(Locale.ROOT));

    private static final String CSV_HEADER =
            "time,type,deviation,L1,H1,L2,H2,L3,H3,L4,H4,L5,H5";

    public static void main(String[] args) throws Exception {
        Class.forName(driverClass);

        List<Double> closes = new ArrayList<>();
        List<Double> highs = new ArrayList<>();
        List<Double> lows = new ArrayList<>();
        List<String> timestamps = new ArrayList<>();

        SimpleDateFormat timeFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        timeFormat.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));

        try (Connection conn = DriverManager.getConnection(url, user, password);
             PreparedStatement ps = conn.prepareStatement(TS_SQL);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                closes.add(rs.getDouble("close"));
                highs.add(rs.getDouble("high"));
                lows.add(rs.getDouble("low"));
                timestamps.add(timeFormat.format(rs.getTimestamp("trade_ts")));
            }
        }

        List<String> lines = analyze(highs, lows, closes, timestamps);
        writeCsv(Paths.get(OUTPUT_CSV), lines);
        System.out.println("已生成 " + lines.size() + " 条记录 -> " + OUTPUT_CSV);
    }

    /**
     * 生成 BOLL 影线刺破但收盘回归的统计
     *
     * 触发规则：
     *   upper: high > Boll Upper && close < Boll Upper
     *   lower: low  < Boll Lower && close > Boll Lower
     *
     * @param highs      最高价列表（按时间升序）
     * @param lows       最低价列表
     * @param closes     收盘价列表
     * @param timestamps 与上面列表一一对应的时间字符串
     * @return 每行格式：时间,type,偏离度,L1,H1,...,L5,H5
     */
    public static List<String> analyze(List<Double> highs, List<Double> lows, List<Double> closes,
                                       List<String> timestamps) {
        List<String> results = new ArrayList<>();
        if (closes == null || closes.size() < BOLL_PERIOD + FORWARD_BARS) {
            return results;
        }
        int size = closes.size();
        if (highs == null || lows == null || timestamps == null
                || highs.size() != size || lows.size() != size || timestamps.size() != size) {
            throw new IllegalArgumentException("highs/lows/closes/timestamps 长度必须一致");
        }

        // BOLL 仍基于全量 close 计算，保证连续性
        Map<String, List<Double>> boll = IndicatorUtils.calculateBOLL(closes, BOLL_PERIOD, BOLL_MULTIPLIER);
        List<Double> lower = boll.get("BOLL LOWER");
        List<Double> upper = boll.get("BOLL UPPER");

        // BOLL 索引 j 对应 closes 索引 i = (BOLL_PERIOD - 1) + j
        int offset = BOLL_PERIOD - 1;
        // 需要 i + FORWARD_BARS < size，即 j < lower.size() - FORWARD_BARS
        int maxJ = lower.size() - FORWARD_BARS;

        for (int j = 0; j < maxJ; j++) {
            int i = offset + j;
            double close = closes.get(i);
            double high = highs.get(i);
            double low = lows.get(i);
            double lowerVal = lower.get(j);
            double upperVal = upper.get(j);

            String type;
            double base;
            double factor = 0.0025D;
            if (high > upperVal && close <= upperVal * (1 + factor) && close >= upperVal * (1 - factor) && (high - close) / close > 0.005) {
                // 上影线刺破上轨，收盘回到上轨内
                type = "upper";
                base = upperVal;
            } else if (low < lowerVal && close >= lowerVal * (1 - factor) && close <= lowerVal * (1 + factor) && (close - low) / low > 0.005) {
                // 下影线刺破下轨，收盘回到下轨内
                type = "lower";
                base = lowerVal;
            } else {
                // 不满足条件，跳过该 K 线（BOLL 已整体计算，不影响其他行）
                continue;
            }

            // 第三列：(close - BOLL Lower|Upper) / BOLL Lower|Upper
            double deviation = (close - base) / base;

            StringBuilder sb = new StringBuilder();
            sb.append(timestamps.get(i))
              .append(',').append(type)
              .append(',').append(DECIMAL_FORMAT.format(deviation));

            // 后续 5 条：依次输出 low、high 相对于当前 close 的涨跌幅
            for (int k = 1; k <= FORWARD_BARS; k++) {
                double futureClose = closes.get(i + k);
                double futureHigh = highs.get(i + k);
                double futureLow = lows.get(i + k);
                double lowChange = (futureLow - close) / close;
                double highChange = (futureHigh - close) / close;
                sb.append(',').append(DECIMAL_FORMAT.format(lowChange));
                sb.append(',').append(DECIMAL_FORMAT.format(highChange));
            }
            results.add(sb.toString());
        }
        return results;
    }

    /**
     * 将统计结果写入 CSV 文件（UTF-8，带表头，自动创建父目录）
     */
    public static void writeCsv(Path path, List<String> lines) throws Exception {
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (BufferedWriter writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            writer.write(CSV_HEADER);
            writer.newLine();
            for (String line : lines) {
                writer.write(line);
                writer.newLine();
            }
        }
    }
}