package com.yulong.chatagent.support.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P3-B guard: {@code @Scheduled} tasks (outbox poller, outbox cleanup, memory
 * compaction/promotion, schema-drift, journal maintenance) must not share the
 * single-threaded default scheduler.
 */
class SchedulingPoolConfigurationTest {

    @Test
    void applicationYamlConfiguresADedicatedSchedulingPool() throws Exception {
        ConfigurableEnvironment environment = new StandardEnvironment();
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load(
                "application", new ClassPathResource("application.yaml"));
        assertThat(sources).isNotEmpty();
        for (PropertySource<?> source : sources) {
            environment.getPropertySources().addFirst(source);
        }

        assertThat(environment.getProperty("spring.task.scheduling.pool.size", Integer.class))
                .isEqualTo(4);
    }
}