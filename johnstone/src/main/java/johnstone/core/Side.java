package johnstone.core;

/** The side of a bet. A stake is always the backer's stake, for lays too. */
public enum Side {
    BACK,
    LAY;

    public Side opposite() {
        return this == BACK ? LAY : BACK;
    }
}
