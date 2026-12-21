package com.linguaflow.backend.controller;

import com.linguaflow.backend.dto.TranslateRequest;
import com.linguaflow.backend.dto.TranslationResponse;
import com.linguaflow.backend.service.TranslationService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/translate")
public class TranslationController {
    private final TranslationService translationService;

    public TranslationController(TranslationService translationService) {
        this.translationService = translationService;
    }

    @PostMapping
    public TranslationResponse translate(@Valid @RequestBody TranslateRequest request) {
        return translationService.translate(request);
    }

    @PostMapping(value = "/audio", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public TranslationResponse translateAudio(
            @RequestPart("audio") MultipartFile audio,
            @RequestParam(defaultValue = "auto") String sourceLanguage,
            @RequestParam String targetLanguage) {
        return translationService.translateAudio(audio, sourceLanguage, targetLanguage);
    }
}
