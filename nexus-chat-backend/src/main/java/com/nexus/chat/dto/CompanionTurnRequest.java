package com.nexus.chat.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record CompanionTurnRequest(@NotNull @Positive Long roleId, @NotBlank String content,
                                   String sceneKey, String clientMsgId,
                                   @NotNull @Valid CompanionSessionToken expectedSession) {}
