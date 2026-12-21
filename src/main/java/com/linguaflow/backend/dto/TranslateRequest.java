package com.linguaflow.backend.dto;

import jakarta.validation.constraints.NotBlank;

public record TranslateRequest(
        @NotBlank String text,
        @NotBlank String sourceLanguage,
        @NotBlank String targetLanguage
) {}
