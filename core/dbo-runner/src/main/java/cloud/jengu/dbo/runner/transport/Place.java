package cloud.jengu.dbo.runner.transport;

import cloud.jengu.dbo.core.api.feed.ChangeFeed;
import cloud.jengu.dbo.core.face.GrainCodec;

import java.util.Set;

/**
 * What a tenant replicates to a second place of itself, as the tenant serves
 * it: its two feeds, the types each may be read for, and the grain that
 * turns what it stores into what travels.
 *
 * <p><b>Bounded here, not by the asker.</b> A place reads the tenant's
 * definitions and the records it takes from upstream. What the tenant
 * authors travels as work and never on this feed, so a place asking for a
 * type it may not read is answered with nothing of it, whatever its
 * credential says. The one exception is what the tenant authorised of its
 * register, which a place acts on, and which has a feed of its own.
 *
 * @param records         the tenant's records feed
 * @param definitions     the tenant's definitions feed
 * @param readableRecords the record types a place may read: those the tenant takes from upstream
 * @param grain           what reassembles a type the tenant stores in parts, or null
 * @param declaration     the tenant's declaration as it is served now, or null when the
 *                        tenant cannot say one
 * @param fromTheFace     of the objects named, those the tenant took from its face root:
 *                        what a place with a face root of its own is not sent
 * @param trailOf         a participant's trail as the tenant takes it, or null for a
 *                        tenant that takes none
 * @param authorisation   what the tenant authorised of its register, the one record it
 *                        hands its places of all it authors, or null for a tenant that
 *                        hands none
 * @param madeBy          of the objects named, those the place named made itself and handed
 *                        home: what that place is never sent back on the records feed. Sent
 *                        back, its own record arrived as the tenant's copy, which the place
 *                        may not change
 */
public record Place(ChangeFeed records, ChangeFeed definitions, Set<String> readableRecords,
        GrainCodec grain, java.util.function.Supplier<String> declaration,
        java.util.function.Function<java.util.Collection<String>, Set<String>> fromTheFace,
        java.util.function.Function<String, Trail> trailOf,
        java.util.function.Function<String, Handover> workOf,
        ChangeFeed authorisation,
        java.util.function.BiFunction<String, java.util.Collection<String>, Set<String>> madeBy) {

    /** A tenant that keeps no account of which place made what. */
    public Place(ChangeFeed records, ChangeFeed definitions, Set<String> readableRecords,
            GrainCodec grain, java.util.function.Supplier<String> declaration,
            java.util.function.Function<java.util.Collection<String>, Set<String>> fromTheFace,
            java.util.function.Function<String, Trail> trailOf,
            java.util.function.Function<String, Handover> workOf,
            ChangeFeed authorisation) {
        this(records, definitions, readableRecords, grain, declaration, fromTheFace, trailOf, workOf,
                authorisation, null);
    }

    /** The same place, knowing which place made what it holds. */
    public Place madeBy(java.util.function.BiFunction<String, java.util.Collection<String>, Set<String>> made) {
        return new Place(records, definitions, readableRecords, grain, declaration, fromTheFace, trailOf, workOf,
                authorisation, made);
    }

    /** A tenant that hands its places no authorisation. */
    public Place(ChangeFeed records, ChangeFeed definitions, Set<String> readableRecords,
            GrainCodec grain, java.util.function.Supplier<String> declaration,
            java.util.function.Function<java.util.Collection<String>, Set<String>> fromTheFace,
            java.util.function.Function<String, Trail> trailOf,
            java.util.function.Function<String, Handover> workOf) {
        this(records, definitions, readableRecords, grain, declaration, fromTheFace, trailOf,
                workOf, null);
    }

    /** A tenant that takes no work from its places. */
    public Place(ChangeFeed records, ChangeFeed definitions, Set<String> readableRecords,
            GrainCodec grain, java.util.function.Supplier<String> declaration,
            java.util.function.Function<java.util.Collection<String>, Set<String>> fromTheFace,
            java.util.function.Function<String, Trail> trailOf) {
        this(records, definitions, readableRecords, grain, declaration, fromTheFace, trailOf,
                null);
    }

    /** A place whose trail the tenant does not take. */
    public Place(ChangeFeed records, ChangeFeed definitions, Set<String> readableRecords,
            GrainCodec grain, java.util.function.Supplier<String> declaration,
            java.util.function.Function<java.util.Collection<String>, Set<String>> fromTheFace) {
        this(records, definitions, readableRecords, grain, declaration, fromTheFace, null);
    }

    /** A place whose declaration is not handed out: it is read for content alone. */
    public Place(ChangeFeed records, ChangeFeed definitions, Set<String> readableRecords,
            GrainCodec grain) {
        this(records, definitions, readableRecords, grain, () -> null, ids -> Set.of());
    }

    /** The records feed, by name on the wire. */
    public static final String RECORDS = "records";
    /** The definitions feed, by name on the wire. */
    public static final String DEFINITIONS = "definitions";
    /** The authorisation feed, by name on the wire. */
    public static final String AUTHORISATION = "authorisation";

    public Place {
        readableRecords = Set.copyOf(readableRecords);
        madeBy = madeBy == null ? (place, ids) -> Set.of() : madeBy;
    }

    /**
     * The name a participant's position is kept under, in the feed it reads.
     * One per participant and feed: a place is the participant, and two of
     * them never share a position.
     */
    public static String consumerOf(String participant, String domain) {
        return "place." + participant + "." + domain;
    }
}
