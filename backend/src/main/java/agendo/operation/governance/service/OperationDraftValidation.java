package agendo.operation.governance.service;

import agendo.calendar.service.CalendarService;
import agendo.common.contract.PhasePorts.Action;
import agendo.common.contract.PhasePorts.ResourceType;
import agendo.common.contract.PosId;
import agendo.common.http.BusinessRequest.Failure;
import agendo.note.entity.NoteBody;
import agendo.todo.api.TodoDraft;
import agendo.todo.service.TodoService;
import tools.jackson.databind.JsonNode;

import java.util.Set;
import java.util.UUID;

public final class OperationDraftValidation {
    private OperationDraftValidation() {}

    public static void validate(Action action, JsonNode fields) {
        switch (action) {
            case CALENDAR_CREATE -> CalendarService.validateAgentCreate(fields);
            case TODO_CREATE -> {
                TodoDraft.validate(fields, true);
                TodoService.validateAgentReminder(fields);
            }
            case NOTE_CREATE -> {
                NoteBody.keys(fields, Set.of("title", "body"));
                var title = fields.path("title").asString("").strip();
                if (!fields.path("title").isString() || title.isEmpty() || title.codePointCount(0, title.length()) > 200) {
                    throw invalid("备忘标题为空、不是文字或超过200字，请填写1到200字的标题。");
                }
                NoteBody.parse(fields.path("body"));
            }
            case ASSET_SAVE -> {
                try {
                    UUID.fromString(fields.path("uploadId").asString(""));
                } catch (IllegalArgumentException invalid) {
                    throw invalid("请先选择需要保存的上传文件");
                }
            }
            case RELATION_CREATE -> {
                if (!fields.propertyNames().equals(Set.of("left", "right"))
                        || !relationEndpoint(fields.path("left")) || !relationEndpoint(fields.path("right"))) {
                    throw invalid("请先选定要关联的两个已有事项或文件；临时附件需要先保存。");
                }
            }
            case RELATION_DELETE -> requireTarget(fields.path("id"));
            case TODO_UPDATE, NOTE_UPDATE, ASSET_UPDATE, CALENDAR_UPDATE -> {
                requireVersionedTarget(action, fields);
                if (!fields.path("changes").isObject() || fields.path("changes").isEmpty()
                        || fields.path("changes").has("revision")) throw invalid("请说明要修改哪些字段");
                if (action == Action.TODO_UPDATE) {
                    TodoDraft.validate(fields.path("changes"), false);
                    TodoService.validateAgentReminder(fields.path("changes"));
                }
                if (action == Action.NOTE_UPDATE && fields.path("changes").has("body")) {
                    NoteBody.parse(fields.path("changes").path("body"));
                }
            }
            case TODO_SET_STATE -> {
                requireVersionedTarget(action, fields);
                if (!Set.of("COMPLETE", "CANCEL", "REOPEN").contains(fields.path("action").asString(""))) {
                    throw invalid("请选择完成、取消或重新打开待办。");
                }
            }
            case TODO_DELETE, NOTE_DELETE, CALENDAR_DELETE -> requireVersionedTarget(action, fields);
        }
    }

    private static void requireVersionedTarget(Action action, JsonNode fields) {
        var target = fields.path("id");
        if ((action == Action.CALENDAR_UPDATE || action == Action.CALENDAR_DELETE) && fields.has("seriesId")) {
            target = fields.path("seriesId");
            if (fields.has("id") || !validId(fields.path("occurrenceNo")) || !fields.path("scope").isString()) {
                throw invalid("请确认是哪一次重复日程，以及要修改或移除的范围");
            }
        }
        requireTarget(target);
        if (!target.isObject() && !validId(fields.path("revision"))) {
            throw invalid("没有取得该事项的最新版本，请先定位要处理的事项");
        }
    }

    private static void requireTarget(JsonNode target) {
        if (!validId(target) && !fromStep(target)) throw invalid("请先定位要处理的事项");
    }

    private static boolean relationEndpoint(JsonNode node) {
        if (fromStep(node)) return true;
        if (!node.isObject() || !node.propertyNames().equals(Set.of("type", "id"))
                || !node.path("type").isString() || !validId(node.path("id"))) return false;
        try {
            ResourceType.valueOf(node.path("type").asString());
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean fromStep(JsonNode node) {
        return node.isObject() && node.propertyNames().equals(Set.of("fromStep", "output"))
                && node.path("fromStep").isString()
                && "target".equals(node.path("output").asString());
    }

    private static boolean validId(JsonNode node) {
        try {
            PosId.fromJson(node);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static Failure invalid(String message) {
        return new Failure(422, "VALIDATION_FAILED", message);
    }
}
