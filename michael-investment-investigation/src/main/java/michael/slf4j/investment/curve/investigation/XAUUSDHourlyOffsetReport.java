package michael.slf4j.investment.curve.investigation;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.*;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

public class XAUUSDHourlyOffsetReport {

    private static final String URL  = "jdbc:mysql://localhost:3306/investment?useUnicode=true&characterEncoding=utf-8&serverTimezone=Asia/Shanghai";
    private static final String USER = "springuser";
    private static final String PWD  = "springuser";

    private static final String TS_SQL =
            "select variety,security,open,high,low,close,open_interest,trade_date,trade_ts " +
            "from timeseries where freq='1H' and security='XAUUSD' " +
            "order by trade_date desc,trade_ts asc";

    private static final ZoneId LONDON = ZoneId.of("Europe/London");

    private static final int BARS_PER_DAY_EXPECT = 23;
    private static final int START_IDX = 2;   // i 从第 2 条开始
    private static final int MIN_GAP   = 3;   // j >= i + 3

    private static final int SCALE = 6;
    private static final String OUT_DIR = "src/data/xauusd";

    public static void main(String[] args) throws Exception {
        Class.forName("com.mysql.cj.jdbc.Driver");

        TreeMap<String, List<Bar>> byDate = new TreeMap<>(Comparator.reverseOrder());

        try (Connection conn = DriverManager.getConnection(URL, USER, PWD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(TS_SQL)) {
            while (rs.next()) {
                String tradeDate = rs.getString("trade_date");
                Bar b = new Bar();
                b.open    = rs.getBigDecimal("open");
                b.close   = rs.getBigDecimal("close");
                b.tradeTs = rs.getTimestamp("trade_ts");
                byDate.computeIfAbsent(tradeDate, k -> new ArrayList<>()).add(b);
            }
        }

        // ===== 1. 条数筛选 =====
        List<String> skippedByCount = new ArrayList<>();
        Map<String, List<Bar>> candidates = new LinkedHashMap<>();
        Map<String, int[]> hourSeqByDate = new LinkedHashMap<>();

        for (Map.Entry<String, List<Bar>> e : byDate.entrySet()) {
            String tradeDate = e.getKey();
            List<Bar> bars   = e.getValue();
            int n = bars.size();
            if (n != BARS_PER_DAY_EXPECT && n != BARS_PER_DAY_EXPECT - 1) {
                skippedByCount.add(tradeDate + " = " + n + " 条");
                continue;
            }
            int[] hours = new int[n];
            for (int k = 0; k < n; k++) {
                Instant inst = Instant.ofEpochMilli(bars.get(k).tradeTs.getTime());
                hours[k] = inst.atZone(LONDON).getHour();
            }
            candidates.put(tradeDate, bars);
            hourSeqByDate.put(tradeDate, hours);
        }

        // ===== 2. hour 序列一致性检查 =====
        int[] refHours = null;
        List<String> skippedByHour = new ArrayList<>();
        if (!hourSeqByDate.isEmpty()) {
            refHours = hourSeqByDate.values().iterator().next();
            for (Map.Entry<String, int[]> e : hourSeqByDate.entrySet()) {
                if (!Arrays.equals(e.getValue(), refHours)) {
                    skippedByHour.add(e.getKey() + " hour=" + Arrays.toString(e.getValue()));
                }
            }
        }

        // ===== 3. 按 i 分组构建 Row =====
        TreeMap<Integer, List<Row>> rowsByI = new TreeMap<>();
        for (int i = START_IDX; i <= BARS_PER_DAY_EXPECT - MIN_GAP; i++) {
            rowsByI.put(i, new ArrayList<>());
        }

        for (Map.Entry<String, List<Bar>> e : candidates.entrySet()) {
            int[] hours = hourSeqByDate.get(e.getKey());
            if (!Arrays.equals(hours, refHours)) continue;

            String tradeDate = e.getKey();
            List<Bar> bars   = e.getValue();
            int n = bars.size();

            for (int i = START_IDX; i <= n - MIN_GAP; i++) {
                Row r = new Row();
                r.tradeDate = tradeDate;

                BigDecimal open1  = bars.get(0).open;        // 第 1 条 open（仅第 1 列用）
                BigDecimal closeI = bars.get(i - 1).close;   // 第 i 条 close

                // 第 1 列: (close_i - open_1) / open_1
                r.offsets.add(calcOffset(closeI, open1));

                // 第 2 列起: (close_j - close_i) / close_i, j = i+3..n
                for (int j = i + MIN_GAP; j <= n; j++) {
                    r.offsets.add(calcOffset(bars.get(j - 1).close, closeI));
                }

                rowsByI.get(i).add(r);
            }
        }

        // ===== 4. 打印汇总 =====
        System.out.println("==== 每日 bar 数分布 ====");
        System.out.printf("总交易日: %d%n", byDate.size());
        System.out.printf("  == %d 条（参与）: %d%n", BARS_PER_DAY_EXPECT, candidates.size());
        System.out.printf("  != %d 条（跳过）: %d%n", BARS_PER_DAY_EXPECT, skippedByCount.size());
        if (!skippedByCount.isEmpty()) {
            System.out.println();
            System.out.println("==== 条数不等于 " + BARS_PER_DAY_EXPECT + " 的交易日 ====");
            for (String s : skippedByCount) System.out.println("  " + s);
        }

        System.out.println();
        System.out.println("==== hour 序列一致性 ====");
        if (refHours != null) {
            System.out.println("参考 hour 序列: " + Arrays.toString(refHours));
            System.out.println("不一致的交易日: " + skippedByHour.size());
            for (String s : skippedByHour) System.out.println("  " + s);
        }

        // ===== 5. 逐个 CSV 输出 =====
        System.out.println();
        System.out.printf("==== 输出 %d 个 CSV ====%n", rowsByI.size());

        if (OUT_DIR != null && refHours != null) {
            File dir = new File(OUT_DIR);
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IllegalStateException("无法创建目录: " + dir.getAbsolutePath());
            }

            for (Map.Entry<Integer, List<Row>> e : rowsByI.entrySet()) {
                int i = e.getKey();
                List<Row> rows = e.getValue();
                int hourI = refHours[i - 1];

                List<String> colNames = generateColumnNames(refHours, i);
                String fileName = String.format("xauusd_offset_i%02d_h%02d.csv", i, hourI);
                File outFile = new File(dir, fileName);

                String csv = renderCsv(rows, colNames);
                try (BufferedWriter bw = new BufferedWriter(new FileWriter(outFile))) {
                    bw.write(csv);
                }

                System.out.printf("  [i=%02d, hour=%02d] %-32s rows=%-5d cols=%d%n",
                        i, hourI, fileName, rows.size(), colNames.size());
            }
        }

        System.out.println();
        System.out.println("[done] 输出目录: " + (OUT_DIR == null ? "(n/a)" : new File(OUT_DIR).getAbsolutePath()));
    }

    /** 列名：第1列 "hour_1 vs hour_i"，其余列 "hour_i vs hour_j" */
    private static List<String> generateColumnNames(int[] refHours, int i) {
        List<String> cols = new ArrayList<>();
        int n = refHours.length;
        cols.add(refHours[0] + " vs " + refHours[i - 1]);
        for (int j = i + MIN_GAP; j <= n; j++) {
            cols.add(refHours[i - 1] + " vs " + refHours[j - 1]);
        }
        return cols;
    }

    private static BigDecimal calcOffset(BigDecimal priceX, BigDecimal base) {
        if (base == null || base.signum() == 0) return null;
        return priceX.subtract(base).divide(base, SCALE, RoundingMode.HALF_UP);
    }

    private static String renderCsv(List<Row> rows, List<String> colNames) {
        StringBuilder sb = new StringBuilder();
        sb.append("TradeDate");
        for (String c : colNames) sb.append(',').append(c);
        sb.append('\n');
        for (Row r : rows) {
            sb.append(r.tradeDate);
            for (int k = 0; k < colNames.size(); k++) {
                sb.append(',');
                BigDecimal off = (k < r.offsets.size()) ? r.offsets.get(k) : null;
                if (off != null) sb.append(off.toPlainString());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    static class Bar {
        BigDecimal open;
        BigDecimal close;
        Timestamp  tradeTs;
    }

    static class Row {
        String tradeDate;
        List<BigDecimal> offsets = new ArrayList<>();
    }
}