package com.linguaflow.backend.controller;

import com.linguaflow.backend.dto.SpeechSynthesisRequest;
import com.linguaflow.backend.service.LocalSpeechSynthesisService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/voice")
public class LocalSpeechController {
    private final LocalSpeechSynthesisService speech;

    public LocalSpeechController(LocalSpeechSynthesisService speech) {
        this.speech = speech;
    }

    @PostMapping(value = "/synthesize", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "audio/mpeg")
    public ResponseEntity<byte[]> synthesize(@RequestBody SpeechSynthesisRequest request) {
        byte[] audio = speech.synthesize(request.text(), request.targetLanguage());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("audio/mpeg"))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(audio);
    }
}
