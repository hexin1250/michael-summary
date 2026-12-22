package michael.slf4j.investment.research.cache;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import michael.slf4j.investment.configuration.FreqEnum;
import michael.slf4j.investment.model.Timeseries;
import michael.slf4j.investment.model.Variety;
import michael.slf4j.investment.repo.TimeseriesRepository;

@Component
public class IndicatorCacheManager {
    private static final Logger log = LoggerFactory.getLogger(IndicatorCacheManager.class);

    @Autowired
    private TimeseriesRepository timeseriesRepository;

    private final Map<Variety, Map<FreqEnum, IncrementalIndicatorCache>> cacheMap = new ConcurrentHashMap<>();

    @PostConstruct
    public void initAll() {
        loadVariety(Variety.XAUUSD);
    }

    public synchronized void loadVariety(Variety variety) {
        log.info("全量加载品种 {} 的指标缓存", variety.name());
        Map<FreqEnum, IncrementalIndicatorCache> freqMap = new HashMap<>();
        FreqEnum[] freqs = {FreqEnum._1H, FreqEnum._15MI, FreqEnum._1D, FreqEnum._1W};
        for (FreqEnum freq : freqs) {
            IncrementalIndicatorCache cache = new IncrementalIndicatorCache();
            List<Timeseries> data = timeseriesRepository.getAllDataByPeriodFilterEmpty(
                    variety.name(), getLatestTradeDate(variety, freq), freq.getValue());
            cache.loadFull(data);
            freqMap.put(freq, cache);
            log.info("频率 {} 加载完成，共 {} 条", freq.getValue(), data.size());
        }
        cacheMap.put(variety, freqMap);
    }

    public synchronized void updateIncrement(Variety variety, FreqEnum freq, LocalDateTime since) {
        IncrementalIndicatorCache cache = getCache(variety, freq);
        if (cache == null) {
            loadVariety(variety);
            cache = getCache(variety, freq);
            if (cache == null) return;
        }
        // 查询增量数据（若repository无getDataBetween，则使用全量后过滤，但效率低，建议添加）
        // 此处提供兼容方式：先取最新交易日数据，再过滤
        String tradeDate = getLatestTradeDate(variety, freq);
        if (tradeDate == null) return;
        List<Timeseries> allData = timeseriesRepository.getAllDataByPeriodFilterEmpty(variety.name(), tradeDate, freq.getValue());
        Timestamp sinceTs = Timestamp.valueOf(since);
        for (Timeseries ts : allData) {
            if (ts.getTradeTs().after(sinceTs)) {
                cache.addBar(ts);
            }
        }
        log.info("增量更新完成，频率 {}", freq.getValue());
    }

    public IncrementalIndicatorCache getCache(Variety variety, FreqEnum freq) {
        Map<FreqEnum, IncrementalIndicatorCache> freqMap = cacheMap.get(variety);
        if (freqMap == null) return null;
        return freqMap.get(freq);
    }

    private String getLatestTradeDate(Variety variety, FreqEnum freq) {
        List<String> dates = timeseriesRepository.getLast5TradeDate(
                variety.name(), freq.getValue(), Timestamp.valueOf(LocalDateTime.now()));
        return dates.isEmpty() ? null : dates.get(0);
    }
}