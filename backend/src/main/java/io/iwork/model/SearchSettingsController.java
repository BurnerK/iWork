package io.iwork.model;

import io.iwork.identity.Caller;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/search-settings")
class SearchSettingsController {
    private final SearchSettingsService service;

    SearchSettingsController(SearchSettingsService service) {
        this.service = service;
    }

    @GetMapping
    SearchSettingsService.View settings(@AuthenticationPrincipal Caller caller) {
        return service.view(caller);
    }

    @PutMapping
    SearchSettingsService.View save(
            @AuthenticationPrincipal Caller caller,
            @RequestBody SearchSettingsService.Change input) {
        return service.save(caller, input);
    }
}
