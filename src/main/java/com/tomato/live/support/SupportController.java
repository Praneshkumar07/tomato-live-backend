package com.tomato.live.support;

import com.tomato.live.auth.UserPrincipal;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
public class SupportController {

    private final AiSupportService aiSupportService;

    public SupportController(AiSupportService aiSupportService) {
        this.aiSupportService = aiSupportService;
    }

    @PostMapping("/ask")
    public SupportDtos.AskResponse ask(
            @AuthenticationPrincipal UserPrincipal actor,
            @Valid @RequestBody SupportDtos.AskRequest req) {
        return aiSupportService.ask(actor, req);
    }
}
