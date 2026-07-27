package com.yulong.chatagent.intent.application;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.List;

/**
 * Centralized Micrometer recorder for intent routing, catalog quality and route preview.
 *
 * <p>Every tag is drawn from a fixed enum-like vocabulary. User text, objectives, prompts,
 * candidate examples and node paths are never tags and never metric names: they are unbounded and
 * would both explode cardinality and leak content into the metrics backend.</p>
 */
@Component
public class IntentMetricsRecorder {

    private final MeterRegistry meterRegistry;

    public IntentMetricsRecorder(ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.meterRegistry = meterRegistryProvider.getIfAvailable();
    }

    /**
     * One bind attempt: one {@code route.total} increment per bound task, plus one latency and one
     * candidate-count sample for the attempt as a whole.
     *
     * <p>A turn may legitimately mix outcomes — one task matches while another finds nothing, or a
     * KB task sits beside a TOOL task. Collapsing that into a single "dominant" outcome would report
     * a mixed turn as a clean success and lose the per-kind breakdown, so every task binding is
     * counted. Latency and candidate count stay per attempt because that is what was measured once;
     * repeating them per task would oversample.</p>
     *
     * @param taskOutcomes   one entry per bound task; a single synthetic entry when the attempt
     *                       produced no plan at all
     * @param candidateCount compatible candidates handed to the classifier across the attempt
     * @param latencyMs      wall time of the whole bind call
     */
    public void recordRouteAttempt(List<RouteTaskOutcome> taskOutcomes,
                                   int candidateCount,
                                   long latencyMs) {
        if (meterRegistry == null) {
            return;
        }
        for (RouteTaskOutcome taskOutcome : taskOutcomes) {
            meterRegistry.counter("chatagent.intent.route.total",
                    "outcome", tag(taskOutcome.outcome()), "kind", tag(taskOutcome.kind())).increment();
        }
        Timer.builder("chatagent.intent.route.latency")
                .register(meterRegistry)
                .record(Duration.ofMillis(Math.max(0L, latencyMs)));
        DistributionSummary.builder("chatagent.intent.route.candidate_count")
                .register(meterRegistry)
                .record(Math.max(0, candidateCount));
    }

    /**
     * One task's typed route result. Both fields come from a fixed vocabulary: never a task ID,
     * node ID, node path or any user text.
     */
    public record RouteTaskOutcome(String outcome, String kind) {
    }

    /** One catalog-quality verdict per validated tree. */
    public void recordCatalogQuality(String result) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("chatagent.intent.catalog.quality", "result", tag(result)).increment();
    }

    /** One outcome plus latency per admin route preview, with no previewed text. */
    public void recordRoutePreview(String outcome, long latencyMs) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("chatagent.intent.route.preview.total", "outcome", tag(outcome))
                .increment();
        Timer.builder("chatagent.intent.route.preview.latency")
                .tags("outcome", tag(outcome))
                .register(meterRegistry)
                .record(Duration.ofMillis(Math.max(0L, latencyMs)));
    }

    private String tag(String value) {
        return StringUtils.hasText(value) ? value.trim() : "unknown";
    }
}
