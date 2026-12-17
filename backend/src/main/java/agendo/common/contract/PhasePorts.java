package agendo.common.contract;

import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

public final class PhasePorts {
    private PhasePorts() {}

    public interface SessionAccess {
        SessionActor requireSession(UUID sessionId);
        boolean isAuthorized(SessionActor actor);
    }

    public interface SessionExitHandler {
        void onExit(SessionActor actor);
    }

    public interface TodoCompositeCreate {
        Todo create(SessionActor actor, CreateTodoRequest command, Optional<UUID> key);
    }

    public interface CalendarCompositeCreate {
        Event create(SessionActor actor, CreateEventRequest command, Optional<UUID> key);
    }

    public interface TodoOwner {
        Todo create(SessionActor actor, CreateTodoRequest command);
    }

    public interface CalendarOwner {
        Event create(SessionActor actor, CreateEventRequest command);
    }

    public interface ReferenceOwner {
        void lockActive(SessionActor actor, Ref target);
    }

    public interface ReferenceSnapshotReader {
        ReferenceSnapshot read(SessionActor actor, Ref target);
    }

    public record ReferenceSnapshot(PosId revision, boolean inRecycleBin) {}

    public interface ReminderScheduleWriter {
        void replace(SessionActor actor, ReminderTarget target, List<ScheduleIntent> future);
    }

    public interface ReminderTitle {
        Optional<String> read(PosId owner, ReminderTarget target);
    }

    public interface ReminderEligibility {
        // In the caller's write transaction, lock the source before checking current eligibility.
        boolean check(PosId userId, ReminderTarget target, ScheduleIntent intent);
    }

    public interface CalendarReminderCursor {
        Optional<ScheduledTarget> next(PosId userId, PosId seriesId, ReminderCursor cursor);
    }

    public record ReminderCursor(PosId settledOccurrence, Instant settledAt, Instant exclusiveWindowStart) {}

    public interface OwnedSearch {
        Page<SearchHit> search(SessionActor actor, SearchFilter filter);
    }

    public interface OwnedRecycle {
        Page<RecycleItem> list(SessionActor actor, ListFilter filter);
        Restored restore(SessionActor actor, RecycleKey key, PosId revision);
        PurgeOutcome purge(SessionActor actor, RecycleKey key, PosId revision);
    }

    public interface StagedAssetReader {
        // Missing, expired or unowned input is reported as NoSuchElementException.
        StagedInput open(SessionActor actor, UUID interactionId, UUID uploadId);
    }

    public interface SavedAssetReader {
        // Missing or unowned input is reported as NoSuchElementException.
        StagedInput openSaved(SessionActor actor, PosId assetId);
    }

    public interface AgentAnalysisApi {
        default Analysis analyze(SessionActor actor, String prompt, Optional<ExtractedSource> source,
                                 List<ConfirmedResult> recentResults, JsonNode history) {
            return analyze(actor, prompt, source, recentResults);
        }
        Analysis analyze(SessionActor actor, String prompt, Optional<ExtractedSource> source);
        default Analysis analyze(SessionActor actor, String prompt, Optional<ExtractedSource> source,
                                 List<ConfirmedResult> recentResults) {
            return analyze(actor, prompt, source);
        }
    }

    public interface ConfirmedStepExecutor {
        StepExecution execute(SessionActor actor, ExecutionIdentity identity, StepSpec step);
        StepExecution verify(SessionActor actor, ExecutionIdentity identity, boolean reconcile);
    }

    public interface ApprovedAction<A, R> {
        R apply(SessionActor actor, A payload);
    }

    public enum ResourceType { TODO, CALENDAR_EVENT, CALENDAR_SERIES, NOTE, ASSET }
    public enum ReceiptStatus { COMMITTED, NOT_COMMITTED, UNKNOWN }
    public enum Action {
        TODO_CREATE, TODO_UPDATE, TODO_DELETE, TODO_SET_STATE,
        CALENDAR_CREATE, CALENDAR_UPDATE, CALENDAR_DELETE,
        NOTE_CREATE, NOTE_UPDATE, NOTE_DELETE, ASSET_SAVE, ASSET_UPDATE,
        RELATION_CREATE, RELATION_DELETE
    }

    public record SessionActor(PosId userId, UUID sessionId) {
        public SessionActor {
            Objects.requireNonNull(userId);
            Objects.requireNonNull(sessionId);
        }
    }

    public record Ref(ResourceType type, PosId id) {}
    public record ReminderTarget(Ref target, Optional<PosId> occurrenceNo) {}
    public record ScheduleIntent(String kind, String cycle, Instant dueAt) {}
    public record ScheduledTarget(ReminderTarget target, ScheduleIntent intent) {}

    // MissingNode and NullNode retain the difference between omission and explicit clearing.
    public record CreateTodoRequest(JsonNode fields) {}
    public record CreateEventRequest(JsonNode fields) {}
    public record Todo(PosId id, PosId revision, String title, String description, JsonNode deadline,
                       String priority, JsonNode reminder, String effectiveReminderMode,
                       String status, String displayStatus) {}
    public record Event(PosId id, PosId seriesId, PosId occurrenceNo, PosId revision, String title,
                        LocalDate date, boolean allDay, LocalTime startTime, LocalTime endTime,
                        String description, String location, JsonNode recurrence, JsonNode reminder) {}
    public record SearchFilter(String q, List<ResourceType> types, LocalDate from, LocalDate to,
                               int limit, String cursor, String status) {
        public SearchFilter { types = List.copyOf(types); }
        public SearchFilter(String q, List<ResourceType> types, LocalDate from, LocalDate to,
                            int limit, String cursor) {
            this(q, types, from, to, limit, cursor, null);
        }
    }
    public record ListFilter(List<ResourceType> types, int limit, String cursor) {
        public ListFilter { types = List.copyOf(types); }
    }
    public record SearchHit(Ref ref, String title, String summary,
                            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                            PosId occurrenceNo,
                            @com.fasterxml.jackson.annotation.JsonIgnore Object details) {
        public SearchHit(Ref ref, String title, String summary, PosId occurrenceNo) {
            this(ref, title, summary, occurrenceNo, null);
        }
    }
    public record RecycleItem(String id, Ref target, PosId revision, String title, Instant deletedAt,
                              @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                              String scope,
                              @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                              PosId occurrenceNo) {}

    public record RecycleKey(ResourceType type, String itemId) {
        public RecycleKey {
            Objects.requireNonNull(type);
            if (type == ResourceType.CALENDAR_SERIES) {
                if (itemId == null || !UUID.fromString(itemId).toString().equals(itemId)) {
                    throw new IllegalArgumentException("Expected a canonical calendar series recycle UUID");
                }
            } else {
                PosId.parse(itemId);
            }
        }
    }

    public record Restored(Ref target, PosId revision, List<Ref> unavailableReferences) {
        public Restored { unavailableReferences = List.copyOf(unavailableReferences); }
    }
    public record Purging(Ref target, String status) {}
    public record PurgeOutcome(Optional<Purging> assetPurge) {}
    public record Page<T>(List<T> items, String nextCursor) {
        public Page { items = List.copyOf(items); }
    }

    public record StagedInput(String mediaType, long bytes, InputStream content) {}
    public record SourceFragment(String location, String text) {}
    public record ExtractedSource(List<SourceFragment> fragments,
                                  @com.fasterxml.jackson.annotation.JsonIgnore UUID uploadId) {
        public ExtractedSource(List<SourceFragment> fragments) { this(fragments, null); }
        public ExtractedSource { fragments = List.copyOf(fragments); }
    }
    public record Analysis(String kind, JsonNode candidates, String message) {}
    public record ConfirmedResult(Action action, Ref target, String title, String revision) {}
    public record StepSpec(String stepId, Action action, JsonNode args, List<String> dependsOn) {
        public StepSpec { dependsOn = List.copyOf(dependsOn); }
    }
    public record ExecutionIdentity(UUID operationId, long planVersion, String stepId, String direction,
                                    Optional<UUID> undoBatchId, long generation) {}
    public record StepOutput(JsonNode fields) {}
    public record StepExecution(ReceiptStatus status, Optional<StepOutput> result) {}
    public record ActionBinding<A, R>(Action action, Class<A> payloadType, Class<R> resultType,
                                      ApprovedAction<A, R> handler) {}

    public record TypedProvider<T>(ResourceType type, T provider) {
        public TypedProvider {
            Objects.requireNonNull(type);
            Objects.requireNonNull(provider);
        }

        public static <T> Map<ResourceType, T> index(List<TypedProvider<T>> providers) {
            Map<ResourceType, T> byType = new EnumMap<>(ResourceType.class);
            for (TypedProvider<T> provider : providers) {
                if (byType.putIfAbsent(provider.type(), provider.provider()) != null) {
                    throw new IllegalStateException("Duplicate provider for " + provider.type());
                }
            }
            return Map.copyOf(byType);
        }
    }
}
