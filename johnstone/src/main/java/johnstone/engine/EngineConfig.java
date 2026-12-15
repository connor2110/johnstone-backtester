package johnstone.engine;

import java.util.Objects;
import johnstone.data.MarketCursor;
import johnstone.exchange.ExchangeConfig;

/**
 * Engine settings.
 *
 * @param bridgeGapMs a segment boundary is not a coverage hole when the next file opened within
 *                    this long of the last record's receive time (quirk 7)
 * @param exchange    the simulated exchange's settings
 */
public record EngineConfig(long bridgeGapMs, ExchangeConfig exchange) {
    public EngineConfig {
        if (bridgeGapMs < 0) {
            throw new IllegalArgumentException("bridgeGapMs must be >= 0");
        }
        Objects.requireNonNull(exchange, "exchange");
    }

    /** The default exchange. */
    public EngineConfig(long bridgeGapMs) {
        this(bridgeGapMs, ExchangeConfig.defaults());
    }

    public static EngineConfig defaults() {
        return new EngineConfig(MarketCursor.DEFAULT_BRIDGE_GAP_MS);
    }

    public EngineConfig withExchange(ExchangeConfig e) {
        return new EngineConfig(bridgeGapMs, e);
    }
}
