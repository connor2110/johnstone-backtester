package johnstone.exchange;

import java.util.Objects;

/**
 * The simulated exchange's settings (DESIGN.md 4).
 *
 * @param latencyMs                    added to every submit and cancel (default 200; 0 to compare with
 *                                     scripts that had none)
 * @param defaultInPlayDelaySec        the delay of an in-play order when the market's bet delay is unknown (5)
 * @param minStakePence                smaller orders are rejected at submit (100)
 * @param commissionBps                on a market's net winnings, per strategy (200 = 2%)
 * @param cancelRestingOnInPlaySuspend an in-play suspension cancels every resting order (true)
 * @param queue                        the resting-order fill model (NOTE)
 * @param ltpFill                      the slips of the LTP fill model, on a source with no book (1, 1)
 */
public record ExchangeConfig(long latencyMs, int defaultInPlayDelaySec, long minStakePence, int commissionBps,
                             boolean cancelRestingOnInPlaySuspend, GapPolicy gapPolicy,
                             UnsettledPolicy unsettledPolicy, QueueConfig queue, LtpFillConfig ltpFill) {
    public ExchangeConfig {
        if (latencyMs < 0 || defaultInPlayDelaySec < 0 || minStakePence < 0 || commissionBps < 0) {
            throw new IllegalArgumentException("exchange settings must not be negative");
        }
        Objects.requireNonNull(gapPolicy, "gapPolicy");
        Objects.requireNonNull(unsettledPolicy, "unsettledPolicy");
        Objects.requireNonNull(queue, "queue");
        Objects.requireNonNull(ltpFill, "ltpFill");
    }

    public static ExchangeConfig defaults() {
        return new ExchangeConfig(200, 5, 100, 200, true, GapPolicy.CANCEL, UnsettledPolicy.SETTLE_IF_FLAT,
                QueueConfig.note(), LtpFillConfig.defaults());
    }

    public ExchangeConfig withLatencyMs(long ms) {
        return new ExchangeConfig(ms, defaultInPlayDelaySec, minStakePence, commissionBps,
                cancelRestingOnInPlaySuspend, gapPolicy, unsettledPolicy, queue, ltpFill);
    }

    public ExchangeConfig withGapPolicy(GapPolicy p) {
        return new ExchangeConfig(latencyMs, defaultInPlayDelaySec, minStakePence, commissionBps,
                cancelRestingOnInPlaySuspend, p, unsettledPolicy, queue, ltpFill);
    }

    public ExchangeConfig withUnsettledPolicy(UnsettledPolicy p) {
        return new ExchangeConfig(latencyMs, defaultInPlayDelaySec, minStakePence, commissionBps,
                cancelRestingOnInPlaySuspend, gapPolicy, p, queue, ltpFill);
    }

    public ExchangeConfig withQueue(QueueConfig q) {
        return new ExchangeConfig(latencyMs, defaultInPlayDelaySec, minStakePence, commissionBps,
                cancelRestingOnInPlaySuspend, gapPolicy, unsettledPolicy, q, ltpFill);
    }

    public ExchangeConfig withCancelRestingOnInPlaySuspend(boolean b) {
        return new ExchangeConfig(latencyMs, defaultInPlayDelaySec, minStakePence, commissionBps, b, gapPolicy,
                unsettledPolicy, queue, ltpFill);
    }

    public ExchangeConfig withLtpFill(LtpFillConfig l) {
        return new ExchangeConfig(latencyMs, defaultInPlayDelaySec, minStakePence, commissionBps,
                cancelRestingOnInPlaySuspend, gapPolicy, unsettledPolicy, queue, l);
    }
}
