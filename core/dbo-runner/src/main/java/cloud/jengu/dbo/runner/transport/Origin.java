package cloud.jengu.dbo.runner.transport;

import cloud.jengu.dbo.core.api.feed.ChangeFeed;

/**
 * A tenant elsewhere, as a second place of it reads it: its declaration, its
 * two feeds and what it authorised, over whatever link reaches it.
 *
 * <p>Registered by whoever holds that link with synchronisation on, and
 * withdrawn when it is turned off or the link is let go. While one is
 * registered the place reads its origin; while none is, it serves what it
 * holds.
 */
public interface Origin {

    /** The tenant's code, which is the place's own. */
    String tenant();

    /**
     * The tenant's declaration as it is served now.
     *
     * @throws cloud.jengu.dbo.core.api.StoreUnreachableException when the link
     *         is down, which a place answers by serving the one it kept
     */
    String declaration();

    /** The tenant's records feed, read from where this place stands. */
    ChangeFeed records();

    /** The tenant's definitions feed, read from where this place stands. */
    ChangeFeed definitions();

    /**
     * The same definitions without what the tenant took from its face root,
     * for a place that takes its face from a root of its own. It shares the
     * position of {@link #definitions()}; a place reads one of the two.
     */
    ChangeFeed definitionsWithoutTheFace();

    /**
     * Where this place hands its own trail, or null when the link carries
     * none: the place then keeps its trail to itself.
     */
    default Trail trail() {
        return null;
    }

    /** Where this place hands the work it did, or null for a link that carries none. */
    default Handover work() {
        return null;
    }

    /**
     * What the tenant authorised of its register, read from where this place
     * stands, or null for a link that carries none.
     */
    default ChangeFeed authorisation() {
        return null;
    }

    /**
     * The place's line for calls from the tenant (decision 014), or null for a link that carries none: a request of
     * its own beside the lane's, held open by the place.
     */
    default Calls calls() {
        return null;
    }
}
