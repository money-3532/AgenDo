package agendo.application.query;

import agendo.common.contract.PhasePorts.*;
import agendo.common.http.BusinessRequest.Failure;
import agendo.note.service.NoteService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
class SearchService {
    private final Map<ResourceType, OwnedSearch> owners;

    SearchService(List<TypedProvider<OwnedSearch>> owners) {
        this.owners = TypedProvider.index(owners);
    }

    Page<SearchHit> search(SessionActor actor, SearchFilter filter) {
        var type = filter.types().get(0);
        var owner = owners.get(type);
        if (owner == null) throw new Failure(503, "DEPENDENCY_UNAVAILABLE", "此类事项暂不可搜索");
        return owner.search(actor, filter);
    }
}

@Configuration(proxyBeanMethods = false)
class NoteSearchRegistration {
    @Bean
    TypedProvider<OwnedSearch> noteSearch(NoteService notes) {
        return new TypedProvider<>(ResourceType.NOTE, notes);
    }
}
