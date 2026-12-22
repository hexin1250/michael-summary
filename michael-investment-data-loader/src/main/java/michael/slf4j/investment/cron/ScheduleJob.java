package michael.slf4j.investment.cron;

import java.io.IOException;

import org.apache.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.PropertySource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Controller;

import michael.slf4j.investment.etl.DataLoaderClient;

@Component
@Controller
@PropertySource("classpath:/schedule.properties")
//@PropertySource("file:src/main/resources/schedule.properties")
public class ScheduleJob {
	private static final Logger log = Logger.getLogger(ScheduleJob.class);
	
	@Autowired
	@Qualifier(value="dataLoaderClient")
	private DataLoaderClient dataLoaderClient;
	
	@Scheduled(cron = "${clean-schedule}")
	public void cleanData() {
		dataLoaderClient.fillBack1D();
		try {
			dataLoaderClient.updateHistory1MbyEOD();
		} catch (IOException e) {
			log.error("What happend???", e);
		}
		log.info("[EOD] Done to fill back 1D data.");
	}

	@Scheduled(cron = "${start-schedule1}")
	public void startNightSchedule() {
		log.info("[Start Night] subscribe all varieties.");
		log.info("[Start Night] Done");
	}
	
	@Scheduled(cron = "${end-schedule1}")
	public void endNightSchedule() {
		log.info("[End Night] Done.");
    	dataLoaderClient.cleanup();
	}
	
	@Scheduled(cron = "${start-schedule2}")
	public void startDaySchedule1() {
		log.info("[Start Day 9 o'clock] subscribe all varieties.");
		log.info("[Start Day 9 o'clock] Done");
	}
	
	@Scheduled(cron = "${end-schedule2}")
	public void endDaySchedule1() {
		log.info("[End 10:15] Done.");
		dataLoaderClient.cleanup();
	}
	
	@Scheduled(cron = "${start-schedule3}")
	public void startDaySchedule2() {
		log.info("[Start Day 10:30 o'clock] subscribe all varieties.");
		log.info("[Start Day 10:30 o'clock] Done");
	}
	
	@Scheduled(cron = "${end-schedule3}")
	public void endDaySchedule2() {
		log.info("[End 11:30] Done.");
		dataLoaderClient.cleanup();
	}
	
	@Scheduled(cron = "${start-schedule4}")
	public void startDaySchedule3() {
		log.info("[Start Day 13:30 o'clock] subscribe all varieties.");
		log.info("[Start Day 13:30 o'clock] Done");
	}
	
	@Scheduled(cron = "${end-schedule4}")
	public void endDaySchedule3() {
		log.info("[End 15:00] Done.");
	}
	
	@Scheduled(cron = "${end-schedule5}")
	public void endDaySchedule4() {
		log.info("[End 16:40] Done.");
		dataLoaderClient.loadMainTopDeal();
		dataLoaderClient.cleanup();
	}
	
	@Scheduled(cron = "${update-minute}")
	public void updateMinuteData() {
		dataLoaderClient.update1MinData();
	}
	
	@Scheduled(cron = "${update-15-night}")
	public void updateNightData() {
		try {
			dataLoaderClient.update15MinData();
		} catch (Exception e) {
			log.error("Error when updating night data", e);
		}
	}
	
	@Scheduled(cron = "${update-15-afternoon}")
	public void updateAfternoonData() {
		try {
			dataLoaderClient.update15MinData();
		} catch (Exception e) {
			log.error("Error when updating morning data", e);
		}
	}
	
	@Scheduled(cron = "${xauusd-data}")
	@Scheduled(cron = "${xauusd-data-weekend}")
	public void updateXAUUSDData() {
		try {
			dataLoaderClient.updateMetal();
		} catch (Exception e) {
			log.error("Error when updating XAUUSD data", e);
		}
	}
	
//	@Scheduled(cron = "${coin-data}")
//	public void updateCoinData() {
//		try {
//			dataLoaderClient.updateCoin();
//		} catch (Exception e) {
//			log.error("Error when updating ETHUSDT data", e);
//		}
//	}
	
}
