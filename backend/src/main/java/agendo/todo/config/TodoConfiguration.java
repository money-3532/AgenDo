package agendo.todo.config;

import agendo.common.contract.PhasePorts.*;
import agendo.todo.service.TodoService;
import agendo.todo.api.TodoModuleApi.Deleted;
import agendo.todo.service.TodoApprovedActions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class TodoConfiguration {
    @Bean
    TypedProvider<ReminderTitle> todoTitle(TodoService todos) {
        return new TypedProvider<>(ResourceType.TODO, todos::reminderTitle);
    }

    @Bean
    TypedProvider<ReferenceOwner> todoReferences(TodoService todos) {
        return new TypedProvider<>(ResourceType.TODO, todos);
    }

    @Bean
    TypedProvider<ReferenceSnapshotReader> todoReferenceSnapshots(TodoService todos) {
        return new TypedProvider<>(ResourceType.TODO, todos::referenceSnapshot);
    }

    @Bean
    TypedProvider<OwnedSearch> todoSearch(TodoService todos) {
        return new TypedProvider<>(ResourceType.TODO, todos::search);
    }

    @Bean
    TypedProvider<ReminderEligibility> todoReminderEligibility(TodoService todos) {
        return new TypedProvider<>(ResourceType.TODO, todos);
    }

    @Bean
    ActionBinding<TodoApprovedActions.Create, Todo> approvedTodoCreate(TodoApprovedActions actions) {
        return new ActionBinding<>(Action.TODO_CREATE, TodoApprovedActions.Create.class, Todo.class, actions::create);
    }

    @Bean
    ActionBinding<TodoApprovedActions.Update, Todo> approvedTodoUpdate(TodoApprovedActions actions) {
        return new ActionBinding<>(Action.TODO_UPDATE, TodoApprovedActions.Update.class, Todo.class, actions::update);
    }

    @Bean
    ActionBinding<TodoApprovedActions.Delete, Deleted> approvedTodoDelete(TodoApprovedActions actions) {
        return new ActionBinding<>(Action.TODO_DELETE, TodoApprovedActions.Delete.class, Deleted.class, actions::delete);
    }

    @Bean
    ActionBinding<TodoApprovedActions.SetState, Todo> approvedTodoState(TodoApprovedActions actions) {
        return new ActionBinding<>(Action.TODO_SET_STATE, TodoApprovedActions.SetState.class, Todo.class, actions::state);
    }
}
