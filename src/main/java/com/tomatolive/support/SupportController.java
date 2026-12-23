package com.tomatolive.support;

import com.tomatolive.auth.AuthUserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
@Tag(name = "Support", description = "AI-assisted, database-grounded customer support")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    @PreAuthorize("hasRole('CUSTOMER')")
    @Operation(summary = "Ask a support question grounded in verified order, rider, and ETA records")
    public ResponseEntity<SupportAskResponse> ask(
            @AuthenticationPrincipal AuthUserPrincipal principal,
            @Valid @RequestBody SupportAskRequest request
    ) {
        return ResponseEntity.ok(supportService.ask(principal.getUserId(), request));
    }
}
