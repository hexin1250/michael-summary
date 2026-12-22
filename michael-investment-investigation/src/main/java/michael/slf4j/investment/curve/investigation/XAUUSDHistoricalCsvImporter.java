package michael.slf4j.investment.curve.investigation;

import java.io.BufferedReader;
import java.io.FileReader;
import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;

public class XAUUSDHistoricalCsvImporter {

    private static final String URL  =
            "jdbc:mysql://localhost:3306/investment?useUnicode=true&characterEncoding=utf-8&serverTimezone=Asia/Shanghai";
    private static final String USER = "springuser";
    private static final String PWD  = "springuser";

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final ZoneId LONDON  = ZoneId.of("Europe/London");
    private static final int    CUTOFF_HOUR = 23;

    private static final String SECURITY     = "XAUUSD";
    private static final String VARIETY      = "XAUUSD";
    private static final String SECURITY_NM  = "XAUUSD";
    private static final String FREQ         = "1H";
    private static final String CSV_PATH     = "src/data/Table.csv";

    private static final String STAGING_TABLE = "stg_xauusd_1h";

    public static void main(String[] args) throws Exception {
        String phase = args.length > 0 ? args[0].toLowerCase() : "import";
        switch (phase) {
            case "stage":  stage();             break;
            case "import": importFromStaging(); break;
            default:
                throw new IllegalArgumentException(
                        "usage: XAUUSDHistoricalCsvImporter [stage|import]");
        }
    }

    // ============================================================
    // 第一次执行：解析 CSV → 推导时间 → 过滤休市 → 写入持久化中间表
    // ============================================================
    private static void stage() throws Exception {
        Map<String, List<Bar>> groups = parseCsv(CSV_PATH);
        int totalCsvRows = groups.values().stream().mapToInt(List::size).sum();

        List<Record> valid = new ArrayList<>();
        int skipSaturday = 0, skipSunday = 0, skipHour22 = 0;
        int headAlignedGroups = 0;

        for (Map.Entry<String, List<Bar>> e : groups.entrySet()) {
            String csvDate = e.getKey();
            List<Bar> bars  = e.getValue();
            int n = bars.size();
            LocalDateTime dayStart = LocalDate.parse(csvDate).atStartOfDay();

            // 先按尾部对齐：最后一条 = 22:00（即 23:00 推导 - 1h）
            // 若全部落在休市区间，则改用头部对齐：第一条 = 00:00
            boolean allHoliday = true;
            for (int i = 0; i < n; i++) {
                LocalDateTime ts = dayStart.plusHours(23).minusHours(n - i);
                ZonedDateTime london = ts.atZone(BEIJING).withZoneSameInstant(LONDON);
                if (!isHoliday(london)) { allHoliday = false; break; }
            }
            boolean useHeadAlign = allHoliday;
            if (useHeadAlign) headAlignedGroups++;

            for (int i = 0; i < n; i++) {
                LocalDateTime tradeTimeLocal = useHeadAlign
                        ? dayStart.plusHours(i)                       // 00:00, 01:00, ..., (n-1):00
                        : dayStart.plusHours(23).minusHours(n - i);   // 尾部对齐

                ZonedDateTime beijing = tradeTimeLocal.atZone(BEIJING);
                ZonedDateTime london  = beijing.withZoneSameInstant(LONDON);

                if (isHoliday(london)) {
                    DayOfWeek dow = london.getDayOfWeek();
                    if (dow == DayOfWeek.SATURDAY)          skipSaturday++;
                    else if (dow == DayOfWeek.SUNDAY)       skipSunday++;
                    else if (london.getHour() == 22)        skipHour22++;
                    continue;
                }

                int hour = london.getHour();
                LocalDate tradeDateCalc = hour >= CUTOFF_HOUR
                        ? london.toLocalDate().plusDays(1)
                        : london.toLocalDate();

                Record r = new Record();
                r.tradeDate = tradeDateCalc.toString();   // 写推导值，不用 csvDate
                r.tradeTs   = tradeTimeLocal;
                r.bar       = bars.get(i);
                valid.add(r);
            }
        }

        System.out.printf("[stage] CSV rows=%d, valid=%d, headAlignedGroups=%d, " +
                        "skip: saturday=%d, sunday=%d, hour22=%d%n",
                totalCsvRows, valid.size(), headAlignedGroups,
                skipSaturday, skipSunday, skipHour22);

        try (Connection conn = DriverManager.getConnection(URL, USER, PWD)) {
            conn.setAutoCommit(false);
            try (Statement st = conn.createStatement()) {
                st.execute("SET time_zone = '+08:00'");
                st.execute("DROP TABLE IF EXISTS " + STAGING_TABLE);
                st.execute(
                        "CREATE TABLE " + STAGING_TABLE + " (" +
                        "  variety        varchar(10)    NOT NULL," +
                        "  security       varchar(20)    NOT NULL," +
                        "  security_name  varchar(20)    NOT NULL," +
                        "  open           decimal(10,4)  NOT NULL," +
                        "  high           decimal(10,4)  NOT NULL," +
                        "  low            decimal(10,4)  NOT NULL," +
                        "  close          decimal(10,4)  NOT NULL," +
                        "  volume         decimal(38,10) NOT NULL," +
                        "  open_interest  decimal(38,10) NOT NULL," +
                        "  freq           varchar(10)    NOT NULL," +
                        "  trade_date     varchar(10)    NOT NULL," +
                        "  trade_ts       timestamp      NOT NULL," +
                        "  PRIMARY KEY (security, freq, trade_ts)" +
                        ") ENGINE=InnoDB DEFAULT CHARSET=utf8"
                );
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT IGNORE INTO " + STAGING_TABLE +
                    " (variety,security,security_name,open,high,low,close,volume,open_interest,freq,trade_date,trade_ts)" +
                    " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
                for (Record r : valid) {
                    ps.setString(1, VARIETY);
                    ps.setString(2, SECURITY);
                    ps.setString(3, SECURITY_NM);
                    ps.setBigDecimal(4, r.bar.open);
                    ps.setBigDecimal(5, r.bar.high);
                    ps.setBigDecimal(6, r.bar.low);
                    ps.setBigDecimal(7, r.bar.close);
                    ps.setBigDecimal(8, BigDecimal.ONE);
                    ps.setBigDecimal(9, BigDecimal.ONE);
                    ps.setString(10, FREQ);
                    ps.setString(11, r.tradeDate);
                    ps.setTimestamp(12, Timestamp.from(r.tradeTs.atZone(BEIJING).toInstant()));
                    ps.addBatch();
                }
                ps.executeBatch();
            }

            int stgCount;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + STAGING_TABLE)) {
                rs.next();
                stgCount = rs.getInt(1);
            }

            conn.commit();
            System.out.printf("[stage] staging rows=%d, csvInternalDuplicate=%d%n",
                    stgCount, valid.size() - stgCount);

            // 打印每日条数概览，便于快速定位异常
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT trade_date, COUNT(*) c FROM " + STAGING_TABLE +
                         " GROUP BY trade_date ORDER BY trade_date")) {
                Map<Integer, Integer> dist = new TreeMap<>();
                int days = 0;
                while (rs.next()) {
                    dist.merge(rs.getInt(2), 1, Integer::sum);
                    days++;
                }
                System.out.println("[stage] trade days=" + days + ", bars-per-day distribution=" + dist);
            }
        }
    }

    // ============================================================
    // 第二次执行：中间表 → timeseries（跳过已存在）→ DROP 中间表
    // ============================================================
    private static void importFromStaging() throws Exception {
        try (Connection conn = DriverManager.getConnection(URL, USER, PWD)) {
            conn.setAutoCommit(false);
            try (Statement st = conn.createStatement()) {
                st.execute("SET time_zone = '+08:00'");
            }

            int stgCount;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + STAGING_TABLE)) {
                rs.next();
                stgCount = rs.getInt(1);
            }
            System.out.printf("[import] staging rows=%d%n", stgCount);

            int inserted;
            try (Statement st = conn.createStatement()) {
                inserted = st.executeUpdate(
                        "INSERT INTO timeseries" +
                        " (variety,security,security_name,open,high,low,close,volume,open_interest,freq,trade_date,trade_ts)" +
                        " SELECT s.variety, s.security, s.security_name, s.open, s.high, s.low, s.close," +
                        "        s.volume, s.open_interest, s.freq, s.trade_date, s.trade_ts" +
                        " FROM " + STAGING_TABLE + " s" +
                        " WHERE NOT EXISTS (" +
                        "   SELECT 1 FROM timeseries t" +
                        "   WHERE t.security = s.security AND t.freq = s.freq AND t.trade_ts = s.trade_ts" +
                        " )"
                );
            }
            conn.commit();

            System.out.printf("[import] inserted=%d, skippedExisting=%d%n",
                    inserted, stgCount - inserted);

            try (Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS " + STAGING_TABLE);
            }
            System.out.println("[import] staging table dropped: " + STAGING_TABLE);
        }
    }

    // ============================================================
    // 休市判定（伦敦时区）
    //   - 周六全天
    //   - 周日 23:00 前
    //   - 每日 22:00-23:00（22 点整那根）
    // ============================================================
    private static boolean isHoliday(ZonedDateTime london) {
        DayOfWeek dow = london.getDayOfWeek();
        int hour = london.getHour();
        if (dow == DayOfWeek.SATURDAY)                    return true;
        if (dow == DayOfWeek.SUNDAY && hour < CUTOFF_HOUR) return true;
        if (hour == 22)                                    return true;
        return false;
    }

    // ============================================================
    // CSV 解析
    //   - 时间列形如 "2023-03-02,四"（带引号）或不带引号
    //   - 列顺序：时间, 开, 高, 低, 收
    // ============================================================
    private static Map<String, List<Bar>> parseCsv(String path) throws Exception {
        Map<String, List<Bar>> groups = new LinkedHashMap<>();
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            String line;
            boolean first = true;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if (first) {
                    first = false;
                    if (line.startsWith("\uFEFF")) line = line.substring(1);
                    if (line.startsWith("时间")) continue;
                }
                String csvDate, rest;
                if (line.startsWith("\"")) {
                    int endQuote = line.indexOf('"', 1);
                    String timeField = line.substring(1, endQuote);   // 2023-03-02,四
                    csvDate = timeField.split(",")[0].trim();
                    rest = line.substring(endQuote + 1);
                    if (rest.startsWith(",")) rest = rest.substring(1);
                } else {
                    String[] parts = line.split(",");
                    csvDate = parts[0].trim();
                    rest = String.join(",", Arrays.copyOfRange(parts, 1, parts.length));
                }
                String[] vals = rest.split(",");
                if (vals.length < 4) continue;
                Bar b = new Bar();
                b.open  = new BigDecimal(vals[0].trim());
                b.high  = new BigDecimal(vals[1].trim());
                b.low   = new BigDecimal(vals[2].trim());
                b.close = new BigDecimal(vals[3].trim());
                groups.computeIfAbsent(csvDate, k -> new ArrayList<>()).add(b);
            }
        }
        return groups;
    }

    static class Bar {
        BigDecimal open, high, low, close;
    }

    static class Record {
        String tradeDate;
        LocalDateTime tradeTs;   // 北京时区 LocalDateTime
        Bar bar;
    }
}