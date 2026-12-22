package michael.slf4j.investment.curve.investigation;

import java.sql.*;
import java.time.*;
import java.util.ArrayList;
import java.util.List;

public class TradeDateFix {

    private static final String URL  =
            "jdbc:mysql://localhost:3306/investment?useUnicode=true&characterEncoding=utf-8&serverTimezone=Asia/Shanghai";
    private static final String USER = "springuser";
    private static final String PWD  = "springuser";

    private static final ZoneId LONDON = ZoneId.of("Europe/London");
    private static final int CUTOFF_HOUR = 23;
    private static final int PAGE_SIZE   = 2000;   // 根据表大小调整
    private static final boolean DRY_RUN = Boolean.parseBoolean(System.getProperty("dryRun", "false"));

    public static void main(String[] args) throws Exception {
        String security = args.length > 0 ? args[0] : "XAUUSD";

        // 1) 建立连接，先对齐 session 时区
        try (Connection conn = DriverManager.getConnection(URL, USER, PWD)) {
            conn.setAutoCommit(false);
            try (Statement st = conn.createStatement()) {
                // 必须与 serverTimezone=Asia/Shanghai 一致
                st.execute("SET time_zone = '+08:00'");
            }

            String countSql = "SELECT COUNT(*) FROM timeseries WHERE security=? and freq='1H'";
            long total;
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setString(1, security);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    total = rs.getLong(1);
                }
            }
            System.out.printf("target rows: %d, dryRun=%s, pageSize=%d%n", total, DRY_RUN, PAGE_SIZE);

            // 2) 按 id 游标扫描，避免 OFFSET 退化
            String selectSql =
                    "SELECT id, UNIX_TIMESTAMP(trade_ts) AS epoch_sec, trade_date " +
                    "FROM timeseries WHERE security=? AND id > ? and freq='1H'" +
                    "ORDER BY id LIMIT ?";
            String updateSql = "UPDATE timeseries SET trade_date=? WHERE id=?";

            long cursorId = 0L;
            long scanned = 0, changed = 0, unchanged = 0, batchNo = 0;
            long t0 = System.currentTimeMillis();

            try (PreparedStatement ps = conn.prepareStatement(selectSql);
                 PreparedStatement pu = conn.prepareStatement(updateSql)) {

                while (true) {
                    ps.setString(1, security);
                    ps.setLong(2, cursorId);
                    ps.setInt(3, PAGE_SIZE);

                    List<long[]> rowIds = new ArrayList<>(PAGE_SIZE);
                    List<Long> rowEpochs = new ArrayList<>(PAGE_SIZE);
                    List<String> rowOldDate = new ArrayList<>(PAGE_SIZE);

                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            long id = rs.getLong("id");
                            long epochSec = rs.getLong("epoch_sec");
                            String oldDate = rs.getString("trade_date");
                            rowIds.add(new long[]{id});
                            rowEpochs.add(epochSec);
                            rowOldDate.add(oldDate);
                            cursorId = id;
                        }
                    }
                    if (rowIds.isEmpty()) break;

                    for (int i = 0; i < rowIds.size(); i++) {
                        long id = rowIds.get(i)[0];
                        Instant instant = Instant.ofEpochSecond(rowEpochs.get(i));
                        String newDate = calcTradeDate(instant);
                        scanned++;

                        if (newDate.equals(rowOldDate.get(i))) { unchanged++; continue; }
                        changed++;

                        if (DRY_RUN) {
                            if (changed <= 30) {
                                System.out.printf("  id=%-8d epoch=%-11d old=%s -> new=%s%n",
                                        id, rowEpochs.get(i), rowOldDate.get(i), newDate);
                            }
                            continue;
                        }

                        pu.setString(1, newDate);
                        pu.setLong(2, id);
                        pu.addBatch();
                    }

                    if (!DRY_RUN) {
                        pu.executeBatch();
                        conn.commit();
                        batchNo++;
                        if (batchNo % 10 == 0) {
                            long elapsed = (System.currentTimeMillis() - t0) / 1000;
                            System.out.printf("progress: scanned=%d changed=%d unchanged=%d, %.1f min%n",
                                    scanned, changed, unchanged, elapsed / 60.0);
                        }
                    }
                }
            }

            long elapsed = (System.currentTimeMillis() - t0) / 1000;
            System.out.printf("%nDONE. dryRun=%s scanned=%d changed=%d unchanged=%d, %.1f min%n",
                    DRY_RUN, scanned, changed, unchanged, elapsed / 60.0);
            if (!DRY_RUN) conn.commit();
        }
    }

    private static String calcTradeDate(Instant instant) {
        ZonedDateTime london = instant.atZone(LONDON);
        LocalDate d = london.getHour() >= CUTOFF_HOUR
                ? london.toLocalDate().plusDays(1)
                : london.toLocalDate();
        return d.toString();  // yyyy-MM-dd，正好 10 字符，trade_date 是 varchar(10)
    }
}