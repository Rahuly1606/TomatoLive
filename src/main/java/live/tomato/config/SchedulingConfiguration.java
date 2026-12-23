package live.tomato.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods=false)
class SchedulingConfiguration {
    // Fixed-delay jobs execute on the scheduler itself. Keep broker I/O off the sweepers.
    @Bean ThreadPoolTaskScheduler relayScheduler() { return pool("outbox-",1); }
    @Bean ThreadPoolTaskScheduler sweepScheduler() { return pool("dispatch-sweep-",2); }
    @Bean ThreadPoolTaskScheduler taskScheduler() { return pool("maintenance-",2); }

    private ThreadPoolTaskScheduler pool(String prefix,int threads) {
        var scheduler=new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix(prefix);
        scheduler.setPoolSize(threads);
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setAwaitTerminationSeconds(5);
        return scheduler;
    }
}
