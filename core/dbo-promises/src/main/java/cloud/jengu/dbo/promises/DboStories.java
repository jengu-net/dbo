package cloud.jengu.dbo.promises;

import cloud.jengu.promise.Catalogue;
import cloud.jengu.promise.Promise;
import cloud.jengu.promise.Story;

import java.util.List;

/**
 * The store's user stories, as constants beside the promises they rest on.
 *
 * <p>A story is a scene told from the builder's side, and its joins — the
 * promises each leg of the journey depends on — are declared here rather
 * than written into the story by hand. So a story cannot cite a promise that
 * does not exist (it would not compile), cannot claim a leg nothing promises,
 * and reads unproven while every leg it rests on is only planned: coverage
 * is the fold of its promises' statuses, exactly as a feature's is. The
 * markdown at {@code docs/arc42-003-context/user-stories/<code>.md} tells
 * the scene; its joins table is projected from this constant.
 *
 * <p>A story claims no evidence. What it declares is what it leans on; what
 * is proven is what the promises' own citations say.
 */
@Catalogue(namespace = "US-DBO")
public enum DboStories implements Story {

    WORK_ROUNDTRIP("Work leaves the tenant that authored it and comes back: a step declared "
            + "by whoever performs it, a task authored on the surface, claimed over a lane by "
            + "one shared service that reads a payload only when it has to.",
            List.of(
                    // A step is declared by whoever performs it, and arrives
                    // in a tenant nobody installed it in.
                    DboPromises.PROC_STEP_DECLARES_ITSELF,
                    DboPromises.PROC_STEP_DECLARES_ITS_SLOTS,
                    DboPromises.PROC_MILESTONES_ARE_DECLARED,
                    DboPromises.PROC_STEPS_ARRIVE_BY_INTRODUCTION,
                    DboPromises.PROC_ONE_ID_ONE_DEFINITION,
                    DboPromises.PROC_INTRODUCTION_GRANTS_NOTHING,
                    // Work is authored on the tenant's own surface, never on
                    // the lane, and becomes a record.
                    DboPromises.PROC_WORK_IS_AUTHORED_ON_THE_SURFACE,
                    DboPromises.PROC_TASK_CARRIES_THE_INPUTS,
                    DboPromises.PROC_TASK_SAYS_WHERE_THE_WORK_IS,
                    DboPromises.PROC_RUN_INPUTS_FILL_THE_SLOTS,
                    DboPromises.PROC_RUN_HAS_A_RECORD,
                    DboPromises.PROC_RUN_KINDS,
                    DboPromises.PROC_STEP_SHAPE_VALIDATION,
                    DboPromises.PROC_CONTENT_CHANGES_INSIDE_WORK,
                    // One service holds a lane per tenant and cannot tell
                    // where the store is.
                    DboPromises.PROC_A_HOST_HOLDS_A_LANE_WHEREVER_IT_IS,
                    DboPromises.PROC_LANE_IS_A_TENANT_SERVICE,
                    DboPromises.PROC_STEP_SERVICE_EMBEDDABLE,
                    // And a step service can be a bundle of the application's
                    // own, in the framework the application owns.
                    DboPromises.CONT_A_HOST_MAY_OWN_THE_CONTAINER,
                    DboPromises.PROC_A_LANE_OVER_THE_STREAM,
                    // And whether a worker is there is the application's to
                    // hear: a heartbeat, a listener per step, a silence it
                    // chose, and a note it asks for as work.
                    DboPromises.PROC_A_HEARTBEAT_IS_A_LANE_VERB,
                    DboPromises.PROC_HEARTBEAT_STATISTICS_ARE_OPAQUE_AND_BOUNDED,
                    DboPromises.PROC_THE_RUNNER_REPORTS_ITS_COUNTS_IN_ITS_HEARTBEAT,
                    DboPromises.PROC_A_CONTACT_LISTENER_IS_OPTIONAL_PER_STEP,
                    DboPromises.PROC_A_CONTACT_LISTENER_DECLARES_ITS_SILENCE,
                    DboPromises.PROC_A_NODE_START_RESETS_CONTACT,
                    DboPromises.PROC_CONTACT_IS_RECORDED_ONLY_THROUGH_WORK,
                    // A router seals past itself only to what it still routes.
                    DboPromises.PROC_A_DROPPED_ROUTEE_IS_NOT_SEALED_TO,
                    // And the stream rides whatever carries it.
                    DboPromises.PROC_A_STREAM_RIDES_ANY_CARRIER,
                    DboPromises.WF_POSTGRES_SUBSTRATE,
                    DboPromises.WF_TWO_PLANES,
                    DboPromises.WF_CONTENT_FREE_PLATFORM_PLANE,
                    // What it may take is the intersection of its credential
                    // and what the step admits.
                    DboPromises.PROC_CLAIM_IS_THE_INTERSECTION,
                    DboPromises.PROC_ENTITLEMENT_IS_DECLARED_NOT_DEFAULTED,
                    DboPromises.PROC_EXECUTOR_DECLARES_ITSELF,
                    DboPromises.PROC_EXECUTOR_RESOLUTION_IS_DETERMINISTIC,
                    DboPromises.PROC_A_STEP_GRANTS_THE_RIGHT_TO_OVERRIDE,
                    DboPromises.PROC_AUTOMATION_IS_DECLARED,
                    DboPromises.PROC_AUTOMATION_TAKES_ONLY_WHAT_ITS_STEP_ADMITS,
                    DboPromises.PROC_FALL_THROUGH_IS_COUNTABLE,
                    // And what automation may not take, a person takes as the
                    // role they hold.
                    DboPromises.PROC_A_PERSON_CLAIMS_AS_A_PRACTITIONER_ROLE,
                    DboPromises.PROC_WHO_OWES_THE_NEXT_ACT_IS_DERIVED,
                    DboPromises.PROC_MANDATORY_STEPS_CLASSIFY_INCIDENTS,
                    // Performing it, and saying so honestly.
                    DboPromises.PROC_INPUTS_ARRIVE_WITH_THE_WORK,
                    DboPromises.PROC_PROGRESS_NAMES_THE_MILESTONE,
                    DboPromises.PROC_A_RUN_KEEPS_STATUS_CLAIMANT_AND_ELIGIBILITY_APART,
                    DboPromises.PROC_RUN_NAMES_WHAT_RAN_IT,
                    DboPromises.PROC_RUN_NAMES_THE_STEP_VERSION,
                    DboPromises.PROC_RUN_TALLY_AND_ITEM_OUTCOMES,
                    DboPromises.PROC_REPORT_THROUGH_DECLARED_ACTIONS,
                    DboPromises.PROC_FAILURE_IS_RELEASED,
                    DboPromises.PROC_DONE_MEANS_DONE,
                    DboPromises.PROC_REFUSED_IS_NOT_UNANSWERED,
                    DboPromises.PROC_ESCALATION_BY_FAILURE_CLASS,
                    DboPromises.PROC_CLOSE_BY_RE_EVALUATION,
                    DboPromises.PROC_A_RUN_NAMES_WHAT_IT_PRODUCED,
                    DboPromises.PROC_A_RUN_ANSWERS_ITS_INITIATOR,
                    DboPromises.PROC_A_RESULT_IS_WRITTEN_BY_THE_TENANT,
                    DboPromises.PROC_A_REFUSED_RESULT_ENDS_THE_RUN,
                    // A person holding a run gives its result as a participant
                    // does, and corrects it where the tenant will not hold it.
                    DboPromises.PROC_A_PERSON_GIVES_THE_RESULT_OF_A_RUN_THEY_HOLD,
                    // Carried without being read, and the trail telling the
                    // two apart afterwards.
                    DboPromises.PROC_WORK_TRAVELS_SEALED,
                    DboPromises.PROC_A_PARTICIPANT_OFFERS_ITS_KEY_AT_ENROLMENT,
                    DboPromises.PROC_THE_ROUTER_HOLDS_THE_CLAIM,
                    DboPromises.PROC_RUN_ENVELOPE_DISCLOSES_STATE_NOT_SUBJECT,
                    DboPromises.PROC_CORRELATION_TRAVELS_OPAQUE,
                    DboPromises.PROC_TRACE_RIDES_THE_LANE,
                    DboPromises.PROC_TRACE_JOIN,
                    DboPromises.POL_TRAVEL_AND_ACCESS_ARE_DIFFERENT_ENTRIES,
                    DboPromises.POL_A_RUNS_TRAIL_IS_CHAINED_FROM_THE_TASK,
                    DboPromises.WF_HOPS_AUDITED,
                    // Fitted here rather than left in no story: what the run reaches, what
                    // wakes a runner, and what a fault leaves behind.
                    DboPromises.PROC_A_RUN_ANSWERS_ONLY_FOR_ITS_INPUTS,
                    // And a record written for one department reaches only the
                    // people there, on the records surface or through a run.
                    DboPromises.AUTH_A_HELD_RECORD_IS_READ_ONLY_AT_ITS_ORGANISATION,
                    DboPromises.AUTH_A_HELD_RECORD_OUT_OF_REACH_ANSWERS_AS_ABSENT,
                    DboPromises.AUTH_WHAT_HOLDS_A_RECORD_IS_CHANGED_ONLY_THERE_AND_ON_THE_TRAIL,
                    DboPromises.AUTH_A_WORKER_READS_A_HELD_RECORD_ONLY_WHERE_ITS_STEP_SAYS,
                    DboPromises.PROC_A_RUN_CONTEXT_ENDS_WITH_ITS_RUN,
                    DboPromises.PROC_A_RUN_CONTEXT_IS_ITS_PERFORMERS,
                    DboPromises.PROC_A_WAKE_UP_IS_NOT_HOW_WORK_ARRIVES,
                    DboPromises.PROC_A_FAULT_THE_CALLER_IS_NOT_TOLD_IS_STILL_RECORDED,
                    DboPromises.PROC_CATALOGUE_IN_STORE,
                    DboPromises.PROC_DOMAIN_CODE_FILTER,
                    DboPromises.PROC_ONE_PARENT_NEVER_ACROSS_A_BOUNDARY,
                    DboPromises.PROC_IDENTITY_IS_REASSEMBLED_AT_THE_TENANT,
                    DboPromises.PROC_AUTOMATION_IS_A_DECLARED_SWITCH,
                    DboPromises.WF_PLATFORM_COORDINATED_HOPS
            )),

    BUILT_OR_PLANNED("A builder deciding whether to build on this store asks what it "
            + "actually does, and tells what is carried by a test from what is only "
            + "intended — from one table generated out of the model rather than typed "
            + "beside it.",
            List.of(
                    // What is promised is a constant, and its code is the
                    // constant's name.
                    cloud.jengu.promise.ToolsetPromises.NAME_IS_THE_CODE,
                    cloud.jengu.promise.ToolsetPromises.GAP_IS_FIRST_CLASS,
                    cloud.jengu.promise.ToolsetPromises.REGISTERED_AT_COMPILE_TIME,
                    cloud.jengu.promise.ToolsetPromises.CATALOGUE_READ_WHOLE,
                    cloud.jengu.promise.ToolsetPromises.AREAS_MERGE_BY_CODE,
                    // What is proven is what a test says, and the index of
                    // citations is built by the compile that owns them.
                    cloud.jengu.promise.ToolsetPromises.CITATION_IS_TYPED,
                    cloud.jengu.promise.ToolsetPromises.PROOFS_INDEXED_AT_COMPILE_TIME,
                    cloud.jengu.promise.ToolsetPromises.STATUS_IS_DERIVED,
                    cloud.jengu.promise.ToolsetPromises.COVERAGE_IS_A_FOLD,
                    cloud.jengu.promise.ToolsetPromises.DOWN_LINKS_ONLY,
                    DboPromises.PRM_A_STORY_IS_CITED_NOT_CLAIMED,
                    // And the page she reads is projected from the model.
                    DboPromises.PRM_PROJECTION_IS_GENERATED,
                    DboPromises.PRM_COVERAGE_ON_THE_RESULTS_PAGE)),

    FLEET_HEALTH("An operator reads a whole deployment from outside every container — what "
            + "each node serves and knows how to do, who is present, whom each participant "
            + "routes — the application hears who is in contact, and the operator steers it "
            + "through the same door a participant would use.",
            List.of(
                    // What a node will say about itself, under the
                    // deployment's own token rather than a tenant's.
                    DboPromises.OPS_RUNTIME_SAYS_WHAT_IT_SERVES,
                    DboPromises.PROC_A_NODE_ANSWERS_ITS_CATALOGUE,
                    DboPromises.PROC_NETWORK_MAP,
                    // One process outside every container, reading and acting.
                    DboPromises.OPS_FLEET_IS_READ_FROM_OUTSIDE,
                    DboPromises.OPS_FLEET_IS_ACTED_ON_THROUGH_THE_LANE,
                    // Who is out there, derived rather than declared.
                    DboPromises.PROC_THE_RUNNER_REPORTS_ITS_COUNTS_IN_ITS_HEARTBEAT,
                    DboPromises.PROC_PRESENCE_IS_DERIVED,
                    DboPromises.PROC_A_TRACKABLE_MAY_ROUTE_OTHERS,
                    DboPromises.PROC_A_ROUTED_TREE_TRAVELS_AS_A_LANE_VERB,
                    DboPromises.PROC_A_DROPPED_ROUTEE_IS_NOT_SEALED_TO,
                    // Who the application hears, which is its own question.
                    DboPromises.PROC_A_HEARTBEAT_IS_A_LANE_VERB,
                    DboPromises.PROC_A_CONTACT_LISTENER_IS_OPTIONAL_PER_STEP,
                    DboPromises.PROC_A_CONTACT_LISTENER_DECLARES_ITS_SILENCE,
                    // Trends, which are a different question from state.
                    DboPromises.PROC_NUMBERS_LEAVE_AS_LABELS_NEVER_AS_TEXT,
                    DboPromises.PROC_REPORTING_RUNS_WHERE_NOTHING_COLLECTS,
                    DboPromises.OPS_NUMBERS_LEAVE_THE_NODE,
                    // And undoing a judgement, which is its own authority.
                    DboPromises.PROC_SUPERVISION_IS_ITS_OWN_ENTITLEMENT,
                    DboPromises.PROC_CLOSED_CAN_BE_REOPENED,
                    DboPromises.TEN_A_PARTNER_MANAGES_TENANTS,
                    // Fitted here rather than left in no story: what an operator reads and
                    // steers about the declarations themselves.
                    DboPromises.TEN_SERVED_FROM_WHAT_WAS_APPLIED,
                    DboPromises.TEN_A_REFUSED_DECLARATION_IS_SAID_ONCE,
                    DboPromises.TEN_A_STALE_INDEX_IS_REMEMBERED_UNTIL_IT_IS_REBUILT,
                    DboPromises.TEN_AN_ACTIVITY_DECLARES_WHERE_IT_APPLIES,
                    DboPromises.TEN_A_DECLARED_SET_IS_APPLIED_AS_ONE_PASS,
                    DboPromises.TEN_APPLYING_IS_ASKED_FOR_AND_RECORDED,
                    DboPromises.TEN_A_CHANGE_IS_NOT_A_RETRACTION,
                    DboPromises.TEN_A_REDECLARATION_IS_NOTICED,
                    DboPromises.TEN_A_SLOW_BRING_UP_HOLDS_UP_ONLY_ITSELF,
                    DboPromises.TEN_A_DECLARATION_IS_A_RECORD,
                    DboPromises.TEN_A_DECLARATION_NAMES_ITS_REFERENT,
                    DboPromises.TEN_A_CHANGE_CAN_BE_CLASSIFIED_WITHOUT_APPLYING,
                    DboPromises.TEN_FAIRNESS_QUOTAS,
                    DboPromises.PROC_CONFIG_WITHDRAWAL_IS_DECLARED,
                    DboPromises.PROC_CONFIG_READ_FROM_A_SOURCE,
                    DboPromises.PROC_CONFIG_APPLIES_AS_A_SWEEP,
                    DboPromises.SCAL_DURABLE_ASSIGNMENT,
                    DboPromises.SCAL_SINGLE_WRITER_TENANT,
                    DboPromises.SCAL_TRANSPARENT_ROUTING,
                    DboPromises.SCAL_TWO_HOP_LOCALITY,
                    DboPromises.SCAL_NO_SHARED_STATE_BROKER,
                    DboPromises.OPS_MIGRATION_AS_DEPLOYMENT
            )),

    FLEET_STEP("The deployment performs one step for every tenant it serves: declared once in "
            + "the management tenant, performed by one bean that names no tenant, and answered "
            + "for to each tenant through that tenant's own rules, its own register and its own "
            + "say in what is done to its data.",
            List.of(
                    // The step is the deployment's, declared where the deployment
                    // says what it is, and nobody else may claim its code.
                    DboPromises.PROC_AN_APPLICATION_STEP_IS_THE_DEPLOYMENTS_TO_DECLARE,
                    DboPromises.PROC_A_STEP_CODE_BELONGS_TO_ONE_LEVEL,
                    DboPromises.PROC_DECLARING_A_STEP_PREPARES_ITS_SUBSTRATE,
                    // Work of it is asked for on a tenant's own door, by whoever
                    // may act in work there, over the objects it names.
                    DboPromises.PROC_A_PARTICIPANT_ASKS_FOR_WORK_IT_NEED_NOT_PERFORM,
                    DboPromises.PROC_A_SLOT_IS_REFERRED_OR_GIVEN_AND_MAY_REPEAT,
                    DboPromises.PROC_A_REFERENCE_MAY_BE_A_SEARCH,
                    // One joiner offers it, one bean performs it, and the run
                    // comes home through the tenant's rules.
                    DboPromises.PROC_THE_JOINER_OFFERS_EVERY_TENANTS_WORK,
                    DboPromises.PROC_ONE_BEAN_PERFORMS_FOR_EVERY_TENANT,
                    DboPromises.PROC_A_BEAN_IS_FOUND_RATHER_THAN_WIRED,
                    DboPromises.PROC_A_CONSUMER_TAKES_ONLY_ITS_OWN_STEPS,
                    DboPromises.PROC_A_FLEET_PERFORMER_IS_HANDED_ITS_OBJECTS,
                    DboPromises.PROC_THE_WRITEBACK_PASSES_THE_TENANTS_RULES,
                    // What each tenant says about what is done to its data.
                    DboPromises.PROC_A_TENANT_ADMITS_OR_DECLINES_WHAT_IS_DONE_TO_IT,
                    DboPromises.PROC_A_TENANT_READS_WHAT_IS_OPENED_OF_ITS_DATA,
                    DboPromises.PROC_A_DISAGREEMENT_IS_AN_INCIDENT_NOT_A_REFUSAL,
                    DboPromises.PROC_A_PROCESSOR_IS_ENROLLED_PER_TENANT,
                    DboPromises.PROC_A_TENANT_AUTHORISES_A_REGISTER_AND_SEES_IT_CHANGE,
                    DboPromises.PROC_AN_UNAUTHORISED_ROW_OBEYS_ITS_POSTURE,
                    // And reads all of that at its own door.
                    DboPromises.PROC_THE_REGISTER_IS_READ_AT_A_DOOR,
                    // The other way round: a tenant hands its own work to the
                    // provider's people, under a row of its register it authorises.
                    DboPromises.PROC_WORK_HANDED_TO_THE_PROVIDER_IS_ON_THE_TENANTS_REGISTER,
                    DboPromises.PROC_LASTING_WORK_IS_HANDED_TO_THE_PROVIDER_AND_TAKEN_BACK,
                    DboPromises.PROC_A_TENANT_SAYS_WHAT_A_HOLDER_OF_HANDED_WORK_MAY_START,
                    DboPromises.PROC_A_PERSON_OF_THE_PROVIDER_TAKES_WORK_HANDED_TO_IT,
                    DboPromises.PROC_A_PERSON_OF_THE_PROVIDER_ACTS_ON_WORK_THEY_HOLD,
                    DboPromises.PROC_A_PERSON_OF_THE_PROVIDER_STARTS_PARTS_OF_WORK_THEY_HOLD,
                    DboPromises.PROC_THE_PROVIDERS_PEOPLE_JOIN_HANDED_WORK,
                    DboPromises.PROC_WORK_THAT_LASTS_IS_WRITTEN_IN_WHILE_OPEN,
                    // And the tenant says what it agrees to at its own door.
                    DboPromises.PROC_A_TENANT_AUTHORISES_ITS_REGISTER_AT_ITS_DOOR,
                    DboPromises.PROC_AN_APPLICATION_AUTHORISES_A_REGISTER_FOR_A_PERSON,
                    DboPromises.PROC_A_TENANT_AUTHORISES_ITS_REGISTER_BY_PURPOSE,
                    DboPromises.PROC_AN_INCIDENT_NAMES_THE_PURPOSE_REACHED_FOR,
                    DboPromises.PROC_THE_REGISTER_NAMES_WHO_RECEIVES_WHAT,
                    DboPromises.PROC_A_ROW_AGREED_BY_TERMS_SAYS_SO
            )),

    ON_THE_STREAM("A deployment whose participants hold their lanes over its own durable "
            + "substrate instead of over HTTP: a service that connects to the substrate and "
            + "nothing else does its work exactly as one over HTTP does, is woken when work "
            + "appears, and leaves nothing readable on the shared plane.",
            List.of(
                    // The same lane over the substrate, and nothing above it
                    // can tell which carrier it holds.
                    DboPromises.PROC_A_LANE_OVER_THE_STREAM,
                    DboPromises.PROC_A_HOST_HOLDS_A_LANE_WHEREVER_IT_IS,
                    // Over the store's own substrate, or a carrier a host brings.
                    DboPromises.PROC_A_STREAM_RIDES_ANY_CARRIER,
                    // A door for whoever can ask through one, whenever they arrive.
                    DboPromises.PROC_A_STREAM_DOOR_OPENS_FOR_WHOEVER_CAN_ASK,
                    // Told there is work, and still claiming it the ordinary way.
                    DboPromises.PROC_A_WAKE_UP_IS_NOT_HOW_WORK_ARRIVES,
                    // What crosses the shared plane is a manifest and sealed
                    // bytes, and a large payload travels beside the message.
                    DboPromises.WF_TWO_PLANES,
                    DboPromises.WF_CONTENT_FREE_PLATFORM_PLANE
            )),

    A_DEPLOYMENT_IS_EQUIPPED("Whoever runs a deployment decides some things before anything "
            + "starts — where face images are kept, the secret each tenant's authority will "
            + "accept, the brokers a zone federates to and their secrets — and each takes "
            + "effect exactly as it was given.",
            List.of(
                    // Where images are kept: a face cut once, a tenant brought up
                    // from it, and an image that is not this release's refused.
                    DboPromises.TEN_A_TENANT_COMES_UP_FROM_THE_FACE_IMAGE,
                    DboPromises.VER_AN_IMAGE_FROM_ANOTHER_RELEASE_IS_REFUSED,
                    DboPromises.VER_AN_IMAGE_IS_CUT_ONLY_WHEN_COMPLETE,
                    // A secret the deployment chose, and can present.
                    DboPromises.AUTH_BOOTSTRAP_SECRET_IS_CUSTODY,
                    // The brokers its zones federate to, and the one its hub does.
                    DboPromises.AUTH_FEDERATED_HUMANS,
                    DboPromises.ZONE_BROKER_CHOICE,
                    DboPromises.AUTH_THE_PAGE_OFFERS_THE_BROKERS_A_TENANT_ACCEPTS,
                    DboPromises.ZONE_SUBJECT_DOMAINS,
                    DboPromises.ZONE_SESSIONS_ACCUMULATE,
                    DboPromises.AUTH_ONE_CEREMONY_MANY_TENANTS,
                    DboPromises.AUTH_PASSWORD_ONLY_WHERE_WE_ARE_THE_IDP,
                    // A zone reaching a face it was not written in, through the
                    // images the deployment keeps.
                    DboPromises.ZONE_A_ZONE_IS_SERVED_TO_A_FACE_THROUGH_ONE_PROJECTION,
                    DboPromises.ZONE_WHAT_CONVERSION_CANNOT_CARRY_IS_REFUSED_BY_NAME,
                    DboPromises.ZONE_AN_UNSERVABLE_ZONE_IS_SAID_AT_BRING_UP,
                    DboPromises.SYNC_LOCAL_SHADOWING
            )),

    A_STEP_IS_RUN_FOR_THE_FLEET("The operator running a step for every tenant reads what only "
            + "the deployment can see: which tenants admitted or declined it, what each "
            + "register says is opened, the rows nobody authorised and the posture they obey, "
            + "a processor enrolled per tenant, a substrate prepared and kept, a writeback held "
            + "to each tenant's rules, and one bean found for a step rather than wired.",
            List.of(
                    // One bean, found by the container, and performing for
                    // every tenant on the substrate the deployment placed it on.
                    DboPromises.PROC_A_BEAN_IS_FOUND_RATHER_THAN_WIRED,
                    DboPromises.PROC_A_FLEET_PERFORMER_IS_HANDED_ITS_OBJECTS,
                    DboPromises.PROC_ONE_BEAN_PERFORMS_FOR_EVERY_TENANT,
                    DboPromises.PROC_A_CONSUMER_TAKES_ONLY_ITS_OWN_STEPS,
                    DboPromises.PROC_DECLARING_A_STEP_PREPARES_ITS_SUBSTRATE,
                    // Work of it asked for on a tenant's door, by reference or
                    // by search, and written back through that tenant's rules.
                    DboPromises.PROC_A_PARTICIPANT_ASKS_FOR_WORK_IT_NEED_NOT_PERFORM,
                    DboPromises.PROC_A_REFERENCE_MAY_BE_A_SEARCH,
                    DboPromises.PROC_THE_WRITEBACK_PASSES_THE_TENANTS_RULES,
                    // What each tenant agreed to, and what it is told when the
                    // trail says otherwise.
                    DboPromises.PROC_A_TENANT_ADMITS_OR_DECLINES_WHAT_IS_DONE_TO_IT,
                    DboPromises.PROC_A_TENANT_READS_WHAT_IS_OPENED_OF_ITS_DATA,
                    DboPromises.PROC_A_DISAGREEMENT_IS_AN_INCIDENT_NOT_A_REFUSAL,
                    DboPromises.PROC_A_PROCESSOR_IS_ENROLLED_PER_TENANT,
                    DboPromises.PROC_A_TENANT_AUTHORISES_A_REGISTER_AND_SEES_IT_CHANGE,
                    DboPromises.PROC_AN_UNAUTHORISED_ROW_OBEYS_ITS_POSTURE
            )),

    TENANT_OPENING("A tenant is stood up inside somebody else's JVM, with a database and an "
            + "authority of its own, and the people who will work in it get in.",
            List.of(
                    // The store arrives as a library in a JVM the builder owns,
                    // and the tenant's services appear when its spec does.
                    DboPromises.CONT_EMBEDDED_IN_JVM,
                    DboPromises.CONT_FRAMEWORK_FREE_CORE,
                    DboPromises.CONT_PRIVATE_DEPENDENCIES,
                    DboPromises.CONT_IMPORTS_ARE_COMPUTED_OR_CHECKED,
                    DboPromises.CONT_DYNAMIC_TENANT_SERVICES,
                    DboPromises.CONT_FAST_COLD_START,
                    // What a tenant is: a database, provisioned without this
                    // code ever holding the credential, reachable only as itself.
                    DboPromises.TEN_DEDICATED_DATABASE_TIER,
                    DboPromises.TEN_CREDENTIAL_BLIND_PROVISIONING,
                    DboPromises.TEN_STRUCTURAL_SCOPING,
                    DboPromises.TEN_READY_WHEN_ITS_CRITICAL_DEFINITIONS_ARRIVED,
                    DboPromises.TEN_REGISTRY_SCOPED_ACCESS,
                    DboPromises.TEN_A_PARTNER_MANAGES_TENANTS,
                    // Its own authority, and nothing reachable without it.
                    DboPromises.AUTH_TENANT_SCOPED_ISSUER,
                    DboPromises.AUTH_PORTABLE_AUTHORITY,
                    DboPromises.AUTH_IDENTITY_AS_RECORDS,
                    DboPromises.AUTH_DENY_BY_DEFAULT,
                    DboPromises.AUTH_BEARER_LOCAL_VALIDATION,
                    DboPromises.AUTH_SMART_SHAPED_SCOPES,
                    DboPromises.AUTH_ONE_CEREMONY_MANY_TENANTS,
                    // The staff directory drives who exists.
                    DboPromises.SCIM_DECLARED_PER_TENANT,
                    DboPromises.SCIM_DIRECTORY_CREDENTIAL,
                    DboPromises.SCIM_USER_IS_THE_PERSON,
                    DboPromises.SCIM_ENUMERATION_STAYS_INSIDE,
                    DboPromises.SCIM_EVERY_OP_IS_A_DISCLOSURE,
                    DboPromises.SCIM_GROUPS_READ_ONLY,
                    // And what each of them may do, as records rather than code.
                    DboPromises.AUTH_ORG_MODEL_IS_THE_AUTH_MODEL,
                    DboPromises.AUTH_ROLE_GRANTS_AS_RECORDS,
                    DboPromises.AUTH_CREDENTIAL_FACTORS_BY_KIND,
                    DboPromises.AUTH_PASSWORD_ONLY_WHERE_WE_ARE_THE_IDP,
                    // The page they sign in on is the application's to draw.
                    DboPromises.AUTH_THE_SIGN_IN_PAGE_IS_THE_HOSTS,
                    DboPromises.AUTH_A_WRONG_PASSWORD_STAYS_ON_THE_PAGE,
                    // And the application learns who signed in from the store.
                    DboPromises.AUTH_THE_ID_TOKEN_SAYS_WHO_SIGNED_IN_AND_WHAT_THEY_HOLD,
                    DboPromises.AUTH_USERINFO_ANSWERS_WHAT_THE_ID_TOKEN_SAYS,
                    DboPromises.AUTH_A_PERSON_READING_THEIR_OWN_IDENTITY_IS_RECORDED_AS_THEIRS,
                    DboPromises.AUTH_SIGNING_IN_IS_A_RUN_OF_ITS_OWN,
                    DboPromises.AUTH_A_SESSIONS_END_IS_ON_THE_TRAIL,
                    DboPromises.AUTH_A_REFUSED_SIGN_IN_IS_ON_THE_TRAIL,
                    DboPromises.AUTH_AN_APPLICATION_ADDS_TO_WHAT_A_PERSON_CARRIES,
                    DboPromises.AUTH_FIRST_SECRET_BY_ONE_TIME_GRANT,
                    DboPromises.AUTH_SELF_SERVICE_CHANGE,
                    DboPromises.AUTH_RECOVERY_IS_AN_OPERATOR_ACT,
                    DboPromises.AUTH_DEACTIVATION_RETIRES_CREDENTIALS,
                    // Fitted here rather than left in no story: what standing one up costs
                    // and what it is given to stand on.
                    DboPromises.TEN_COMING_UP_AND_KEEPING_UP_ARE_NOT_ONE_QUEUE,
                    DboPromises.TEN_DECLARED_TOGETHER_COME_UP_TOGETHER,
                    DboPromises.TEN_SHARED_TIER_ISOLATION,
                    DboPromises.TEN_A_TENANT_COMES_UP_FROM_THE_FACE_IMAGE,
                    DboPromises.TEN_A_TYPE_DECLARES_ITS_DOMAIN,
                    DboPromises.VER_AN_IMAGE_IS_CUT_ONLY_WHEN_COMPLETE,
                    DboPromises.VER_AN_IMAGE_FROM_ANOTHER_RELEASE_IS_REFUSED,
                    DboPromises.AUTH_PRIVATE_SURFACE,
                    DboPromises.AUTH_A_ZONE_IS_ITS_OWN_BROKER,
                    DboPromises.AUTH_BOOTSTRAP_SECRET_IS_CUSTODY,
                    DboPromises.AUTH_GRANTS_ARE_READABLE_TO_CONVERGE
            )),

    CLINICAL_RECORD("Care is recorded in the tenant opened before it, and can be found again "
            + "and accounted for: one patient however many times they arrive, meaning checked "
            + "against the clinic's own terminology, and a trail nobody can edit.",
            List.of(
                    // What a record is, and what makes two writes one patient.
                    DboPromises.CORE_PAYLOAD_IS_TRUTH,
                    DboPromises.CORE_DECLARED_TRUTH_FORM,
                    DboPromises.CORE_DECLARED_IDENTITY,
                    DboPromises.CORE_EXTERNAL_IDENTIFIERS,
                    DboPromises.CORE_NO_IMPLICIT_MERGE,
                    DboPromises.CORE_CONDITIONAL_UPSERT,
                    DboPromises.CORE_IDENTITY_KEYED_CONDITIONALS,
                    DboPromises.CORE_READ_YOUR_WRITES,
                    // And the clinic reads what it asked for back through the
                    // run, never through a records credential.
                    DboPromises.PROC_A_RUN_IS_COLLECTED_BY_ITS_ASKER,
                    DboPromises.CORE_VERSIONED_HISTORY,
                    DboPromises.CORE_PARAMETERIZED_SQL,
                    DboPromises.CORE_SIBLING_MODELS,
                    // A visit arrives as one document and lands whole, or not at all.
                    DboPromises.CORE_ATOMIC_TRANSACTION_BUNDLE,
                    DboPromises.CORE_CONDITIONAL_REFERENCES,
                    DboPromises.CORE_REFERENCE_EDGES,
                    DboPromises.CORE_BATCH_ANSWERS_PER_ENTRY,
                    // The face decides what the bytes mean; the engine does not.
                    DboPromises.VER_VERSION_AGNOSTIC_CORE,
                    DboPromises.VER_PERSONALITY_OWNS_MEANING,
                    DboPromises.VER_SPECIFIED_VALIDATION,
                    DboPromises.VER_VALIDATION_WITHOUT_WRITING,
                    DboPromises.VER_ONE_READ_PER_REQUEST,
                    // A coded value is checked against this clinic's terminology.
                    DboPromises.TERM_NATIVE_FORM,
                    DboPromises.TERM_BULK_LOAD,
                    DboPromises.TERM_EVERY_TENANT_ANSWERS,
                    DboPromises.TERM_OPERATIONS_FROM_NATIVE_FORM,
                    DboPromises.TERM_VALIDATION_USES_TENANT_TERMINOLOGY,
                    DboPromises.TERM_BINDINGS_ANSWERED_FROM_RECORDS,
                    DboPromises.VAL_BINDING_STRENGTH_IS_THE_ANSWER,
                    DboPromises.VAL_UNRESOLVABLE_IS_NOT_INVALID,
                    // Finding it again, with the store saying what it can do.
                    DboPromises.SRCH_TIER1_PARITY,
                    DboPromises.SRCH_STRICT_BY_DEFAULT,
                    DboPromises.SRCH_HONEST_CAPABILITY,
                    DboPromises.SRCH_TYPED_ORDERING,
                    DboPromises.SRCH_DECLARED_INDEXES,
                    DboPromises.SRCH_CUSTOM_PARAMETERS,
                    // And accounting for all of it afterwards.
                    DboPromises.POL_DECLARED_AT_CONFIGURATION,
                    DboPromises.POL_AUDIT_AS_RECORDS,
                    DboPromises.POL_ACTOR_FROM_AUTHORITY,
                    DboPromises.POL_APPEND_ONLY_DISCIPLINE,
                    DboPromises.POL_AUDIT_UNCONDITIONALLY_APPEND_ONLY,
                    DboPromises.POL_CUSTOM_AUDIT_EVENTS,
                    DboPromises.POL_FHIR_AUDIT_PROJECTION,
                    DboPromises.POL_DECLARATIVE_RETENTION,
                    DboPromises.POL_RETENTION_SWEEP,
                    DboPromises.POL_RETENTION_MAY_NAME_A_PROFILE,
                    DboPromises.POL_TWO_PROFILES_HOLD_A_RECORD_TO_THE_LONGER_FLOOR,
                    DboPromises.POL_A_REMOVAL_NAMES_ITS_PROFILE,
                    // One change feed under everything that watches.
                    DboPromises.FEED_ONE_PRIMITIVE,
                    DboPromises.FEED_KEYSET_CURSORS,
                    DboPromises.FEED_NAMED_CONSUMERS,
                    DboPromises.EVT_TRANSACTIONAL_OUTBOX,
                    DboPromises.EVT_FHIR_SUBSCRIPTIONS,
                    DboPromises.EVT_DURABLE_DELIVERY,
                    DboPromises.EVT_IN_PROCESS_SURFACE,
                    // Fitted here rather than left in no story: how the record is found
                    // again, and what it may be made of.
                    DboPromises.TEN_A_FEED_SAYS_WHAT_CHANGED_NOT_WHAT_IT_SAYS,
                    DboPromises.SRCH_A_REINDEX_HOLDS_NO_TRANSACTION_WHILE_IT_EXTRACTS,
                    DboPromises.SRCH_THE_ENVELOPE_IS_EXTRACTED_WHERE_THE_BYTES_ARE,
                    DboPromises.SRCH_THE_DATABASE_ENVELOPE_LOSES_NOTHING_BEFORE_IT_IS_USED,
                    DboPromises.SRCH_A_PARAMETER_IS_COMPILED_WHEN_IT_ARRIVES,
                    DboPromises.SRCH_SEVERAL_VALUES_MEAN_ANY_OF_THEM,
                    DboPromises.OPS_TENANT_BLOBS_ARE_TENANT_DATA,
                    DboPromises.OPS_TENANT_BLOB_STORAGE,
                    DboPromises.EVT_A_TENANT_DELIVERS
            )),

    PERSON_RIGHTS("What a person can ask for about the care recorded in the story before "
            + "this one, and what erasure means when identifying data was encrypted under a "
            + "key of their own before it ever reached the engine.",
            List.of(
                    // The membrane the record was written through.
                    DboPromises.PDI_STRUCTURAL_VAULT,
                    DboPromises.PDI_BLIND_OPERATIONS,
                    DboPromises.PDI_PLAINTEXT_IN_FLIGHT_LEAVES_NO_TRACE,
                    DboPromises.PDI_EXACT_RESOLUTION,
                    // Who they are, decided rather than guessed.
                    DboPromises.IDN_IDENTIFICATION_IS_REACHABLE,
                    DboPromises.IDN_A_DECISION_IS_EVIDENCE,
                    DboPromises.IDN_CLAIM_STRENGTH_BOUNDS_THE_CONCLUSION,
                    DboPromises.IDN_ASSURANCE_IS_THE_WEAKER_OF_THE_TWO,
                    DboPromises.IDN_ANONYMITY_IS_DECLARED_NOT_INFERRED,
                    DboPromises.IDN_BINDING_IS_REVERSIBLE_AND_KEEPS_ITS_EVIDENCE,
                    DboPromises.IDN_WHAT_A_RECIPIENT_SEES_IS_DECLARED,
                    // The clinic that asked reads her through its run, as the
                    // audience the step names, whole only for its purpose.
                    DboPromises.PROC_A_RUN_IS_COLLECTED_BY_ITS_ASKER,
                    DboPromises.IDN_THE_ASKER_IS_A_DECLARED_AUDIENCE,
                    DboPromises.IDN_A_STEP_STATES_ITS_PURPOSE,
                    DboPromises.POL_COLLECTING_IS_A_READING,
                    // How a human gets in, and what their token says about them.
                    DboPromises.AUTH_FEDERATED_HUMANS,
                    DboPromises.AUTH_PSEUDONYMOUS_TOKENS,
                    DboPromises.AUTH_ON_BEHALF_OF,
                    DboPromises.AUTH_NO_SUBJECT_ENUMERATION,
                    // And what being forgotten actually does.
                    DboPromises.PDI_RIGHTS_AS_OPERATIONS,
                    DboPromises.PDI_WHAT_IS_HELD_ABOUT_A_PERSON_INCLUDES_THEIR_CONTENT,
                    DboPromises.PDI_ERASURE_IS_A_RUN,
                    DboPromises.PDI_ERASURE_SAYS_HOW_FAR_IT_GOT,
                    DboPromises.PDI_CRYPTO_SHREDDING,
                    DboPromises.PDI_UNFINDABLE_AFTER_ERASURE,
                    DboPromises.PDI_SHRED_LEDGER,
                    DboPromises.POL_ERASURE_COMPATIBLE,
                    DboPromises.SCIM_DEPROVISION_IS_A_STATE,
                    DboPromises.TEN_ERASURE_BY_DROP,
                    // Fitted here rather than left in no story: what a purpose is for, and
                    // what a pseudonym answers.
                    DboPromises.AUTH_PURPOSE_IS_STATED_PER_REQUEST,
                    DboPromises.PDI_PSEUDONYM_RESOLVED_BY_SCAN,
                    DboPromises.PDI_A_REFUSAL_ANSWERS_AS_A_REFUSAL,
                    DboPromises.PDI_AN_ID_THE_STORE_NEVER_ASSIGNED_IS_NOT_A_FAULT
            )),

    TWO_PLACES("One tenant in two places, and content that belongs somewhere else: canonical "
            + "definitions travelling by type because none of them is about anybody, and "
            + "patient data travelling by work because all of it is.",
            List.of(
                    // Declared content from an upstream this tenant does not run.
                    DboPromises.SYNC_SPEC_DECLARED,
                    DboPromises.SYNC_DECLARED_ONLY,
                    DboPromises.SYNC_DIRECT_UPSTREAM_ONLY,
                    DboPromises.SYNC_ANY_TYPE,
                    DboPromises.SYNC_FULL_HISTORY_CATCH_UP,
                    DboPromises.SYNC_PROVENANCE_COPIES,
                    DboPromises.SYNC_LOCAL_SHADOWING,
                    DboPromises.SYNC_CONVERT_ON_APPLY,
                    DboPromises.SYNC_TERMINOLOGY_GRAIN_SURVIVES,
                    DboPromises.ZONE_DECLARATIONS_AS_RECORDS,
                    DboPromises.ZONE_SUBJECT_DOMAINS,
                    DboPromises.ZONE_BROKER_CHOICE,
                    DboPromises.ZONE_SESSIONS_ACCUMULATE,
                    // A site: the second place served from its origin over a lane.
                    DboPromises.SYNC_A_PLACE_READS_ONLY_WHAT_THE_TENANT_DID_NOT_AUTHOR,
                    DboPromises.SYNC_A_PLACE_READS_ON_FROM_WHERE_IT_ACKNOWLEDGED,
                    DboPromises.SYNC_A_PLACE_IS_DECLARED_AS_ITS_ORIGIN_IS,
                    DboPromises.SYNC_A_PLACE_COMES_UP_FROM_ITS_ORIGIN,
                    DboPromises.SYNC_A_PLACE_TAKES_ITS_FACE_FROM_A_ROOT_BESIDE_IT,
                    DboPromises.SYNC_A_PLACE_SERVES_WHAT_IT_HOLDS_WHILE_ITS_ORIGIN_IS_AWAY,
                    DboPromises.SYNC_A_PLACE_LEAVES_ITS_OWNERS_CONFIGURATION_TO_ITS_ORIGIN,
                    DboPromises.SYNC_A_PLACE_TAKES_ITS_DECLARATION_WITHOUT_THE_REPOSITORY_IT_NAMES,
                    DboPromises.SYNC_A_PLACE_LEAVES_HANDING_WORK_OVER_TO_ITS_ORIGIN,
                    DboPromises.SYNC_A_PLACE_LETS_GO_OF_WHAT_ITS_OLD_CONFIGURATION_APPLIED,
                    DboPromises.SYNC_A_PLACE_HOLDS_WHAT_ITS_TENANT_AUTHORISED,
                    DboPromises.SYNC_A_PLACE_ACTS_ON_THE_LAST_AUTHORISATION_IT_HOLDS,
                    DboPromises.PROC_A_PLACE_REFUSES_WHAT_DOES_NOT_STAND_THERE,
                    DboPromises.PROC_AN_APPLICATION_AT_A_PLACE_IS_TOLD_WHAT_STANDS,
                    DboPromises.POL_CONTENT_IS_OF_A_DECLARED_KIND,
                    DboPromises.POL_CONTENT_IS_SEALED_TO_ITS_WINDOW,
                    DboPromises.POL_CONTENT_IS_READ_FOR_A_PURPOSE,
                    DboPromises.POL_AN_APPLICATION_KEEPS_ITS_TENANTS_CONTENT_IN_PROCESS,
                    DboPromises.SYNC_CONTENT_TRAVELS_HOME_WITH_ITS_RUN,
                    DboPromises.SYNC_A_PLACE_NEVER_LOSES_THROUGH_RETENTION_WHAT_ITS_TENANT_DOES_NOT_HOLD,
                    DboPromises.SYNC_A_PLACE_LETS_GO_OF_WHAT_IS_HELD_ELSEWHERE_AS_ITS_DECLARATION_SAYS,
                    DboPromises.SYNC_ON_A_PLACE_A_FLOOR_IS_MET_BY_THE_RECORD_HELD_ELSEWHERE,
                    DboPromises.SYNC_A_PLACE_THAT_MARKED_LATE_MARKS_WHAT_ITS_TENANT_ALREADY_HOLDS,
                    DboPromises.SYNC_WHAT_A_PLACE_HOLDS_ALONE_IS_THE_WORK_ITS_TENANT_DOES_NOT_HOLD,
                    DboPromises.SYNC_A_PLACE_KEEPS_ITS_FINISHED_WORK_ONLY_AS_LONG_AS_DECLARED_ONCE_ITS_TENANT_HAS_IT,
                    DboPromises.SYNC_A_PLACE_SAYS_WHAT_IT_HOLDS_AS_A_COUNT_AND_A_SIZE_WITH_WHEN_IT_GOES,
                    DboPromises.SYNC_A_RECORD_WHOSE_IDENTITY_IS_INTERNAL_IS_KNOWN_BY_ITS_ID_ALONE,
                    DboPromises.SYNC_A_PLACE_HEARS_WHAT_ITS_TENANT_DID_NOT_TAKE,
                    DboPromises.SYNC_WORK_A_TENANT_HANDS_A_PLACE_BRINGS_WHAT_IT_NAMES,
                    DboPromises.SYNC_A_RUN_HANDED_TO_A_PLACE_NEVER_WAITS_SILENTLY_FOR_AN_INPUT,
                    DboPromises.SYNC_A_PLACE_DOES_NOT_LET_GO_OF_WHAT_ITS_OPEN_WORK_NAMES,
                    DboPromises.SYNC_WORK_A_PERSON_STARTS_THAT_A_PLACE_PERFORMS_IS_PERFORMED_THERE,
                    DboPromises.SYNC_A_RUN_HANDED_TO_A_PLACE_HELD_AT_ITS_TENANT_ENDS_SAYING_SO,
                    DboPromises.SYNC_WORK_ON_A_PLACE_BRINGS_BACK_WHAT_IT_LET_GO_OF,
                    DboPromises.SYNC_A_RUN_ON_A_PLACE_NEVER_WAITS_SILENTLY_FOR_WHAT_IT_LET_GO_OF,
                    DboPromises.SYNC_A_RUN_ON_A_PLACE_OVER_WHAT_IT_LET_GO_OF_RUNS_AS_IF_IT_HAD_KEPT_IT,
                    DboPromises.SYNC_WHAT_WAS_SAID_OF_A_PLACES_WORK_GOES_HOME_WITH_IT,
                    DboPromises.SYNC_A_PLACE_HANDS_THE_WORK_OF_A_STEP_DECLARED_AFTER_IT_CAME_UP,
                    DboPromises.SYNC_A_PLACE_SAYS_WHAT_OF_ITS_WORK_STAYS_WITH_IT,
                    DboPromises.SYNC_A_PERSON_LETS_A_LOCAL_OVERRIDE_GO,
                    DboPromises.SYNC_LETTING_AN_OVERRIDE_GO_SAYS_WHAT_IT_WAS_FOR,
                    DboPromises.PROC_A_LANE_IS_ATTACHED_WHILE_THE_APPLICATION_RUNS,
                    DboPromises.PROC_A_PARTICIPANT_BEHIND_ITS_FEED_STILL_FINDS_ITS_WORK,
                    // And the second place: the other bound, deliberately different.
                    DboPromises.PROC_THE_LANE_HAS_TWO_BOUNDS,
                    DboPromises.PROC_A_RECORD_A_PLACE_SENDS_HOME_IS_ANNOUNCED_AT_HOME,
                    DboPromises.PROC_WORK_DRIVEN_ARRIVAL_AND_EXPIRY,
                    DboPromises.PROC_MIRRORED_RUNS_ARE_FILED_BY_SOURCE,
                    DboPromises.PROC_AUDIT_REPLICATES_AS_RECORDED,
                    DboPromises.PROC_LANE_APPLY_IS_REPLAY_AND_REORDER_SAFE,
                    DboPromises.PROC_LANE_EPOCH,
                    DboPromises.FEED_PUSH_ACK_RESUME,
                    DboPromises.FEED_IDEMPOTENT_DELIVERY,
                    DboPromises.FEED_A_FEED_LETS_GO_OF_WHAT_EVERY_READER_HAS_READ_PAST,
                    DboPromises.PROC_WHAT_THE_SUBSTRATE_KEEPS_OF_FINISHED_WORK_IS_BOUNDED,
                    // Fitted here rather than left in no story: what a zone hands to a
                    // face it was not written in.
                    DboPromises.TEN_WHAT_A_TENANT_CARES_ABOUT_IS_EDITABLE,
                    DboPromises.ZONE_AN_UNSERVABLE_ZONE_IS_SAID_AT_BRING_UP,
                    DboPromises.ZONE_WHAT_CONVERSION_CANNOT_CARRY_IS_REFUSED_BY_NAME,
                    DboPromises.ZONE_A_ZONE_IS_SERVED_TO_A_FACE_THROUGH_ONE_PROJECTION,
                    DboPromises.FEED_LEAN_WIRE_OPTION
            )),

    STANDARD_MOVES("Data outlives the shapes it was written under: what an object was "
            + "validated under is a fact of the accept event, and everything a migration "
            + "needs follows from recording it.",
            List.of(
                    // The one decision the rest follows from.
                    DboPromises.SHAPE_WRITTEN_UNDER_STAMPED,
                    DboPromises.SHAPE_STAMP_IS_DERIVED,
                    DboPromises.SHAPE_SERVED_BESIDE_THE_CLAIM,
                    DboPromises.SHAPE_MIRRORED_KEEPS_ITS_STAMP,
                    DboPromises.SHAPE_UNPARSEABLE_VERSION_REFUSED,
                    DboPromises.SHAPE_STAMP_OUTLIVES_ITS_PACK,
                    // What it makes possible: counting, finding, converting.
                    DboPromises.SHAPE_STOCK_COUNTED,
                    DboPromises.SHAPE_QUERYABLE_BY_VERSION,
                    DboPromises.SHAPE_RESHAPED_IN_PLACE,
                    DboPromises.SHAPE_RESHAPE_RESUMABLE,
                    DboPromises.SHAPE_REFUSED_OBJECT_LEFT_BEHIND,
                    DboPromises.SHAPE_HANDBACK_CLAIMS_WITHOUT_LOCKING,
                    DboPromises.SHAPE_HANDBACK_KEEPS_THE_DISCIPLINE,
                    // And what it refuses rather than half-reads.
                    DboPromises.SHAPE_NEWER_DATA_REFUSED,
                    DboPromises.SHAPE_TOO_NEW_IS_ITS_OWN_ANSWER,
                    // The version underneath the shapes, moving too.
                    DboPromises.VER_CONCURRENT_VERSIONS,
                    DboPromises.VER_TRANSITION_BY_CONVERTERS,
                    DboPromises.VER_DEFINITIONS_TRAVEL_WITH_THE_FACE,
                    DboPromises.VER_DEFINITIONS_INDEXED_WITHOUT_THE_TOOLCHAIN,
                    DboPromises.VER_AN_EXPRESSION_THAT_YIELDS_A_VALUE_IS_COMPILED,
                    DboPromises.VER_A_DEFINITION_IS_EXPANDED_WHEN_IT_ARRIVES,
                    DboPromises.VER_THE_FACE_SQL_SHIPS_WITH_THE_RELEASE,
                    DboPromises.VAL_TIER_ONE_IS_ANSWERED_IN_THE_DATABASE,
                    DboPromises.VAL_THE_DATABASE_ANSWER_IS_ADVISORY_UNTIL_IT_IS_NOT,
                    DboPromises.VAL_DIVERGENCE_IS_MEASURED_OVER_THE_VERSION,
                    DboPromises.VAL_AN_INVARIANT_IS_COMPILED_WHEN_IT_ARRIVES,
                    DboPromises.VAL_AN_INVARIANT_IS_ANSWERED_IN_THE_DATABASE,
                    DboPromises.VAL_AN_INVARIANT_THAT_DOES_NOT_TRANSLATE_IS_REFUSED_BY_NAME,
                    DboPromises.VER_AN_ELEMENT_THAT_DOES_NOT_TRANSLATE_IS_REFUSED_BY_NAME,
                    DboPromises.VER_BALLOT_RECORDED_PER_VERSION,
                    DboPromises.VER_BALLOT_SERVED_AS_AUTHORED,
                    DboPromises.CORE_UPGRADE_ON_READ,
                    DboPromises.CORE_IDENTITY_SURVIVES_CONVERSION,
                    // Fitted here rather than left in no story: where the definitions
                    // live, and what a face will not read.
                    DboPromises.VER_FACE_ROOT_HOLDS_THE_VERSION_AS_RECORDS,
                    DboPromises.VER_CONVERSION_RUNS_BOTH_WAYS,
                    DboPromises.VER_DEFINITIONS_LIVE_IN_A_SCHEMA_OF_THEIR_OWN,
                    DboPromises.VER_WHAT_THIS_FACE_CANNOT_READ_IS_REFUSED,
                    DboPromises.SHAPE_HELD_IS_ANSWERED_HOWEVER_IT_ARRIVED,
                    DboPromises.SHAPE_RESHAPE_TAKES_THE_SEARCH_NARROWING,
                    DboPromises.FEED_DEFINITIONS_MOVE_ON_A_FEED_OF_THEIR_OWN
            )),

    VERSION_MEASURED("Before a FHIR version's database answers are trusted, the release is "
            + "measured: the checkers in the process and the SQL in the database are held "
            + "to each other and to the carried specification over the whole version.",
            List.of(
                    // What a face gave a tenant is a thing of its own.
                    DboPromises.VER_DEFINITIONS_LIVE_IN_A_SCHEMA_OF_THEIR_OWN,
                    DboPromises.FEED_DEFINITIONS_MOVE_ON_A_FEED_OF_THEIR_OWN,
                    DboPromises.TEN_A_TYPE_DECLARES_ITS_DOMAIN,
                    // The index is read from the rows, and says what the
                    // packages say.
                    DboPromises.VAL_THE_INDEX_IS_A_PROJECTION_OF_THE_EXPANDED_ROWS,
                    // The database against the toolchain, over the version.
                    DboPromises.VAL_DIVERGENCE_IS_MEASURED_OVER_THE_VERSION,
                    DboPromises.VAL_THE_DATABASE_ANSWER_IS_ADVISORY_UNTIL_IT_IS_NOT,
                    // A third answerer, over the same rows.
                    DboPromises.VAL_A_THIRD_ANSWERER_READS_THE_INDEX
            )),

    VENDOR_CHANGE("A provider leaves and takes everything with them, in a sealed archive the "
            + "party operating the store cannot read and somebody else can verify without "
            + "asking anybody.",
            List.of(
                    // One mechanism, so the escape route runs nightly.
                    DboPromises.MNT_BACKUP_IS_EXPORT,
                    DboPromises.MNT_SNAPSHOT_CONSISTENT,
                    DboPromises.MNT_OWNER_KEY_ENCRYPTION,
                    DboPromises.MNT_PORTABLE_STATE_EXPORT,
                    DboPromises.MNT_HISTORY_BY_SCHEMA,
                    // Signed by both parties, and checkable by neither's tools.
                    DboPromises.MNT_ARCHIVE_ROOT_OVER_CONTENTS,
                    DboPromises.MNT_BOTH_PARTIES_ATTEST,
                    DboPromises.MNT_IMPORT_REFUSES_UNATTESTED,
                    DboPromises.MNT_ATTESTATION_READS_AS_FHIR,
                    DboPromises.MNT_ACCEPTED_ROOT_RECORDED,
                    // And what the receiving store rebuilds on the way in.
                    DboPromises.CORE_REINDEX_IS_AN_OPERATION,
                    DboPromises.POL_POLICY_REPLAY_ON_RESTORE,
                    // Fitted here rather than left in no story: what makes a thing handed
                    // over on its own.
                    DboPromises.CORE_A_SEPARABLE_DOMAIN_HAS_A_SCHEMA_OF_ITS_OWN
            )),

    BRING_UP_UNDER_STRAIN("A deployment brings tenants up while what is around it is slow, "
            + "half-arrived, racing or wrong, and each of those reads as what it is: a wait, "
            + "a failure with its reason, or nothing at all.",
            List.of(
                    // Several at once, and one whose storage has not arrived:
                    // neither is a queue, and the runtime says which is which.
                    DboPromises.TEN_DECLARED_TOGETHER_COME_UP_TOGETHER,
                    DboPromises.OPS_RUNTIME_SAYS_WHAT_IT_SERVES,
                    // A step nobody performs is an incident on a tenant that
                    // keeps serving, cleared when somebody does.
                    DboPromises.PROC_MANDATORY_STEPS_CLASSIFY_INCIDENTS,
                    DboPromises.PROC_STEPS_ARRIVE_BY_INTRODUCTION,
                    // The engine's vocabulary arriving twice is one publication;
                    // a tenant's own different decision still wins.
                    DboPromises.SYNC_LOCAL_SHADOWING,
                    // And a bring-up held open stops no stream.
                    DboPromises.TEN_COMING_UP_AND_KEEPING_UP_ARE_NOT_ONE_QUEUE
            )),

    A_TENANT_IS_ERASED("A tenant is erased by dropping its database, and everything it held "
            + "goes with it — records and whole recordings alike — because that is where they "
            + "were kept.",
            List.of(
                    DboPromises.TEN_ERASURE_BY_DROP,
                    DboPromises.OPS_TENANT_BLOBS_ARE_TENANT_DATA,
                    DboPromises.TEN_ERASURE_HAS_A_DOOR_OF_ITS_OWN
            ));

    private final String title;
    private final List<Promise> promises;

    DboStories(String title, List<Promise> promises) {
        this.title = title;
        this.promises = promises;
    }

    @Override
    public String title() {
        return title;
    }

    @Override
    public List<Promise> promises() {
        return promises;
    }
}
