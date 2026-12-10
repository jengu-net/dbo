package cloud.jengu.dbo.tenant;

import cloud.jengu.dbo.auth.Scopes;
import cloud.jengu.dbo.runner.transport.Calls;
import cloud.jengu.dbo.tenant.api.RegisterStanding;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * What every call passes at a place before anything answers it (decision 014): its kind is a step the tenant declares
 * answered live, the person asking may take that step, the register agrees to what the step serves, and the call is
 * asked only through the step's slots, and they have not asked it too often; what comes back is cut to the fields the
 * step declares its answer carries.
 *
 * <p>Read on the spot, each call: a declaration changed or a row withdrawn holds at the next call, at a place as at
 * its origin, from the copy of the register the place holds while its line is down.
 */
final class CallMembrane {

    private final Supplier<TenantSpec> declared;
    private final Supplier<RegisterStanding.Standing> standing;
    private final CallRate rate;

    /**
     * @param declared the tenant's declaration as the place holds it now
     * @param standing what stands of the tenant's register at the place now
     */
    CallMembrane(Supplier<TenantSpec> declared, Supplier<RegisterStanding.Standing> standing) {
        this(declared, standing, new CallRate());
    }

    /** @param rate how often each person may ask each kind, counted at the place across its lines */
    CallMembrane(Supplier<TenantSpec> declared, Supplier<RegisterStanding.Standing> standing, CallRate rate) {
        this.declared = declared;
        this.standing = standing;
        this.rate = rate;
    }

    /**
     * Each answerer behind the membrane. None is left out for a kind not declared now: the declaration is read at
     * each call, so one declared later is answered then, and one withdrawn is refused at its next call.
     */
    List<Calls.Answerer> around(Collection<Calls.Answerer> answerers) {
        return answerers.stream().<Calls.Answerer>map(this::around).toList();
    }

    /** One answerer behind the membrane. */
    Calls.Answerer around(Calls.Answerer answerer) {
        return new Calls.Answerer() {
            @Override
            public String kind() {
                return answerer.kind();
            }

            @Override
            public Map<String, Object> answer(Calls.Asker asker, Map<String, Object> slots) {
                return passed(answerer, asker, slots).fields();
            }

            @Override
            public Calls.Answer answered(Calls.Asker asker, Map<String, Object> slots) {
                return passed(answerer, asker, slots);
            }
        };
    }

    private Calls.Answer passed(Calls.Answerer answerer, Calls.Asker asker, Map<String, Object> slots) {
        String kind = answerer.kind();
        // Counted first, whatever the checks below say, so asking again and again is held whether it is answered.
        if (!rate.admits(asker.subject(), kind)) {
            throw new Calls.Refused(asker.person() + " asked '" + kind + "' more than " + CallRate.PER_MINUTE
                    + " times in a minute");
        }
        TenantSpec.Step step = live(kind).orElseThrow(() -> new Calls.Refused(
                "'" + kind + "' is not a step this tenant answers live"));
        if (!Scopes.coversStep(asker.scopes(), kind)) {
            throw new Calls.Refused(asker.person() + " may not take '" + kind + "'");
        }
        RegisterStanding.Standing now = standing.get();
        if (now == null || !now.steps().contains(kind)) {
            throw new Calls.Refused("the register does not agree to what '" + kind + "' serves");
        }
        for (String slot : slots.keySet()) {
            if (!step.slots().containsKey(slot)) {
                throw new Calls.Refused("'" + kind + "' is not asked with '" + slot + "'");
            }
        }
        Calls.Answer answered = answerer.answered(asker, slots);
        Map<String, Object> carried = new LinkedHashMap<>();
        for (String field : step.live().answers()) {
            if (answered != null && answered.fields().containsKey(field)) {
                carried.put(field, answered.fields().get(field));
            }
        }
        return new Calls.Answer(carried, answered == null ? null : answered.subject(),
                answered == null ? null : answered.matched());
    }

    private Optional<TenantSpec.Step> live(String kind) {
        TenantSpec spec = declared.get();
        return spec == null ? Optional.empty() : spec.steps().stream()
                .filter(step -> step.code().equals(kind) && step.answeredLive()).findFirst();
    }
}
