package johnstone.exchange;

import java.util.Objects;

/**
 * The resting-order fill model (DESIGN.md 4.3). The defaults are the NOTE preset (named after the
 * design note the model comes from); each
 * switch exists so a result can be shown under a harsher and a kinder model.
 *
 * <p>What the presets assume (the names are kept for the golden figures and the command line, but
 * read them as below). Under {@link CancellationCredit#NONE} (NOTE, HARSH) the queue ahead falls
 * only by prints: every pound that leaves the level without trading is assumed to have been behind
 * us, so the queue ahead can exceed the size now on the level, which is unphysical. {@link
 * CancellationCredit#CAP_AT_LEVEL} (KIND) is the standard pessimistic-leaning bound: cancellations
 * are assumed ahead of us only as far as the level proves (the queue cannot be longer than the
 * level). KIND is therefore not a true optimistic bound; spreading cancellations over the queue
 * would fill sooner still.
 *
 * @param tapeDivisor        tape volume per real pound: the tape counts both stakes, so 2
 * @param credit             whether a shrinking level without a print moves the order up
 * @param fillOnTradeThrough a print strictly through the order's price clears its queue and fills it
 * @param fillOnCross        the opposite side reaching the order's price fills it
 * @param partialFills       false: an order fills only when its whole remainder can
 */
public record QueueConfig(int tapeDivisor, CancellationCredit credit, boolean fillOnTradeThrough, boolean fillOnCross,
                          boolean partialFills) {
    public QueueConfig {
        if (tapeDivisor < 1) {
            throw new IllegalArgumentException("tapeDivisor must be >= 1");
        }
        Objects.requireNonNull(credit, "credit");
    }

    /**
     * The NOTE preset: tape halved, no cancellation credit (the queue ahead may exceed the
     * level), fills on trade-through and on cross.
     */
    public static QueueConfig note() {
        return new QueueConfig(2, CancellationCredit.NONE, true, true, true);
    }

    /** The queue must trade off twice over ({@code tapeDivisor} 4), and crossing does not fill. */
    public static QueueConfig harsh() {
        return new QueueConfig(4, CancellationCredit.NONE, true, false, true);
    }

    /**
     * As NOTE, with the queue ahead capped at the level ({@code CAP_AT_LEVEL}): cancellations are
     * ahead of us only as far as the level proves.
     */
    public static QueueConfig kind() {
        return new QueueConfig(2, CancellationCredit.CAP_AT_LEVEL, true, true, true);
    }
}
