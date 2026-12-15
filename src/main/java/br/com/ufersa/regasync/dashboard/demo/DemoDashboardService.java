package br.com.ufersa.regasync.dashboard.demo;

import br.com.ufersa.regasync.dashboard.service.WaterConsumptionService;
import br.com.ufersa.regasync.dashboard.service.WaterConsumptionService.*;
import br.com.ufersa.regasync.irrigation.repository.ManualIrrigationRepository;
import br.com.ufersa.regasync.pump.model.PumpEvent;
import br.com.ufersa.regasync.pump.repository.*;
import br.com.ufersa.regasync.sensor.model.SensorType;
import br.com.ufersa.regasync.sensor.repository.SensorReadingRepository;
import br.com.ufersa.regasync.sensor.service.SensorChartService.*;
import br.com.ufersa.regasync.shared.model.ReportPeriod;
import br.com.ufersa.regasync.shared.ui.BrazilianDates;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DemoDashboardService {
    private final boolean enabled;
    private final SensorReadingRepository readings;
    private final ManualIrrigationRepository manual;
    private final PumpEventRepository events;
    private final PumpStateRepository states;
    public DemoDashboardService(@Value("${app.demo.enabled:false}") boolean enabled,SensorReadingRepository readings,
                                ManualIrrigationRepository manual,PumpEventRepository events,PumpStateRepository states) {
        this.enabled=enabled;this.readings=readings;this.manual=manual;this.events=events;this.states=states;
    }
    public record DemoSensor(long id,String name,SensorType type,boolean active) {}
    public record DemoReading(BigDecimal convertedValue,String unit,Instant measuredAt) {}
    public record Demo(Page<DemoSensor> sensors,Map<Long,Chart> charts,Map<Long,DemoReading> latest,
                       Consumption consumption,DailyTable dailyConsumption,PumpEvent pumpEvent) {}
    @Transactional(readOnly=true)
    public boolean available() {
        return enabled && readings.count()==0 && manual.count()==0 && events.count()==0 && states.count()==0;
    }
    @Transactional(readOnly=true)
    public Demo preview(ReportPeriod period) { return preview(period,"auto"); }
    @Transactional(readOnly=true)
    public Demo preview(ReportPeriod period,String interval) {
        if(!enabled) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if(!available()) throw new ResponseStatusException(HttpStatus.CONFLICT,"Demonstração disponível apenas sem medições, sessões manuais ou eventos da bomba.");
        var sensors=List.of(new DemoSensor(1,"Umidade · demonstração",SensorType.UMIDADE,true),
                new DemoSensor(2,"Fluxo · demonstração",SensorType.FLUXO,true));
        Map<Long,Chart> charts=new HashMap<>();
        Map<Long,DemoReading> latest=new HashMap<>();
        if(!List.of("auto","minute","hour","day").contains(interval)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Intervalo inválido.");
        boolean daily=interval.equals("day") || (interval.equals("auto") && Duration.between(period.start(),period.end()).compareTo(Duration.ofDays(7))>0);
        if(interval.equals("minute") && Duration.between(period.start(),period.end()).toMinutes()>4096)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Selecione um período menor para visualizar por minuto.");
        long days=java.time.temporal.ChronoUnit.DAYS.between(period.from(),period.to())+1;
        int buckets=(int)Math.min(4096,interval.equals("minute")?days*1440:daily?days:days*24);
        var dates=new BrazilianDates();
        for(var sensor:sensors) {
            List<Point> points=new ArrayList<>();
            StringBuilder path=new StringBuilder();
            boolean flow=sensor.type()==SensorType.FLUXO;
            boolean minute=interval.equals("minute");
            // 100 L por dia, regados das 08h às 14h: o gráfico de fluxo mostra litros por intervalo.
            int bucketMinutes=minute?1:daily?1440:60;
            double maximum=flow?(daily?100:100d/360*bucketMinutes):100;
            for(int i=0;i<buckets;i++) {
                double fraction=buckets==1?0.5:i/(double)(buckets-1);
                Instant at=period.start().plusMillis((long)(Duration.between(period.start(),period.end()).toMillis()*fraction));
                if(!at.isBefore(period.end())) at=period.end().minusSeconds(1);
                int hour=(minute?i/60:i)%24;
                double rate=daily?100d/1440:(hour>=8 && hour<14?100d/360:0);
                double value=flow?rate*bucketMinutes:(daily?52+6*Math.sin(i):52+14*Math.sin(i*Math.PI/6));
                double x=40+fraction*540,y=160-value/maximum*130;
                path.append(String.format(Locale.ROOT,"%s %.2f %.2f ",i==0?"M":"L",x,y));
                String formatted=String.format(Locale.forLanguageTag("pt-BR"),"%.2f",value);
                points.add(new Point(x,y,dates.format(at)+(flow?" · Volume: "+formatted+" L":" · Média: "+formatted)+" · dados fictícios"));
                latest.put(sensor.id(),new DemoReading(BigDecimal.valueOf(flow?rate:value),sensor.type().unit(),at));
            }
            charts.put(sensor.id(),new Chart(path.toString(),points,String.format(Locale.forLanguageTag("pt-BR"),"%.2f",maximum),buckets));
        }
        BigDecimal total=BigDecimal.valueOf(days*100);
        var consumption=new Consumption(total.multiply(new BigDecimal("0.75")),total.multiply(new BigDecimal("0.25")),total,
                BigDecimal.valueOf(75),BigDecimal.valueOf(25),false);
        var first=period.to().minusDays(WaterConsumptionService.MAX_DAILY_ROWS-1L);
        boolean truncated=period.from().isBefore(first);
        List<DailyConsumption> rows=new ArrayList<>();
        for(var day=truncated?first:period.from();!day.isAfter(period.to());day=day.plusDays(1))
            rows.add(new DailyConsumption(day,new BigDecimal("75"),new BigDecimal("25"),BigDecimal.valueOf(100),false));
        return new Demo(new PageImpl<>(sensors),charts,latest,consumption,new DailyTable(rows,truncated),
                new PumpEvent("demo",false,false,period.end().minusSeconds(3600)));
    }
}
