package agendo.relation;

import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.nio.file.Path;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RelationAndCompositeTest {
    @TempDir
    Path files;

    @Test
    void compositeReplayKeepsTheSameItemsAndRelations() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(TodoFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase04-relation-test",
                "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var user = http.as("a");
            var session = user.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", "phase04-relation-test"));
            var actor = app.getBean(agendo.user.service.UserSessionService.class)
                    .fromCookie(session.cookie().substring("JSESSIONID=".length())).orElseThrow().session().actor();
            var upload = phasefixtures.AssetHttpFixtures.uploadFile(app, session);
            var json = tools.jackson.databind.json.JsonMapper.builder().build();
            var fields = json.createObjectNode().put("title", "With file");
            fields.putArray("newAssets").addObject().put("uploadId", upload).put("inLibrary", true);
            var provider = app.getBean(TodoCompositeCreate.class);
            var key = Optional.of(UUID.randomUUID());
            var result = provider.create(actor, new CreateTodoRequest(fields), key);
            var reordered = json.createObjectNode();
            reordered.set("newAssets", fields.path("newAssets"));
            reordered.put("title", "With file");
            assertEquals(result.id(), provider.create(actor, new CreateTodoRequest(reordered), key).id());
            assertEquals(1, user.json("GET", "/library", null).body().path("items").size());
            assertEquals(1, user.json("GET", "/relations?type=TODO&id=42", null).body().path("items").size());
        }
    }

    @Test
    void recycledTodoRelationRemainsAFileReference() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(TodoFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase04-relation-test",
                "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var user = http.as("a");
            var session = user.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", "phase04-relation-test"));
            var asset = phasefixtures.AssetHttpFixtures.saveFile(app, http, session);
            var todo = Map.of("type", "TODO", "id", "42");
            var file = Map.of("type", "ASSET", "id", asset);
            var relation = user.json("POST", "/relations", Map.of("left", todo, "right", file));
            assertEquals(201, relation.status());
            app.getBean(TodoState.class).recycled = true;
            assertEquals(409, user.json("DELETE", "/assets/" + asset + "?revision=1", null).status());
            var references = user.json("GET", "/assets/" + asset + "/references", null);
            assertEquals("RELATION", references.text("/items/0/kind"));
            assertTrue(references.body().at("/items/0/inRecycleBin").asBoolean());
            assertEquals("2", references.text("/items/0/revision"));
            assertEquals(relation.text("/id"), references.text("/items/0/relationId"));
            assertEquals(204, user.json("DELETE", "/relations/" + relation.text("/id"), null).status());
            assertEquals(200, user.json("DELETE", "/assets/" + asset + "?revision=1", null).status());
        }
    }

    @Test
    void registersOnlyTheApprovedLibraryActions() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=phase04-relation-test", "--agendo.files.root=" + files)) {
            var actions = app.getBeansOfType(ActionBinding.class).values().stream().map(ActionBinding::action)
                    .filter(action -> !action.name().startsWith("TODO_") && !action.name().startsWith("CALENDAR_"))
                    .toList();
            assertEquals(7, actions.size());
            assertEquals(java.util.Set.of(Action.NOTE_CREATE, Action.NOTE_UPDATE, Action.NOTE_DELETE,
                    Action.ASSET_SAVE, Action.ASSET_UPDATE, Action.RELATION_CREATE, Action.RELATION_DELETE),
                    java.util.Set.copyOf(actions));
        }
    }

    @Test
    void permanentlyRemovingANoteLeavesAnUnavailableHint() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(TodoFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase04-relation-test",
                "--agendo.files.root=" + files)) {
            var user = new PhaseHttp(app).as("a");
            assertEquals(200, user.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", "phase04-relation-test")).status());
            var note = user.json("POST", "/notes", Map.of("title", "Related note"));
            var todo = Map.of("type", "TODO", "id", "42");
            var related = Map.of("type", "NOTE", "id", note.text("/id"));
            assertEquals(201, user.json("POST", "/relations", Map.of("left", todo, "right", related)).status());
            var deleted = user.json("DELETE", "/notes/" + note.text("/id")
                    + "?revision=" + note.text("/revision"), null);
            var list = user.json("GET", "/relations?type=TODO&id=42", null);
            assertEquals("IN_RECYCLE_BIN", list.text("/items/0/otherEndpointState"));
            var purged = user.json("POST", "/recycle-bin/NOTE/" + deleted.text("/recycleItemId") + "/purge",
                    Map.of("revision", deleted.text("/recycleRevision"), "confirmed", true));
            assertEquals(204, purged.status(), purged.body().toString());
            var missing = user.json("GET", "/relations?type=TODO&id=42", null);
            assertEquals("NOTE", missing.text("/items/0/unavailable/type"));
            assertFalse(missing.body().at("/items/0").has("relation"));
        }
    }

    @Test
    void raceKeepsReferenceConsistent() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(TodoFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase04-relation-test",
                "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var user = http.as("a");
            var session = user.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", "phase04-relation-test"));
            assertEquals(200, session.status());
            var actor = app.getBean(agendo.user.service.UserSessionService.class)
                    .fromCookie(session.cookie().substring("JSESSIONID=".length())).orElseThrow().session().actor();
            var tx = app.getBean(org.springframework.transaction.support.TransactionTemplate.class);
            var relations = app.getBean(agendo.relation.service.RelationService.class);
            var deletion = app.getBean(agendo.application.usecase.asset.GuardAssetDeletion.class);
            var workers = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                for (boolean linkFirst : List.of(true, false)) {
                    String asset = phasefixtures.AssetHttpFixtures.saveFile(app, http, session);
                    var file = new Ref(ResourceType.ASSET, PosId.parse(asset));
                    var todo = new Ref(ResourceType.TODO, PosId.parse("42"));
                    var ready = new java.util.concurrent.CountDownLatch(1);
                    var filePath = "/assets/" + asset;
                    var contender = tx.execute(transaction -> {
                        if (linkFirst) relations.create(actor, todo, file);
                        else deletion.recycle(actor, file.id(), PosId.parse("1"));
                        var future = workers.submit(() -> {
                            ready.countDown();
                            return linkFirst
                                    ? user.json("DELETE", filePath + "?revision=1", null)
                                    : user.json("POST", "/relations", Map.of("left", todo, "right", file));
                        });
                        try {
                            assertTrue(ready.await(3, java.util.concurrent.TimeUnit.SECONDS));
                            assertThrows(java.util.concurrent.TimeoutException.class,
                                    () -> future.get(200, java.util.concurrent.TimeUnit.MILLISECONDS));
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(interrupted);
                        }
                        return future;
                    });
                    var response = contender.get(7, java.util.concurrent.TimeUnit.SECONDS);
                    assertEquals(linkFirst ? 409 : 404, response.status(), response.body().toString());
                    if (linkFirst) assertEquals("ASSET_IN_USE", response.text("/code"));
                    assertEquals(linkFirst ? 200 : 404, user.json("GET", filePath, null).status());
                }
            } finally {
                workers.shutdownNow();
            }
        }
    }

    @Test
    void compositeSaveRollback() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(TodoFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase04-relation-test",
                "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            var user = http.as("a");
            var session = user.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", "phase04-relation-test"));
            assertEquals(200, session.status());
            var prior = phasefixtures.AssetHttpFixtures.saveFile(app, http, session);
            var upload = phasefixtures.AssetHttpFixtures.uploadFile(app, session);
            var command = tools.jackson.databind.json.JsonMapper.builder().build().valueToTree(Map.of(
                    "title", "Fail this todo", "newAssets", List.of(Map.of("uploadId", upload, "inLibrary", true))));
            var provider = app.getBeanProvider(TodoCompositeCreate.class).getIfAvailable();
            assertNotNull(provider);
            var actor = app.getBean(agendo.user.service.UserSessionService.class)
                    .fromCookie(session.cookie().substring("JSESSIONID=".length())).orElseThrow().session().actor();
            var failure = assertThrows(agendo.common.http.BusinessRequest.Failure.class,
                    () -> provider.create(actor, new CreateTodoRequest(command), Optional.of(UUID.randomUUID())));
            assertEquals("FIXTURE_TODO_FAILURE", failure.code());
            assertEquals(0, user.json("GET", "/library", null).body().path("items").size());
            assertEquals(200, user.json("GET", "/assets/" + prior, null).status());
            phasefixtures.AssetHttpFixtures.saveUpload(http, session, upload);
        }
    }

    @Test
    void relationIsIdempotent() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(TodoFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=phase04-relation-test",
                "--agendo.files.root=" + files)) {
            var user = new PhaseHttp(app).as("a");
            assertEquals(200, user.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", "phase04-relation-test")).status());
            var note = user.json("POST", "/notes", Map.of("title", "Related note"));
            assertEquals(201, note.status());
            var todo = Map.of("type", "TODO", "id", "42");
            var related = Map.of("type", "NOTE", "id", note.text("/id"));
            var created = user.json("POST", "/relations", Map.of("left", todo, "right", related));
            assertEquals(201, created.status(), created.body().toString());
            var repeated = user.json("POST", "/relations", Map.of("left", related, "right", todo));
            assertEquals(200, repeated.status(), repeated.body().toString());
            assertEquals(created.text("/id"), repeated.text("/id"));
            var list = user.json("GET", "/relations?type=TODO&id=42", null);
            assertEquals(200, list.status());
            assertEquals(1, list.body().path("items").size());
            assertEquals(204, user.json("DELETE", "/relations/" + created.text("/id"), null).status());
            assertEquals(200, user.json("GET", "/notes/" + note.text("/id"), null).status());
        }
    }

    @Test
    void listsTheSameRealRelationBeforeAndAfterItsTodoIsRecycled() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=phase04-relation-test", "--agendo.files.root=" + files)) {
            var user = new PhaseHttp(app).as("a");
            assertEquals(200, user.json("POST", "/session",
                    Map.of("username", "phase01_a", "password", "phase04-relation-test")).status());
            var todo = user.json("POST", "/todos", Map.of("title", "真实待办"));
            var note = user.json("POST", "/notes", Map.of("title", "真实备忘录"));
            assertEquals(201, todo.status());
            assertEquals(201, note.status());
            var relation = user.json("POST", "/relations", Map.of(
                    "left", Map.of("type", "TODO", "id", todo.text("/id")),
                    "right", Map.of("type", "NOTE", "id", note.text("/id"))));
            assertEquals(201, relation.status());
            String path = "/relations?type=NOTE&id=" + note.text("/id");
            var active = user.json("GET", path, null);
            assertEquals(200, active.status(), active.body().toString());
            assertEquals(relation.text("/id"), active.text("/items/0/relation/id"));
            assertEquals("ACTIVE", active.text("/items/0/otherEndpointState"));
            var deleted = user.json("DELETE", "/todos/" + todo.text("/id") + "?revision=" + todo.text("/revision"), null);
            assertEquals(200, deleted.status(), deleted.body().toString());
            var recycled = user.json("GET", path, null);
            assertEquals(200, recycled.status(), recycled.body().toString());
            assertEquals(relation.text("/id"), recycled.text("/items/0/relation/id"));
            assertEquals("IN_RECYCLE_BIN", recycled.text("/items/0/otherEndpointState"));
            var restored = user.json("POST", "/recycle-bin/TODO/" + deleted.text("/recycleItemId") + "/restore",
                    Map.of("revision", deleted.text("/recycleRevision")));
            assertEquals(200, restored.status(), restored.body().toString());
            var activeAgain = user.json("GET", path, null);
            assertEquals(200, activeAgain.status(), activeAgain.body().toString());
            assertEquals(relation.text("/id"), activeAgain.text("/items/0/relation/id"));
            assertEquals("ACTIVE", activeAgain.text("/items/0/otherEndpointState"));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TodoFixture {
        @Bean
        static org.springframework.beans.factory.config.BeanFactoryPostProcessor isolateTodoReferences() {
            return PhaseTestContext.replaceProviders("todoReferences", "todoReferenceSnapshots");
        }

        @Bean
        TodoState todoState() {
            return new TodoState();
        }

        @Bean
        TypedProvider<ReferenceSnapshotReader> fixtureTodoSnapshot(TodoState state) {
            return new TypedProvider<>(ResourceType.TODO, (actor, target) -> {
                if (!target.id().equals(PosId.parse("42"))) throw agendo.common.http.BusinessRequest.missing();
                return new ReferenceSnapshot(PosId.parse(state.recycled ? "2" : "1"), state.recycled);
            });
        }
        @Bean
        @org.springframework.context.annotation.Primary
        TodoOwner fixtureTodoCreate() {
            return (actor, command) -> {
                var title = command.fields().path("title").asString();
                if ("Fail this todo".equals(title)) throw new agendo.common.http.BusinessRequest.Failure(
                        422, "FIXTURE_TODO_FAILURE", "测试待办保存失败");
                return new Todo(PosId.parse("42"), PosId.parse("1"), title, null,
                        null, "NONE", null, "CLOSED", "OPEN", "OPEN");
            };
        }

        @Bean
        TypedProvider<ReferenceOwner> fixtureTodoReference() {
            return new TypedProvider<>(ResourceType.TODO, (actor, target) -> {
                if (!target.id().equals(PosId.parse("42"))) throw agendo.common.http.BusinessRequest.missing();
            });
        }
    }

    static class TodoState {
        volatile boolean recycled;
    }
}
