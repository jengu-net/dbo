package cloud.jengu.dbo.harness;

import cloud.jengu.dbo.core.api.PutRequest;
import cloud.jengu.dbo.core.api.feed.FeedChunk;
import cloud.jengu.dbo.core.api.feed.FeedItem;
import cloud.jengu.dbo.postgres.PgChangeFeed;
import cloud.jengu.dbo.postgres.PgObjectStore;
import cloud.jengu.dbo.promises.DboPromises;
import cloud.jengu.dbo.promises.Proving;
import cloud.jengu.dbo.sync.Lanes;
import cloud.jengu.dbo.testmodel.GadgetModel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.postgresql.ds.PGSimpleDataSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A place has two lanes here: the one it hands its work home on, and its own, whose position is how far it has
 * taken the work it performs. The first never reads the work feed, so it never comes to a position; counted as a
 * reader that has read nothing, it held every event the feed ever kept — seven million in a lab's first six weeks.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class APlacesHandHomeLaneHoldsNoneOfTheFeedIT {

    private PgObjectStore store;
    private PgChangeFeed feed;

    @BeforeAll
    void up() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(SharedPostgres.urlFor("APlacesHandHomeLaneHoldsNoneOfTheFeedIT"));
        ds.setUser(SharedPostgres.get().getUsername());
        ds.setPassword(SharedPostgres.get().getPassword());
        store = new PgObjectStore(ds, GadgetModel.registrations());
        feed = new PgChangeFeed(ds, GadgetModel.DOMAIN);
    }

    @Test
    @DisplayName("a place's hand-home lane, with no position, holds none of the feed while the place takes its work "
            + "through its own lane; a place with no lane of its own yet still holds all of it")
    @Proving(DboPromises.FEED_A_PLACES_HAND_HOME_LANE_HOLDS_NONE_OF_THE_FEED)
    void aPlacesHandHomeLaneHoldsNoneOfTheFeed() {
        for (int i = 0; i < 40; i++) {
            store.put(PutRequest.create("Gadget", gadget(i)));
        }
        FeedChunk<FeedItem> all = feed.read(null, 1_000);
        assertEquals(40, all.items().size());
        String taken = feed.read(null, 35).nextCursor();
        Instant then = Instant.parse("2026-11-02T20:21:31Z");
        List<Lanes.Reading> readings = List.of(
                new Lanes.Reading("edge.lab-1", null, then),
                new Lanes.Reading("performed-at:edge.lab-1", taken, Instant.now()),
                new Lanes.Reading("edge.lab-2", null, then));

        List<Lanes.Reading> holding = Lanes.holdingTheWorkFeed(readings);
        assertEquals(List.of("performed-at:edge.lab-1", "edge.lab-2"),
                holding.stream().map(Lanes.Reading::peer).toList(),
                "not the place's hand-home lane alone left out");
        PgChangeFeed.Pruned held = feed.prune(readers(holding), 1_000_000);
        assertEquals(0, held.removed(), "a place with no lane of its own yet lost what it may still be handed");
        assertEquals("lane to edge.lab-2", held.heldBy().name());

        PgChangeFeed.Pruned pruned = feed.prune(readers(Lanes.holdingTheWorkFeed(readings.subList(0, 2))),
                1_000_000);
        assertEquals(34, pruned.removed(), "not what the place's own lane had taken");
        assertEquals("lane to performed-at:edge.lab-1", pruned.heldBy().name());
        assertEquals(5, feed.read(taken, 1_000).items().size(), "the place's own lane lost what it had not taken");
    }

    private static List<PgChangeFeed.Reader> readers(List<Lanes.Reading> readings) {
        return readings.stream().map(r -> new PgChangeFeed.Reader("lane to " + r.peer(), r.cursor(), r.since()))
                .toList();
    }

    private static byte[] gadget(int i) {
        return ("{\"serial\":\"h-%d\",\"vendor\":\"acme\",\"name\":\"gadget %d\",\"weightGrams\":%d}"
                .formatted(i, i, i)).getBytes(StandardCharsets.UTF_8);
    }
}
