package io.turnbase.gamehost.sandbox;

import io.micrometer.core.instrument.MeterRegistry;
import io.turnbase.gamehost.GameHostProperties;
import io.turnbase.gamehost.runtime.CallLimits;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration
class SandboxRuntimeConfig {

  /** Far above what an honest move takes, so that one is never cut short by hostile games. */
  private static final Duration SLOW_AFTER = Duration.ofSeconds(1);

  private static final Duration STATUS_TIMEOUT = Duration.ofSeconds(2);

  @Bean
  SandboxGameRuntime sandboxGameRuntime(GameHostProperties properties, MeterRegistry meters) {
    Path launcher = Path.of(properties.sandbox().socket());
    return new SandboxGameRuntime(
        SandboxConnector.unixSocket(launcher),
        SandboxConnector.statusOf(
            SandboxConnector.unixSocket(launcher.resolveSibling("status.sock")), STATUS_TIMEOUT),
        properties.sandbox().startTimeout(),
        new CallLimits(
            properties.handlerTimeout(), SLOW_AFTER, properties.sandbox().maxSlowCalls()),
        properties.contextIdleEviction(),
        meters,
        System::nanoTime);
  }

  @Bean
  SandboxSchedule sandboxSchedule(SandboxGameRuntime runtime) {
    return new SandboxSchedule(runtime);
  }

  record SandboxSchedule(SandboxGameRuntime runtime) {
    @Scheduled(fixedDelayString = "PT30S")
    void run() {
      runtime.evictIdle();
    }

    /** Several times per scrape of Prometheus, which comes every 15 seconds. */
    @Scheduled(fixedDelayString = "PT5S")
    void watch() {
      runtime.watch();
    }
  }
}
