package michael.slf4j.investment.research.cache;

import michael.slf4j.investment.model.Timeseries;
import michael.slf4j.investment.research.model.CachedBar;
import michael.slf4j.investment.research.model.IndicatorResult;
import michael.slf4j.investment.util.TradeUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.*;

/**
 * 增量技术指标缓存
 * 维护固定窗口OHLCV，并为每个指标维护增量状态，实现O(1)更新。
 * 同时存储每条K线对应的指标结果历史，供报表生成使用。
 * 
 * 所有算法与 IndicatorUtils 保持一致。
 */
public class IncrementalIndicatorCache {
    private static final Logger log = LoggerFactory.getLogger(IncrementalIndicatorCache.class);
    private static final int MAX_WINDOW = 200;  // 覆盖所有周期 (最大55)

    // 主数据队列
    private final Deque<CachedBar> barQueue = new ArrayDeque<>(MAX_WINDOW);
    // 指标历史 (与barQueue顺序对应)
    private final List<IndicatorResult> indicatorHistory = new ArrayList<>(MAX_WINDOW);

    // ---- MA (5,21,55) ----
    private final Deque<Double> closeQueue5 = new ArrayDeque<>(5);
    private final Deque<Double> closeQueue21 = new ArrayDeque<>(21);
    private final Deque<Double> closeQueue55 = new ArrayDeque<>(55);
    private double sumClose5 = 0, sumClose21 = 0, sumClose55 = 0;

    // ---- BOLL (26) ----
    private final Deque<Double> closeQueueBoll = new ArrayDeque<>(26);
    private double sumCloseBoll = 0, sumSqCloseBoll = 0;

    // ---- MACD (12,26,9) ----
    private boolean macdReady = false;
    private double ema12 = 0, ema26 = 0, dea = 0;

    // ---- RSI (6,12,24) ----
    private boolean rsiReady = false;
    private double avgGain6 = 0, avgLoss6 = 0;
    private double avgGain12 = 0, avgLoss12 = 0;
    private double avgGain24 = 0, avgLoss24 = 0;
    private double prevCloseRsi = 0;

    // ---- ATR (15) ----
    private boolean atrReady = false;
    private double atr = 0;
    private double prevCloseAtr = 0;

    // ---- MFI (14) ----
    private boolean mfiReady = false;
    private final Deque<Double> signedFlowQueue = new ArrayDeque<>(14);
    private double positiveFlowSum = 0, negativeFlowSum = 0;
    private double prevTypicalPrice = 0;

    private LocalDateTime lastProcessedTime;

    // ======================== 公共方法 =========================

    public synchronized void loadFull(List<Timeseries> history) {
        if (history == null || history.isEmpty()) {
            log.warn("历史数据为空，跳过加载");
            return;
        }
        // 清空全部状态
        clearAll();

        List<CachedBar> bars = new ArrayList<>(history.size());
        for (Timeseries ts : history) {
            bars.add(convert(ts));
        }

        // 取前26根用于初始化复杂指标
        int initCount = Math.min(26, bars.size());
        List<CachedBar> initBars = bars.subList(0, initCount);

        // 先加入MA/BOLL（简单聚合）
        for (CachedBar bar : initBars) {
            addToMA(bar);
            addToBOLL(bar);
            barQueue.offer(bar);
        }
        // 初始化复杂指标 (MACD, RSI, ATR, MFI)
        initComplexIndicators(initBars);

        // 处理剩余数据
        for (int i = initCount; i < bars.size(); i++) {
            addBarInternal(bars.get(i));
        }

        // 修正历史记录：确保indicatorHistory长度与barQueue一致
        recalcAllHistory();

        if (!barQueue.isEmpty()) {
            lastProcessedTime = barQueue.getLast().getTime();
        }
        log.info("全量加载完成，共 {} 条K线", barQueue.size());
    }

    public synchronized void addBar(Timeseries ts) {
        CachedBar bar = convert(ts);
        addBarInternal(bar);
        lastProcessedTime = bar.getTime();
    }

    public List<CachedBar> getRecentBars(int n) {
        if (barQueue.isEmpty()) return Collections.emptyList();
        List<CachedBar> list = new ArrayList<>(barQueue);
        int size = list.size();
        if (n >= size) return list;
        return list.subList(size - n, size);
    }

    public List<IndicatorResult> getRecentIndicators(int n) {
        int size = indicatorHistory.size();
        if (n >= size) return new ArrayList<>(indicatorHistory);
        return new ArrayList<>(indicatorHistory.subList(size - n, size));
    }

    public IndicatorResult getLatestResult() {
        if (indicatorHistory.isEmpty()) return new IndicatorResult();
        return indicatorHistory.get(indicatorHistory.size() - 1);
    }

    public LocalDateTime getLastProcessedTime() {
        return lastProcessedTime;
    }

    // ======================== 内部增量更新 =========================

    private void addBarInternal(CachedBar bar) {
        // 主队列滑动
        if (barQueue.size() >= MAX_WINDOW) {
            barQueue.poll();
        }
        barQueue.offer(bar);

        addToMA(bar);
        addToBOLL(bar);
        updateMACD(bar);
        updateRSI(bar);
        updateATR(bar);
        updateMFI(bar);

        IndicatorResult result = buildResult();
        indicatorHistory.add(result);
        if (indicatorHistory.size() > MAX_WINDOW) {
            indicatorHistory.remove(0);
        }
    }

    // ---------- MA ----------
    private void addToMA(CachedBar bar) {
        double c = bar.getClose();
        if (closeQueue5.size() == 5) sumClose5 -= closeQueue5.poll();
        closeQueue5.offer(c);
        sumClose5 += c;

        if (closeQueue21.size() == 21) sumClose21 -= closeQueue21.poll();
        closeQueue21.offer(c);
        sumClose21 += c;

        if (closeQueue55.size() == 55) sumClose55 -= closeQueue55.poll();
        closeQueue55.offer(c);
        sumClose55 += c;
    }

    // ---------- BOLL ----------
    private void addToBOLL(CachedBar bar) {
        double c = bar.getClose();
        if (closeQueueBoll.size() == 26) {
            double old = closeQueueBoll.poll();
            sumCloseBoll -= old;
            sumSqCloseBoll -= old * old;
        }
        closeQueueBoll.offer(c);
        sumCloseBoll += c;
        sumSqCloseBoll += c * c;
    }

    // ---------- MACD ----------
    private void updateMACD(CachedBar bar) {
        if (!macdReady) return;
        double price = bar.getClose();
        double alpha12 = 2.0 / (12 + 1);
        double alpha26 = 2.0 / (26 + 1);
        double alpha9  = 2.0 / (9 + 1);

        ema12 = price * alpha12 + ema12 * (1 - alpha12);
        ema26 = price * alpha26 + ema26 * (1 - alpha26);
        double diff = ema12 - ema26;
        dea = diff * alpha9 + dea * (1 - alpha9);
    }

    // ---------- RSI ----------
    private void updateRSI(CachedBar bar) {
        if (!rsiReady) return;
        double close = bar.getClose();
        double change = close - prevCloseRsi;
        double gain = Math.max(change, 0);
        double loss = Math.max(-change, 0);

        avgGain6 = (avgGain6 * 5 + gain) / 6;
        avgLoss6 = (avgLoss6 * 5 + loss) / 6;
        avgGain12 = (avgGain12 * 11 + gain) / 12;
        avgLoss12 = (avgLoss12 * 11 + loss) / 12;
        avgGain24 = (avgGain24 * 23 + gain) / 24;
        avgLoss24 = (avgLoss24 * 23 + loss) / 24;

        prevCloseRsi = close;
    }

    // ---------- ATR ----------
    private void updateATR(CachedBar bar) {
        if (!atrReady) return;
        double high = bar.getHigh(), low = bar.getLow(), close = bar.getClose();
        double tr = Math.max(high - low, Math.max(Math.abs(high - prevCloseAtr), Math.abs(low - prevCloseAtr)));
        atr = (atr * 14 + tr) / 15;
        prevCloseAtr = close;
    }

    // ---------- MFI ----------
    private void updateMFI(CachedBar bar) {
        if (!mfiReady) return;
        double tp = (bar.getHigh() + bar.getLow() + bar.getClose()) / 3;
        double flow = tp * bar.getVolume();
        double signedFlow = (tp > prevTypicalPrice) ? flow : -flow;

        signedFlowQueue.offer(signedFlow);
        if (signedFlowQueue.size() > 14) {
            double old = signedFlowQueue.poll();
            if (old > 0) positiveFlowSum -= old;
            else negativeFlowSum -= (-old);
        }
        if (signedFlow > 0) positiveFlowSum += signedFlow;
        else negativeFlowSum += -signedFlow;
        prevTypicalPrice = tp;
    }

    // ---------- 初始化复杂指标 ----------
    private void initComplexIndicators(List<CachedBar> initBars) {
        if (initBars.isEmpty()) return;

        // ---- MACD ----
        double firstClose = initBars.get(0).getClose();
        ema12 = ema26 = firstClose;
        for (CachedBar bar : initBars) {
            double price = bar.getClose();
            ema12 = price * (2.0/(12+1)) + ema12 * (1 - 2.0/(12+1));
            ema26 = price * (2.0/(26+1)) + ema26 * (1 - 2.0/(26+1));
        }
        double diff = ema12 - ema26;
        dea = diff;  // 初值设为diff，后续逐步修正
        macdReady = true;

        // ---- RSI ----
        int rsiPeriods = Math.min(initBars.size(), 24);
        if (rsiPeriods >= 2) {
            double totalGain6=0,totalLoss6=0, totalGain12=0,totalLoss12=0, totalGain24=0,totalLoss24=0;
            int cnt6=0,cnt12=0,cnt24=0;
            double prev = initBars.get(0).getClose();
            for (int i=1; i<initBars.size(); i++) {
                double close = initBars.get(i).getClose();
                double change = close - prev;
                double gain = Math.max(change,0);
                double loss = Math.max(-change,0);
                if (i <= 6) { totalGain6+=gain; totalLoss6+=loss; cnt6++; }
                if (i <= 12) { totalGain12+=gain; totalLoss12+=loss; cnt12++; }
                if (i <= 24) { totalGain24+=gain; totalLoss24+=loss; cnt24++; }
                prev = close;
            }
            avgGain6 = (cnt6>0) ? totalGain6/cnt6 : 0;
            avgLoss6 = (cnt6>0) ? totalLoss6/cnt6 : 0;
            avgGain12 = (cnt12>0) ? totalGain12/cnt12 : 0;
            avgLoss12 = (cnt12>0) ? totalLoss12/cnt12 : 0;
            avgGain24 = (cnt24>0) ? totalGain24/cnt24 : 0;
            avgLoss24 = (cnt24>0) ? totalLoss24/cnt24 : 0;
            prevCloseRsi = initBars.get(initBars.size()-1).getClose();
            rsiReady = true;
        }

        // ---- ATR ----
        int atrPeriods = Math.min(initBars.size(), 15);
        if (atrPeriods >= 2) {
            double sumTr=0;
            double prev = initBars.get(0).getClose();
            for (int i=1; i<initBars.size(); i++) {
                CachedBar bar = initBars.get(i);
                double tr = Math.max(bar.getHigh()-bar.getLow(),
                        Math.max(Math.abs(bar.getHigh()-prev), Math.abs(bar.getLow()-prev)));
                sumTr += tr;
                prev = bar.getClose();
                if (i == atrPeriods) break;
            }
            atr = sumTr / atrPeriods;
            prevCloseAtr = initBars.get(initBars.size()-1).getClose();
            atrReady = true;
        }

        // ---- MFI ----
        int mfiPeriods = Math.min(initBars.size(), 14);
        if (mfiPeriods >= 2) {
            positiveFlowSum = negativeFlowSum = 0;
            signedFlowQueue.clear();
            double prevTP = (initBars.get(0).getHigh() + initBars.get(0).getLow() + initBars.get(0).getClose()) / 3;
            for (int i=1; i<initBars.size(); i++) {
                CachedBar bar = initBars.get(i);
                double tp = (bar.getHigh() + bar.getLow() + bar.getClose()) / 3;
                double flow = tp * bar.getVolume();
                if (tp > prevTP) {
                    positiveFlowSum += flow;
                    signedFlowQueue.offer(flow);
                } else {
                    negativeFlowSum += flow;
                    signedFlowQueue.offer(-flow);
                }
                prevTP = tp;
                if (signedFlowQueue.size() == mfiPeriods) break;
            }
            prevTypicalPrice = initBars.get(initBars.size()-1).getClose();
            mfiReady = true;
        }
    }

    // ---------- 重新计算全部历史（保证一致性） ----------
    private void recalcAllHistory() {
        indicatorHistory.clear();
        // 重置状态（保留主队列）
        // 为了简化，我们完全重新构建
        List<CachedBar> allBars = new ArrayList<>(barQueue);
        clearAll(); // 清空所有状态，但barQueue已在上面备份
        barQueue.clear();
        barQueue.addAll(allBars);

        // 重新逐个处理，但需要先初始化前26个
        int initCount = Math.min(26, allBars.size());
        List<CachedBar> initBars = allBars.subList(0, initCount);
        for (CachedBar bar : initBars) {
            addToMA(bar);
            addToBOLL(bar);
        }
        initComplexIndicators(initBars);
        // 为initBars生成结果
        for (int i=0; i<initCount; i++) {
            indicatorHistory.add(buildResult());
        }
        // 处理剩余
        for (int i=initCount; i<allBars.size(); i++) {
            CachedBar bar = allBars.get(i);
            addToMA(bar);
            addToBOLL(bar);
            updateMACD(bar);
            updateRSI(bar);
            updateATR(bar);
            updateMFI(bar);
            indicatorHistory.add(buildResult());
        }
        // 确保长度一致
        while (barQueue.size() > MAX_WINDOW) barQueue.poll();
        while (indicatorHistory.size() > MAX_WINDOW) indicatorHistory.remove(0);
    }

    // ---------- 构建结果 ----------
    private IndicatorResult buildResult() {
        IndicatorResult res = new IndicatorResult();
        // MA
        res.ma5 = closeQueue5.isEmpty() ? Double.NaN : sumClose5 / closeQueue5.size();
        res.ma21 = closeQueue21.isEmpty() ? Double.NaN : sumClose21 / closeQueue21.size();
        res.ma55 = closeQueue55.isEmpty() ? Double.NaN : sumClose55 / closeQueue55.size();
        // BOLL
        double mean = closeQueueBoll.isEmpty() ? Double.NaN : sumCloseBoll / closeQueueBoll.size();
        res.bollMid = mean;
        if (!closeQueueBoll.isEmpty()) {
            double variance = (sumSqCloseBoll / closeQueueBoll.size()) - mean*mean;
            double std = Math.sqrt(Math.max(variance, 0));
            res.bollLower = mean - 2*std;
            res.bollUpper = mean + 2*std;
        }
        // MACD
        if (macdReady) {
            res.macdDiff = ema12 - ema26;
            res.macdDea = dea;
            res.macdMacd = 2 * (res.macdDiff - dea);
        }
        // RSI
        if (rsiReady) {
            res.rsi1 = 100 - 100 / (1 + avgGain6 / (avgLoss6==0 ? 1e-9 : avgLoss6));
            res.rsi2 = 100 - 100 / (1 + avgGain12 / (avgLoss12==0 ? 1e-9 : avgLoss12));
            res.rsi3 = 100 - 100 / (1 + avgGain24 / (avgLoss24==0 ? 1e-9 : avgLoss24));
        }
        // ATR
        if (atrReady) res.atr = atr;
        // MFI
        if (mfiReady && (positiveFlowSum + negativeFlowSum) > 0) {
            res.mfi = 100 - 100 / (1 + positiveFlowSum / (negativeFlowSum==0 ? 1e-9 : negativeFlowSum));
        }
        return res;
    }

    // ---------- 工具 ----------
    private void clearAll() {
        barQueue.clear();
        indicatorHistory.clear();
        closeQueue5.clear(); closeQueue21.clear(); closeQueue55.clear();
        closeQueueBoll.clear();
        signedFlowQueue.clear();
        sumClose5 = sumClose21 = sumClose55 = 0;
        sumCloseBoll = sumSqCloseBoll = 0;
        macdReady = rsiReady = atrReady = mfiReady = false;
        ema12 = ema26 = dea = 0;
        avgGain6 = avgLoss6 = avgGain12 = avgLoss12 = avgGain24 = avgLoss24 = 0;
        prevCloseRsi = prevCloseAtr = 0;
        atr = 0;
        positiveFlowSum = negativeFlowSum = 0;
        prevTypicalPrice = 0;
    }

    private CachedBar convert(Timeseries ts) {
        CachedBar bar = new CachedBar();
        bar.setTime(TradeUtil.getLocalDateTime(ts.getTradeTs()));
        bar.setOpen(ts.getOpen().doubleValue());
        bar.setHigh(ts.getHigh().doubleValue());
        bar.setLow(ts.getLow().doubleValue());
        bar.setClose(ts.getClose().doubleValue());
        bar.setVolume(ts.getVolume().doubleValue());
        return bar;
    }
}