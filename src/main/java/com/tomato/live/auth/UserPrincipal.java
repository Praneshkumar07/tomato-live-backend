package com.tomato.live.auth;

import java.util.UUID;

public record UserPrincipal(UUID userId, Role role) {}
