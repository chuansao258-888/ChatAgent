package com.yulong.chatagent.intent.application;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Operational intent settings that a deployment may legitimately tune.
 *
 * <p>Route decision values are deliberately absent: input budget, output bound and ambiguity
 * cardinality are code-level contracts on {@link IntentNodeRouteBinder}, not operational knobs.</p>
 */
@Component
@ConfigurationProperties(prefix = "chatagent.intent")
@Data
public class IntentOperationalProperties {

    private int recentContextTurns = 4;
    private int recentContextMaxChars = 4000;
    private int maxClarificationAttempts = 2;

    public int boundedRecentContextTurns() {
        return Math.max(recentContextTurns, 0);
    }

    public int boundedRecentContextMaxChars() {
        return Math.max(recentContextMaxChars, 0);
    }

    public int boundedMaxClarificationAttempts() {
        return Math.max(maxClarificationAttempts, 1);
    }
}
