package michael.slf4j.investment.parse.impl;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

import org.json.JSONObject;
import org.springframework.stereotype.Component;

import michael.slf4j.investment.configuration.FreqEnum;
import michael.slf4j.investment.model.Security;
import michael.slf4j.investment.model.Timeseries;
import michael.slf4j.investment.util.TradeUtil;

@Component("xauusdHistoricalParser")
public class XAUUSDHistoricalParser extends HistoricalParser {
	
	private static final ZoneId LONDON_ZONE = ZoneId.of("Europe/London");
	private static final int TRADE_DAY_CUTOFF_HOUR = 23;
	
	@Override
	protected Timeseries getTimeseries(JSONObject data, Security security, FreqEnum freq) {
		Timeseries m = new Timeseries();
		
		m.setSecurity(security.getName());
		m.setVariety(security.getVariety().name());
		m.setSecurityName(security.getName());
		m.setOpen(data.getBigDecimal("O"));
		m.setHigh(data.getBigDecimal("H"));
		m.setLow(data.getBigDecimal("L"));
		m.setClose(data.getBigDecimal("C"));
		m.setVolume(data.getBigDecimal("V"));
		m.setFreq(freq.getValue());
		
		String tradeDateStr = null;
		switch(freq){
			case _1H:
			case _15MI:
			case _1MI:
				long epochMillis = data.getLong("Tick") * 1000L;
			    ZonedDateTime londonTime = Instant.ofEpochMilli(epochMillis).atZone(LONDON_ZONE);
			    // 以伦敦本地时间 23:00 为交易日分界：>=23点归入次日，否则归入当日
			    LocalDate tradeDate = londonTime.getHour() >= TRADE_DAY_CUTOFF_HOUR
			            ? londonTime.toLocalDate().plusDays(1)
			            : londonTime.toLocalDate();
			    tradeDateStr = tradeDate.format(DateTimeFormatter.ISO_LOCAL_DATE);
				break;
				default:
					tradeDateStr = TradeUtil.getDateStr(TradeUtil.getTradeDate(new java.util.Date(data.getLong("Tick") * 1000L)));
		}

	    m.setTradeDate(tradeDateStr);
	    m.setTradeTs(new Timestamp(data.getLong("Tick") * 1000L));
		return m;
	}
}
