package com.linguaflow.backend.dto;

public record TranslationResponse(
        String sourceText,
        String translatedText,
        String sourceLanguage,
        String targetLanguage
) {}
