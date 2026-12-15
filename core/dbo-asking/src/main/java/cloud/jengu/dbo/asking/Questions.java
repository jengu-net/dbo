package cloud.jengu.dbo.asking;

import cloud.jengu.dbo.core.api.StoredObject;
import cloud.jengu.dbo.work.Awaits;

import java.time.Instant;
import java.util.stream.Stream;

/**
 * The questions, said once, so that answering them from inside the deployment
 * and from across a network are two implementations of one vocabulary.
 *
 * <p>That is the whole claim: a lifecycle callback and a product in another
 * building write the same code, and neither can tell which binding it holds.
 * A vocabulary declared as a class could not deliver it — the second binding
 * would be a second vocabulary that looked similar, and looking similar is
 * what drifts.
 *
 * <p>Nothing here mentions a tenant. One instance is one tenant, so a
 * fleet-wide view holds several and asks each, which is a walk rather than a
 * join and is slower on purpose.
 */
public interface Questions {

    /** What this tenant has been asked to do, and what became of it. */
    Work work();

    /** The records themselves, of one type. */
    Records records(String type);

    /** What was done here, and by whom. */
    Trail trail();

    /**
     * The same vocabulary, with somebody watching what is asked of it.
     *
     * <p>Off until this is called, and what the watcher sees is the shape of
     * a question rather than the question.
     */
    Questions watching(Watching watching);

    /** Runs, narrowed by something the answerer can narrow by. */
    interface Work {

        /** Everything not finished with. */
        Work open();

        /**
         * Who owes the next act: the owner of a claimed run, a machine, a
         * person, or nothing. {@link Awaits#PERSON} is the list an operator
         * opens — ready, and open to people alone.
         */
        Work awaiting(Awaits who);

        /** Of one step, by the code whoever performs it declared. */
        Work ofStep(String step);

        /** Where the work happened. */
        Work inScope(String scope);

        /** What one executor is named on. */
        Work by(String executor);

        /** Everything filed under one correlation. */
        Work correlated(String correlation);

        /**
         * What one holder has been given: the work whoever opened it named as
         * held by them — a device it is done at, a person, a team — by
         * reference, such as {@code Device/<id>}.
         */
        Work ownedBy(String owner);

        /** Runs started under no other: the top of each piece of work. */
        Work roots();

        /** The runs started under one, named by its id. */
        Work childrenOf(String id);

        /** The one run minted under this key. */
        Work key(String key);

        /** The run that moved last, first. */
        Work newestMovedFirst();

        /**
         * One page of the answer: at most {@code size}, from where
         * {@code cursor} left off, or from the start for null.
         */
        Page page(int size, String cursor);

        /**
         * The answer, walked as it is produced. Close it.
         *
         * <p>{@link Ongoing} rather than a {@code Run}: what a rendering of a
         * run carries is what a screen asks about, and a binding that handed
         * back the whole shape with most of it null would leave a caller
         * unable to tell an empty field from one the wire does not carry.
         * Whoever needs the rest of a run asks the store for it by id.
         */
        Stream<Ongoing> stream();

        /** How many, without fetching them. */
        long count();
    }

    /**
     * A page of runs, and where the next one starts.
     *
     * @param next the cursor for the page after this one, or null when this
     *             one is the last
     */
    record Page(java.util.List<Ongoing> runs, String next) {

        public Page {
            runs = java.util.List.copyOf(runs);
        }
    }

    /** Records of one type, narrowed the same way. */
    interface Records {

        /** Those carrying this value at this path. */
        Records where(String path, String value);

        /** Those carrying this coded value at this path. */
        Records whereCoded(String path, String system, String code);

        /** Those NOT carrying it. */
        Records whereNot(String path, String value);

        /** Most recently changed first. */
        Records newestFirst();

        /** Bring the referenced records along. Declared and not built. */
        Records including(String reference);

        /** Those pointed at by something else. Declared and not built. */
        Records havingAny(String type, String reference);

        /** The answer, walked as it is produced. Close it. */
        Stream<StoredObject> stream();

        /** How many, without fetching them. */
        long count();
    }

    /** The trail, narrowed by the questions somebody asks of it. */
    interface Trail {

        /** What happened to one record. */
        Trail about(String type, String id);

        /** What one actor did. */
        Trail by(String actor);

        /** What happened under one run. */
        Trail underRun(String run);

        /** One kind of act. */
        Trail of(String interaction);

        /** Which site it happened on. */
        Trail at(String site);

        /** Since when. */
        Trail since(Instant when);

        /** What people did, themselves or through a process acting for them. */
        Trail byAPerson();

        /**
         * The newest entry first: a trail is read from now backwards, and a page of the newest is the first
         * thing anybody looking at one asks for.
         */
        Trail newestFirst();

        /** One page of the answer, from where the cursor left off. */
        Entries page(int size, String cursor);

        /** The answer, walked as it is produced. Close it. */
        Stream<StoredObject> stream();

        /** How many, without fetching them. */
        long count();
    }

    /**
     * A page of a trail.
     *
     * @param entries the entries, in the order asked
     * @param next    the cursor for the next page, or null where this was the last
     */
    record Entries(java.util.List<StoredObject> entries, String next) {

        public Entries {
            entries = java.util.List.copyOf(entries);
        }
    }
}
