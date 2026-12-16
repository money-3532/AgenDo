package agendo.application.recycle;

import agendo.common.contract.PhasePorts.*;
import agendo.common.contract.PosId;
import agendo.relation.api.RelationModuleApi;
import agendo.todo.api.TodoModuleApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
class TodoRecycleHandler implements OwnedRecycle {
    private final TodoModuleApi todos;
    private final RelationModuleApi relations;

    TodoRecycleHandler(TodoModuleApi todos, RelationModuleApi relations) {
        this.todos = todos;
        this.relations = relations;
    }

    @Override
    public Page<RecycleItem> list(SessionActor actor, ListFilter filter) {
        return todos.listRecycled(actor, filter);
    }

    @Override
    @Transactional
    public Restored restore(SessionActor actor, RecycleKey key, PosId revision) {
        var restored = todos.restore(actor, PosId.parse(key.itemId()), revision);
        return new Restored(restored.target(), restored.revision(), relations.recycledReferences(actor, restored.target()));
    }

    @Override
    @Transactional
    public PurgeOutcome purge(SessionActor actor, RecycleKey key, PosId revision) {
        var id = PosId.parse(key.itemId());
        todos.lockRecycled(actor, id, revision);
        relations.recordPurged(actor, new Ref(ResourceType.TODO, id));
        todos.removeRecycled(actor, id);
        return new PurgeOutcome(Optional.empty());
    }
}

@Configuration(proxyBeanMethods = false)
class TodoRecycleRegistration {
    @Bean
    TypedProvider<OwnedRecycle> todoRecycle(TodoRecycleHandler handler) {
        return new TypedProvider<>(ResourceType.TODO, handler);
    }
}
