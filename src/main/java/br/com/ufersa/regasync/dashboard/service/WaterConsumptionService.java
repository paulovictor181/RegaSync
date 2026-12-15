package br.com.ufersa.regasync.dashboard.service;

import br.com.ufersa.regasync.sensor.repository.SensorReadingRepository;
import br.com.ufersa.regasync.irrigation.repository.ManualIrrigationRepository;
import br.com.ufersa.regasync.shared.model.ReportPeriod;
import java.math.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WaterConsumptionService {
    private final SensorReadingRepository readings;
    private final ManualIrrigationRepository manual;
    private final String device;
    private final br.com.ufersa.regasync.sensor.config.FlowQualityPolicy quality;
    public WaterConsumptionService(SensorReadingRepository readings,ManualIrrigationRepository manual,
                                   @Value("${app.mqtt.device-username:esp32}") String device,br.com.ufersa.regasync.sensor.config.FlowQualityPolicy quality) {
        this.readings=readings;this.manual=manual;this.device=device;this.quality=quality;
    }
    public record Consumption(BigDecimal automatic,BigDecimal manual,BigDecimal total,
                              BigDecimal automaticPercent,BigDecimal manualPercent,boolean incomplete,
                              long excludedSamples,BigDecimal excludedLiters,long excludedManualSessions) {
        public Consumption(BigDecimal automatic,BigDecimal manual,BigDecimal total,BigDecimal automaticPercent,BigDecimal manualPercent,boolean incomplete) {
            this(automatic,manual,total,automaticPercent,manualPercent,incomplete,0,BigDecimal.ZERO,0);
        }
    }
    public record DailyConsumption(java.time.LocalDate day,BigDecimal automatic,BigDecimal manual,BigDecimal total,boolean incomplete) {}
    public record DailyTable(java.util.List<DailyConsumption> days,boolean truncated) {}
    public static final int MAX_DAILY_ROWS=31;
    @Transactional(readOnly=true)
    public DailyTable daily(ReportPeriod period) {
        var first=period.to().minusDays(MAX_DAILY_ROWS-1L);
        boolean truncated=period.from().isBefore(first);
        var day=truncated?first:period.from();
        var rows=new java.util.ArrayList<DailyConsumption>();
        for(;!day.isAfter(period.to());day=day.plusDays(1)) {
            var c=consumption(new ReportPeriod(day,day));
            rows.add(new DailyConsumption(day,c.automatic(),c.manual(),c.total(),c.incomplete()));
        }
        return new DailyTable(rows,truncated);
    }
    /** Consumo de todos os sensores de fluxo (dashboard). */
    @Transactional(readOnly=true)
    public Consumption consumption(ReportPeriod period) {
        return consumption(period,null);
    }
    /** Consumo de um único sensor de fluxo (página de detalhes); {@code sensorId} nulo soma todos. */
    @Transactional(readOnly=true)
    public Consumption consumption(ReportPeriod period,Long sensorId) {
        var limits=quality.limits();
        var flow=readings.flowTotals(period.start(),period.end(),device,limits.minimum(),limits.maximum(),sensorId);
        var sessions=manual.consumption(device,period.start(),period.end(),limits.minimum(),limits.maximum(),sensorId);
        BigDecimal measured=flow.getMeasured();
        BigDecimal hand=sessions.getLiters();
        BigDecimal automatic=flow.getAutomatic().max(BigDecimal.ZERO);
        BigDecimal total=automatic.add(hand);
        BigDecimal autoPercent=total.signum()==0?BigDecimal.ZERO:automatic.multiply(BigDecimal.valueOf(100)).divide(total,2,RoundingMode.HALF_UP);
        BigDecimal manualPercent=total.signum()==0?BigDecimal.ZERO:BigDecimal.valueOf(100).subtract(autoPercent);
        return new Consumption(automatic,hand,total,autoPercent,manualPercent,hand.compareTo(measured)>0,flow.getExcludedSamples(),flow.getExcludedLiters(),sessions.getExcludedSessions());
    }
}
