package com.linguaflow.backend;

import com.linguaflow.backend.dto.VideoDubbingStatus;
import com.linguaflow.backend.service.SyncLabsDubbingService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SyncLabsDubbingServiceLocalTest {
    private HttpServer server;
    private Path folder;
    private Path fixture;
    private final AtomicReference<byte[]> outputBody = new AtomicReference<>();
    private final AtomicReference<String> outputContentType = new AtomicReference<>("application/octet-stream");

    @BeforeEach
    void startLocalMock() throws Exception {
        folder = Files.createTempDirectory("linguaflow-sync-test-");
        fixture = folder.resolve("fixture.mp4");
        Process ffmpeg = new ProcessBuilder("C:/ffmpeg/bin/ffmpeg.exe", "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=size=320x240:rate=24", "-f", "lavfi", "-i",
                "sine=frequency=440:sample_rate=48000", "-t", "2", "-c:v", "libx264", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-movflags", "+faststart", fixture.toString()).start();
        assertEquals(0, ffmpeg.waitFor(), "FFmpeg debía crear el fixture MP4 local");
        outputBody.set(Files.readAllBytes(fixture));

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/generate", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                exchange.getRequestBody().readAllBytes();
                send(exchange, 201, "application/json", "{\"id\":\"local-job\",\"status\":\"PENDING\"}".getBytes());
            } else {
                String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/output";
                send(exchange, 200, "application/json", ("{\"id\":\"local-job\",\"status\":\"COMPLETED\",\"outputUrl\":\"" + url + "\"}").getBytes());
            }
        });
        server.createContext("/v2/generations/", exchange -> {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/output";
            send(exchange, 200, "text/plain", url.getBytes());
        });
        server.createContext("/output", exchange -> send(exchange, 200, outputContentType.get(), outputBody.get()));
        server.start();
    }

    @AfterEach
    void stopLocalMock() throws Exception {
        if (server != null) server.stop(0);
        if (folder != null) try (var files = Files.list(folder)) { files.forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException ignored) { } }); }
        if (folder != null) Files.deleteIfExists(folder);
    }

    @Test
    void onlyMarksCompletedAfterDownloadingAndProbingRealMp4Bytes() {
        SyncLabsDubbingService service = service();
        VideoDubbingStatus created = create(service);
        VideoDubbingStatus finished = service.status(created.jobId(), "tester@example.test");

        assertEquals("completed", finished.status());
        assertTrue(finished.message().contains("validado"));
        assertDoesNotThrow(() -> service.video(created.jobId(), "tester@example.test"));
    }

    @Test
    void rejectsJsonEvenWhenDownloadReturnsHttp200() {
        outputBody.set("{\"error\":\"not a video\"}".getBytes());
        outputContentType.set("application/json");
        SyncLabsDubbingService service = service();
        VideoDubbingStatus created = create(service);
        VideoDubbingStatus finished = service.status(created.jobId(), "tester@example.test");

        assertEquals("failed", finished.status());
        assertTrue(finished.message().contains("firma MP4"));
        assertThrows(ResponseStatusException.class, () -> service.video(created.jobId(), "tester@example.test"));
    }

    private SyncLabsDubbingService service() {
        return new SyncLabsDubbingService("mock-key", "C:/ffmpeg/bin/ffmpeg.exe", "C:/ffmpeg/bin/ffprobe.exe",
                "http://127.0.0.1:" + server.getAddress().getPort());
    }

    private VideoDubbingStatus create(SyncLabsDubbingService service) {
        try {
            return service.create(new MockMultipartFile("video", "fixture.mp4", "video/mp4", Files.readAllBytes(fixture)),
                    "es", "en", 2, true, "tester@example.test");
        } catch (IOException ex) { throw new AssertionError(ex); }
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        try (var stream = exchange.getResponseBody()) { stream.write(body); }
    }
}
