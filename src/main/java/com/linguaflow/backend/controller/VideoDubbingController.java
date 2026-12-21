package com.linguaflow.backend.controller;

import com.linguaflow.backend.dto.VideoDubbingStatus;
import com.linguaflow.backend.service.ElevenLabsDubbingService;
import com.linguaflow.backend.service.SyncLabsDubbingService;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/video-dubbing")
public class VideoDubbingController {
    private final SyncLabsDubbingService dubbingService;
    private final ElevenLabsDubbingService legacyDubbingService;

    public VideoDubbingController(SyncLabsDubbingService dubbingService, ElevenLabsDubbingService legacyDubbingService) {
        this.dubbingService = dubbingService;
        this.legacyDubbingService = legacyDubbingService;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public VideoDubbingStatus create(
            @RequestPart("video") MultipartFile video,
            @RequestParam(defaultValue = "") String sourceLanguage,
            @RequestParam String targetLanguage,
            @RequestParam double durationSeconds,
            @RequestParam boolean confirmedCost,
            Authentication authentication) {
        return dubbingService.create(video, sourceLanguage, targetLanguage, durationSeconds,
                confirmedCost, authentication.getName());
    }

    @GetMapping("/{jobId}")
    public VideoDubbingStatus status(@PathVariable String jobId, Authentication authentication) {
        return dubbingService.status(jobId, authentication.getName());
    }

    @GetMapping(value = "/{jobId}/video", produces = "video/mp4")
    public ResponseEntity<org.springframework.core.io.Resource> video(@PathVariable String jobId, Authentication authentication) {
        return ResponseEntity.ok().contentType(MediaType.valueOf("video/mp4"))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(dubbingService.video(jobId, authentication.getName()));
    }

    @GetMapping(value = "/{jobId}/audio", produces = "audio/flac")
    public ResponseEntity<FileSystemResource> audio(@PathVariable String jobId, Authentication authentication) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("audio/flac"))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(legacyDubbingService.audio(jobId, authentication.getName()));
    }

}
