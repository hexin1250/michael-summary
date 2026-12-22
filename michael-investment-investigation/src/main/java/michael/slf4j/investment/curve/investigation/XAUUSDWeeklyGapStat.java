package michael.slf4j.investment.curve.investigation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import org.apache.commons.dbcp2.BasicDataSource;

import michael.slf4j.investment.model.Timeseries;

/**
 * 统计 XAUUSD 周线相邻两根 K 线的跳空幅度分布
 *
 * offset = (N+1).open - (N).close
 * ratio  = offset / (N).close
 * 对 |ratio| 每 0.1% 一个区间进行计数
 */
public class XAUUSDWeeklyGapStat {

    private static final String url = "jdbc:mysql://localhost:3306/investment?useUnicode=true&characterEncoding=utf-8&serverTimezone=Asia/Shanghai";
    private static final String user = "springuser";
    private static final String password = "springuser";
    private static final String driverClass = "com.mysql.cj.jdbc.Driver";

    private static final String SECURITY = "XAUUSD";
    private static final String FREQ = "w";

    /** 每个统计区间的宽度：0.1% = 0.001 */
    private static final double BUCKET_STEP = 0.001D;

    /** 是否打印每个样本的明细 */
    private static final boolean PRINT_DETAIL = false;

    private static final String TS_SQL =
            "select variety,security,open,high,low,close,open_interest,trade_date,trade_ts " +
            "from timeseries where freq=? and security=? order by trade_date desc";

    public static void main(String[] args) throws SQLException {

        NavigableMap<String, Timeseries> tsMap = loadTimeseries();
        if (tsMap.size() < 2) {
            System.out.printf("security=%s freq=%s 数据不足（%d 条），无法计算跳空%n",
                    SECURITY, FREQ, tsMap.size());
            return;
        }

        /** bucketIndex -> 该区间内的所有跳空记录 */
        NavigableMap<Integer, List<GapRecord>> buckets = new TreeMap<>();
        Timeseries prev = null;
        int total = 0;
        for (Timeseries curr : tsMap.values()) {
            if (prev != null) {
                GapRecord rec = buildGapRecord(prev, curr);
                if (rec != null) {
                    buckets.computeIfAbsent(rec.getBucket(), k -> new ArrayList<>()).add(rec);
                    total++;
                }
            }
            prev = curr;
        }

        printStatistics(buckets, total, tsMap);
    }

    private static NavigableMap<String, Timeseries> loadTimeseries() throws SQLException {
        NavigableMap<String, Timeseries> result = new TreeMap<>();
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
                        model.setTradeTs(rs.getTimestamp("trade_ts"));

                        result.put(model.getTradeDate(), model);
                    }
                }
            }
        }
        return result;
    }

    /**
     * offset = curr.open - prev.close
     * ratio  = offset / prev.close
     */
    private static GapRecord buildGapRecord(Timeseries prev, Timeseries curr) {
        if (prev.getClose() == null || curr.getOpen() == null) {
            return null;
        }
        BigDecimal prevClose = prev.getClose();
        if (prevClose.signum() == 0) {
            return null;
        }
        BigDecimal offset = curr.getOpen().subtract(prevClose);
        // 保留 10 位小数，足够区分 0.1% 级别的区间
        BigDecimal ratio = offset.divide(prevClose, 10, RoundingMode.HALF_UP);
        double absRatio = ratio.abs().doubleValue();
        // 加一个极小量，避免 0.001 被浮点误差算成 0.0009999...
        int bucket = (int) Math.floor(absRatio / BUCKET_STEP + 1e-12D);
        return new GapRecord(prev.getTradeDate(), curr.getTradeDate(), offset, ratio, bucket);
    }

    private static void printStatistics(NavigableMap<Integer, List<GapRecord>> buckets,
                                        int total,
                                        NavigableMap<String, Timeseries> tsMap) {
        System.out.printf("security=%s, freq=%s, K线总数=%d, 有效跳空样本=%d%n",
                SECURITY, FREQ, tsMap.size(), total);
        if (total == 0) {
            return;
        }

        System.out.println("------------------------------------------------------------------");
        System.out.printf("%-20s %10s %10s %12s%n", "区间", "笔数", "占比", "累计占比");
        System.out.println("------------------------------------------------------------------");

        int firstBucket = buckets.firstKey();
        int lastBucket = buckets.lastKey();
        int cumulative = 0;
        for (int b = firstBucket; b <= lastBucket; b++) {
            List<GapRecord> list = buckets.get(b);
            int cnt = list == null ? 0 : list.size();
            cumulative += cnt;
            double from = b * 0.1D;
            double to = (b + 1) * 0.1D;
            System.out.printf(Locale.US, "[%6.1f%%, %6.1f%%) %10d %9.2f%% %11.2f%%%n",
                    from, to, cnt,
                    cnt * 100.0D / total,
                    cumulative * 100.0D / total);
        }
        System.out.println("------------------------------------------------------------------");

        GapRecord maxRec = null;
        for (List<GapRecord> list : buckets.values()) {
            for (GapRecord rec : list) {
                if (maxRec == null
                        || rec.getRatio().abs().compareTo(maxRec.getRatio().abs()) > 0) {
                    maxRec = rec;
                }
            }
        }
        if (maxRec != null) {
            System.out.printf(Locale.US,
                    "最大跳空: %s -> %s, offset=%s, ratio=%.4f%%%n",
                    maxRec.getPrevTradeDate(), maxRec.getCurrTradeDate(),
                    maxRec.getOffset().toPlainString(),
                    maxRec.getRatio().abs().doubleValue() * 100.0D);
        }

        if (PRINT_DETAIL) {
            System.out.println("------------ detail ------------");
            for (Map.Entry<Integer, List<GapRecord>> entry : buckets.entrySet()) {
                for (GapRecord rec : entry.getValue()) {
                    System.out.printf(Locale.US, "%s -> %s, offset=%s, ratio=%.4f%%, bucket=%d%n",
                            rec.getPrevTradeDate(), rec.getCurrTradeDate(),
                            rec.getOffset().toPlainString(),
                            rec.getRatio().doubleValue() * 100.0D,
                            rec.getBucket());
                }
            }
        }
    }

    private static class GapRecord {
        private final String prevTradeDate;
        private final String currTradeDate;
        private final BigDecimal offset;
        /** 有符号：正数表示高开，负数表示低开 */
        private final BigDecimal ratio;
        /** 落在第几个 0.1% 区间 */
        private final int bucket;

        public GapRecord(String prevTradeDate, String currTradeDate,
                         BigDecimal offset, BigDecimal ratio, int bucket) {
            this.prevTradeDate = prevTradeDate;
            this.currTradeDate = currTradeDate;
            this.offset = offset;
            this.ratio = ratio;
            this.bucket = bucket;
        }

        public String getPrevTradeDate() { return prevTradeDate; }
        public String getCurrTradeDate() { return currTradeDate; }
        public BigDecimal getOffset()   { return offset; }
        public BigDecimal getRatio()    { return ratio; }
        public int getBucket()          { return bucket; }
    }
}