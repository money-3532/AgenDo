package agendo.notification.entity;
import agendo.common.contract.PhasePorts.Ref;
import agendo.common.contract.PosId;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record LogicalNotification(PosId id, Ref target, PosId occurrenceNo, Instant scheduledAt,
                                  Instant createdAt, boolean read, boolean dismissed, String summary) {}
