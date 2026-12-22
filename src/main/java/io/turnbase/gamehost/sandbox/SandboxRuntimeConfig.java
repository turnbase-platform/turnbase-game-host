package io.turnbase.gamehost.sandbox;

import io.micrometer.core.instrument.MeterRegistry;
import io.turnbase.gamehost.GameHostProperties;
import io.turnbase.gamehost.runtime.CallLimits;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

/** {@code turnbase.gamehost.runtime=sandbox}: no Espresso bean exists in this process. */
@Configuration
@ConditionalOnProperty(name = "turnbase.gamehost.runtime", havingValue = "sandbox")
class SandboxRuntimeConfig {

  /** Far above what an honest move takes, so that one is never cut short by hostile games. */
  private static final Duration SLOW_AFTER = Duration.ofSeconds(1);

  @Bean
  SandboxGameRuntime sandboxGameRuntime(GameHostProperties properties, MeterRegistry meters) {
    return new SandboxGameRuntime(
        SandboxConnector.unixSocket(Path.of(properties.sandbox().socket())),
        properties.sandbox().startTimeout(),
        new CallLimits(
            properties.handlerTimeout(), SLOW_AFTER, properties.sandbox().maxSlowCalls()),
        properties.contextIdleEviction(),
        meters,
        System::nanoTime);
  }

  @Bean
  EvictionSchedule sandboxEvictionSchedule(SandboxGameRuntime runtime) {
    return new EvictionSchedule(runtime);
  }

  record EvictionSchedule(SandboxGameRuntime runtime) {
    @Scheduled(fixedDelayString = "PT30S")
    void run() {
      runtime.evictIdle();
    }
  }
}
