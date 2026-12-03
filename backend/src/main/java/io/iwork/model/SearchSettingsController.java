package io.iwork.model;

import io.iwork.identity.Caller;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin")
class SearchSettingsController {
    private final SearchSettingsService service;

    SearchSettingsController(SearchSettingsService service) {
        this.service = service;
    }

    @GetMapping("/search-settings")
    SearchSettingsService.View settings(@AuthenticationPrincipal Caller caller) {
        return service.view(caller, SearchSettingsService.Kind.SEARCH);
    }

    @PutMapping("/search-settings")
    SearchSettingsService.View save(
            @AuthenticationPrincipal Caller caller,
            @RequestBody SearchSettingsService.Change input) {
        return service.save(caller, input, SearchSettingsService.Kind.SEARCH);
    }

    @GetMapping("/fetch-settings")
    SearchSettingsService.View fetchSettings(@AuthenticationPrincipal Caller caller) {
        return service.view(caller, SearchSettingsService.Kind.FETCH);
    }

    @PutMapping("/fetch-settings")
    SearchSettingsService.View saveFetch(
            @AuthenticationPrincipal Caller caller,
            @RequestBody SearchSettingsService.Change input) {
        return service.save(caller, input, SearchSettingsService.Kind.FETCH);
    }
}
