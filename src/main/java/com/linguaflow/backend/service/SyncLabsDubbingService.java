package com.linguaflow.backend.service;

import com.linguaflow.backend.dto.VideoDubbingStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class SyncLabsDubbingService {
    private static final Logger log = LoggerFactory.getLogger(SyncLabsDubbingService.class);
    private static final long MAX_VIDEO_BYTES = 500L * 1024 * 1024;
    private static final long MAX_OUTPUT_BYTES = 500L * 1024 * 1024;
    private static final double MAX_DURATION_SECONDS = 10.0;
    private final RestClient client;
    private final RestClient downloads;
    private final String baseUrl;
    private final String apiKey;
    private final String ffmpegPath;
    private final String ffprobePath;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    public SyncLabsDubbingService(
            @Value("${app.sync.api-key:}") String apiKey,
            @Value("${app.video.ffmpeg-path:ffmpeg}") String ffmpegPath,
            @Value("${app.video.ffprobe-path:ffprobe}") String ffprobePath,
            @Value("${app.sync.base-url:https://api.sync.so}") String baseUrl) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.ffmpegPath = ffmpegPath == null || ffmpegPath.isBlank() ? "ffmpeg" : ffmpegPath.trim();
        this.ffprobePath = ffprobePath == null || ffprobePath.isBlank() ? "ffprobe" : ffprobePath.trim();
        this.baseUrl = baseUrl == null || baseUrl.isBlank() ? "https://api.sync.so" : baseUrl.replaceAll("/+$", "");
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        var factory = new org.springframework.http.client.JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMinutes(5));
        this.client = RestClient.builder().requestFactory(factory)
                .defaultHeader("x-api-key", this.apiKey).build();
        this.downloads = RestClient.builder().requestFactory(factory).build();
    }

    public VideoDubbingStatus create(MultipartFile video, String sourceLanguage, String targetLanguage,
                                     double durationSeconds, boolean confirmedFreeUse, String owner) {
        if (!confirmedFreeUse) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Confirma el uso de una generación del cupo gratuito.");
        if (apiKey.isBlank()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Falta SYNC_API_KEY en el entorno del backend. Configúrala localmente y reinicia Spring Boot.");
        if (video == null || video.isEmpty() || video.getSize() > MAX_VIDEO_BYTES)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecciona un vídeo válido de hasta 500 MB.");
        if (!Double.isFinite(durationSeconds) || durationSeconds <= 0 || durationSeconds > MAX_DURATION_SECONDS)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El vídeo de prueba puede durar como máximo 10 segundos.");
        if (targetLanguage == null || targetLanguage.isBlank() || targetLanguage.equalsIgnoreCase("auto"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecciona un idioma de destino válido.");

        Path sourceFile = null;
        Path mp4File = null;
        try {
            sourceFile = Files.createTempFile("linguaflow-source-", extension(video.getOriginalFilename()));
            video.transferTo(sourceFile);
            MediaProbe sourceProbe = probe(sourceFile);
            if (!sourceProbe.hasVideo()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El archivo no contiene una pista de vídeo válida.");
            if (!sourceProbe.hasAudio()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El vídeo no contiene audio. Activa el micrófono y graba de nuevo.");

            mp4File = Files.createTempFile("linguaflow-sync-", ".mp4");
            log.info("[video-dubbing] Converting source to H.264/AAC MP4 before Sync Labs upload; sourceBytes={} durationLimit={}s",
                    video.getSize(), durationSeconds);
            convertToSyncMp4(sourceFile, mp4File, Math.min(durationSeconds, MAX_DURATION_SECONDS));
            MediaProbe outputProbe = probe(mp4File);
            if (!outputProbe.hasVideo() || !outputProbe.hasAudio() || !outputProbe.h264() || !outputProbe.aac()) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "FFmpeg generó un MP4 que no contiene vídeo H.264 y audio AAC. Revisa ffprobe y los códecs de FFmpeg.");
            }
            if (Files.size(mp4File) <= 0) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "FFmpeg generó un MP4 vacío.");

            FileSystemResource file = new FileSystemResource(mp4File) {
                @Override public String getFilename() { return "linguaflow-video.mp4"; }
            };
            Map<String, Object> dub = new LinkedHashMap<>();
            dub.put("providerName", "elevenlabs");
            dub.put("targetLang", targetLanguage);
            dub.put("sourceLang", sourceLanguage == null || sourceLanguage.isBlank() ? "auto" : sourceLanguage);
            dub.put("cloningStrength", 7);

            var form = new LinkedMultiValueMap<String, Object>();
            form.add("model", "sync-3");
            HttpHeaders videoHeaders = new HttpHeaders();
            videoHeaders.setContentType(MediaType.valueOf("video/mp4"));
            videoHeaders.setContentDisposition(ContentDisposition.formData().name("video").filename("linguaflow-video.mp4").build());
            form.add("video", new HttpEntity<>(file, videoHeaders));
            form.add("dubParams", new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(dub));
            log.info("[video-dubbing] Submitting validated H.264/AAC MP4 to Sync Labs: bytes={} duration={} source={} target={}",
                    Files.size(mp4File), durationSeconds, dub.get("sourceLang"), targetLanguage);
            Map<?, ?> response = client.post().uri(baseUrl + "/v2/generate")
                    .contentType(MediaType.MULTIPART_FORM_DATA).body(form).retrieve().body(Map.class);
            String id = value(response, "id");
            if (id.isBlank()) throw new IllegalStateException("Sync Labs no devolvió el id del trabajo.");
            Job job = new Job(id, owner);
            jobs.put(id, job);
            log.info("[video-dubbing] Sync Labs accepted generation {} with status {}", id, value(response, "status"));
            return new VideoDubbingStatus(id, "queued", progress(response, 5), "Vídeo aceptado por Sync Labs; procesando dentro del cupo gratuito.");
        } catch (RestClientResponseException ex) {
            deleteQuietly(sourceFile);
            deleteQuietly(mp4File);
            log.warn("[video-dubbing] Sync Labs create failed: HTTP {} body={}", ex.getStatusCode().value(), safeDetail(ex));
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, providerMessage(ex, "crear el doblaje"));
        } catch (Exception ex) {
            deleteQuietly(sourceFile);
            deleteQuietly(mp4File);
            if (ex instanceof ResponseStatusException rse) throw rse;
            log.error("[video-dubbing] Could not create Sync Labs generation", ex);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "No se pudo crear el doblaje con Sync Labs. Revisa el log del backend.");
        } finally {
            deleteQuietly(sourceFile);
            deleteQuietly(mp4File);
        }
    }

    private void convertToSyncMp4(Path input, Path output, double durationSeconds) {
        String limit = String.format(Locale.ROOT, "%.3f", durationSeconds);
        runMediaCommand("FFmpeg", ffmpegPath, "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
                "-i", input.toString(), "-t", limit,
                "-map", "0:v:0", "-map", "0:a:0",
                "-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2",
                "-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k", "-ar", "48000",
                "-movflags", "+faststart", output.toString());
    }

    private MediaProbe probe(Path file) {
        String json = runMediaCommand("ffprobe", ffprobePath, "-v", "error", "-show_entries",
                "stream=codec_type,codec_name", "-of", "json", file.toString());
        try {
            var streams = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json).path("streams");
            boolean video = false, audio = false, h264 = false, aac = false;
            for (var stream : streams) {
                String type = stream.path("codec_type").asText("");
                String codec = stream.path("codec_name").asText("");
                video |= type.equals("video");
                audio |= type.equals("audio");
                h264 |= type.equals("video") && codec.equals("h264");
                aac |= type.equals("audio") && codec.equals("aac");
            }
            return new MediaProbe(video, audio, h264, aac);
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "ffprobe no pudo validar las pistas del vídeo.");
        }
    }

    private Path downloadAndValidate(String id, String outputUrl) {
        String candidate = outputUrl == null ? "" : outputUrl.trim();
        RuntimeException firstFailure = null;
        if (!candidate.isBlank()) {
            try {
                return downloadAndValidateUrl(id, candidate);
            } catch (RuntimeException ex) {
                firstFailure = ex;
                log.warn("[video-dubbing] outputUrl download failed for {}; refreshing temporary URL through Sync Labs: {}",
                        id, safeMessage(ex));
            }
        }

        String refreshedUrl = getFreshDownloadUrl(id);
        if (refreshedUrl.isBlank()) {
            throw new IllegalStateException(candidate.isBlank()
                    ? "Sync Labs no devolvió outputUrl ni una URL renovable de descarga."
                    : "Sync Labs no entregó una URL renovable de descarga.", firstFailure);
        }
        try {
            return downloadAndValidateUrl(id, refreshedUrl);
        } catch (RuntimeException ex) {
            if (firstFailure != null) ex.addSuppressed(firstFailure);
            throw ex;
        }
    }

    private String getFreshDownloadUrl(String id) {
        try {
            String body = client.get().uri(baseUrl + "/v2/generations/{id}/download", id)
                    .retrieve().body(String.class);
            if (body == null) return "";
            String value = body.trim();
            if (value.startsWith("\"") && value.endsWith("\"")) {
                try { value = new com.fasterxml.jackson.databind.ObjectMapper().readValue(value, String.class); }
                catch (Exception ignored) { value = value.substring(1, value.length() - 1); }
            }
            log.info("[video-dubbing] Requested fresh Sync Labs download URL for generation {}; URL present={}", id, !value.isBlank());
            return value;
        } catch (RestClientResponseException ex) {
            throw new IllegalStateException("Sync Labs no pudo renovar la descarga (HTTP " + ex.getStatusCode().value()
                    + "): " + safeDetail(ex), ex);
        }
    }

    private Path downloadAndValidateUrl(String id, String url) {
        URI uri;
        try { uri = URI.create(url); }
        catch (IllegalArgumentException ex) { throw new IllegalStateException("Sync Labs devolvió una URL de descarga mal formada.", ex); }
        if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalStateException("Sync Labs devolvió una URL de descarga con protocolo no válido.");
        }
        DownloadResponse downloaded = downloads.get().uri(uri).exchange((request, response) ->
                new DownloadResponse(response.getStatusCode().value(),
                        response.getHeaders().getContentType() == null ? "(missing)" : response.getHeaders().getContentType().toString(),
                        response.getHeaders().getContentLength(), response.getBody().readAllBytes()));
        byte[] bytes = downloaded.body();
        String signature = mp4Signature(bytes);
        log.info("[video-dubbing] Download response id={} httpStatus={} contentType={} contentLength={} actualBytes={} signature={}",
                id, downloaded.status(), downloaded.contentType(), downloaded.contentLength(), bytes.length, signature);
        if (downloaded.status() < 200 || downloaded.status() >= 300) {
            throw new IllegalStateException("Descarga de Sync Labs respondió HTTP " + downloaded.status()
                    + " con Content-Type " + downloaded.contentType() + " y " + bytes.length + " bytes.");
        }
        if (bytes.length == 0) throw new IllegalStateException("Sync Labs devolvió una respuesta vacía (0 bytes).");
        if (bytes.length > MAX_OUTPUT_BYTES) throw new IllegalStateException("El resultado supera el límite local de 500 MB.");
        if (!"ftyp".equals(signature)) {
            String prefix = new String(bytes, 0, Math.min(bytes.length, 160), StandardCharsets.UTF_8)
                    .replaceAll("[\\r\\n\\t]+", " ").replaceAll("[^\\p{Print}]", "?");
            throw new IllegalStateException("El contenido descargado no tiene firma MP4 (ftyp); Content-Type="
                    + downloaded.contentType() + ", bytes=" + bytes.length + ", inicio=" + prefix);
        }

        Path file = null;
        try {
            file = Files.createTempFile("linguaflow-dubbed-", ".mp4");
            Files.write(file, bytes);
            MediaProbe media = probe(file);
            if (!media.hasVideo() || !media.hasAudio()) {
                throw new IllegalStateException("ffprobe encontró pistas incompletas: video=" + media.hasVideo()
                        + ", audio=" + media.hasAudio() + ".");
            }
            if (!media.h264()) throw new IllegalStateException("El MP4 final no contiene vídeo H.264 compatible.");
            return file;
        } catch (RuntimeException | IOException ex) {
            deleteQuietly(file);
            if (ex instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("No se pudo guardar localmente el MP4 descargado.", ex);
        }
    }

    private String mp4Signature(byte[] bytes) {
        if (bytes.length < 8) return "short";
        return new String(bytes, 4, 4, StandardCharsets.US_ASCII);
    }

    private record DownloadResponse(int status, String contentType, long contentLength, byte[] body) {}

    private String runMediaCommand(String tool, String executable, String... args) {
        Path commandLog = null;
        Process process = null;
        try {
            commandLog = Files.createTempFile("linguaflow-" + tool.toLowerCase(Locale.ROOT) + "-", ".log");
            var command = new java.util.ArrayList<String>();
            command.add(executable);
            command.addAll(java.util.List.of(args));
            process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(commandLog.toFile()).start();
            if (!process.waitFor(90, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, tool + " tardó demasiado al procesar el clip de 10 segundos.");
            }
            String output = Files.readString(commandLog, StandardCharsets.UTF_8);
            if (process.exitValue() != 0) {
                String detail = output.length() > 800 ? output.substring(output.length() - 800) : output;
                log.warn("[video-dubbing] {} exited with code {}; detail={}", tool, process.exitValue(), detail.replaceAll("[\\r\\n]+", " "));
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, tool + " no pudo convertir o validar el archivo. Revisa el log del backend.");
            }
            return output;
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (IOException ex) {
            log.error("[video-dubbing] Could not start {} at '{}': {}", tool, executable, ex.getMessage());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "No se encontró " + tool + ". Instálalo en Windows y agrega su carpeta bin al PATH, o configura "
                            + (tool.equals("FFmpeg") ? "FFMPEG_PATH" : "FFPROBE_PATH") + ". No se envió el vídeo a Sync Labs.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, tool + " fue interrumpido. No se envió el vídeo a Sync Labs.");
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            deleteQuietly(commandLog);
        }
    }

    private record MediaProbe(boolean hasVideo, boolean hasAudio, boolean h264, boolean aac) {}

    public VideoDubbingStatus status(String id, String owner) {
        Job job = ownedJob(id, owner);
        if (job.status.equals("completed") || job.status.equals("failed")) return job.toStatus();
        try {
            Map<?, ?> result = client.get().uri(baseUrl + "/v2/generate/{id}?include=progress", id).retrieve().body(Map.class);
            String raw = value(result, "status").toUpperCase();
            int measured = progress(result, job.progress);
            if (raw.equals("COMPLETED")) {
                String outputUrl = value(result, "outputUrl");
                log.info("[video-dubbing] Sync Labs completed id={} outputUrlPresent={} outputFileName={} outputDuration={}",
                        id, !outputUrl.isBlank(), value(result, "outputFileName"), value(result, "outputDuration"));
                try {
                    Path verifiedFile = downloadAndValidate(id, outputUrl);
                    deleteQuietly(job.outputFile);
                    job.outputFile = verifiedFile;
                    job.status = "completed"; job.progress = 100;
                    job.message = "Vídeo descargado y validado: MP4 con vídeo y audio reproducibles.";
                    log.info("[video-dubbing] Verified final MP4 id={} bytes={} status=COMPLETED", id, Files.size(verifiedFile));
                } catch (Exception ex) {
                    job.status = "failed"; job.progress = measured;
                    job.message = "Sync Labs terminó, pero el resultado descargado no es un MP4 válido: " + safeMessage(ex);
                    log.error("[video-dubbing] Completed generation {} failed local output validation: {}", id, job.message);
                }
            } else if (raw.equals("FAILED") || raw.equals("REJECTED") || raw.equals("NO_OP")) {
                job.status = "failed"; job.progress = measured;
                job.message = value(result, "error");
                if (job.message.isBlank()) job.message = "Sync Labs no pudo completar el doblaje. No se cambiará a un plan de pago.";
                log.warn("[video-dubbing] Sync Labs generation {} ended as {}: {}", id, raw, job.message);
            } else {
                job.status = raw.equals("PROCESSING") ? "processing" : "preparing";
                job.progress = measured;
                Object progressObject = result == null ? null : result.get("progress");
                String stage = progressObject instanceof Map<?, ?> map ? value(map, "stage") : "";
                job.message = stage.isBlank() ? "Sync Labs está doblando el vídeo…" : "Sync Labs: " + stage;
            }
            return job.toStatus();
        } catch (RestClientResponseException ex) {
            log.warn("[video-dubbing] Sync Labs status failed for {}: HTTP {} body={}", id, ex.getStatusCode().value(), safeDetail(ex));
            job.status = "failed"; job.message = providerMessage(ex, "consultar el estado");
            return job.toStatus();
        } catch (Exception ex) {
            log.error("[video-dubbing] Could not read generation status for {}", id, ex);
            job.status = "failed"; job.message = "No se pudo leer el estado del doblaje. Revisa el log del backend.";
            return job.toStatus();
        }
    }

    public Resource video(String id, String owner) {
        Job job = ownedJob(id, owner);
        if (!job.status.equals("completed") || job.outputFile == null || !Files.isRegularFile(job.outputFile))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "El vídeo doblado todavía no está disponible.");
        try {
            long bytes = Files.size(job.outputFile);
            if (bytes <= 0) throw new IllegalStateException("El MP4 validado ya no existe o está vacío en el backend.");
            return new FileSystemResource(job.outputFile);
        } catch (Exception ex) {
            log.error("[video-dubbing] Could not download completed output for {}", id, ex);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "El MP4 validado ya no está disponible en Spring Boot. Vuelve a consultar el estado del trabajo existente.");
        }
    }

    private Job ownedJob(String id, String owner) {
        Job job = jobs.get(id);
        if (job == null) {
            if (apiKey.isBlank()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No se encontró el trabajo local; configura SYNC_API_KEY para recuperar su estado remoto.");
            try {
                Map<?, ?> remote = client.get().uri(baseUrl + "/v2/generate/{id}?include=progress", id).retrieve().body(Map.class);
                if (remote == null || !id.equals(value(remote, "id"))) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Sync Labs no encontró ese trabajo existente.");
                job = new Job(id, owner);
                jobs.put(id, job);
                log.info("[video-dubbing] Recovered existing Sync Labs generation by id={} for authenticated owner; no generation was created", id);
            } catch (RestClientResponseException ex) {
                if (ex.getStatusCode().value() == 404 || ex.getStatusCode().value() == 400)
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Sync Labs no encontró ese trabajo existente.");
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "No se pudo recuperar el trabajo existente de Sync Labs (HTTP " + ex.getStatusCode().value() + ").");
            }
        }
        if (!job.owner.equals(owner)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No se encontró el trabajo de doblaje.");
        return job;
    }
    private int progress(Map<?, ?> object, int fallback) {
        Object p = object == null ? null : object.get("progress");
        if (p instanceof Number n) return Math.max(0, Math.min(99, n.intValue()));
        if (p instanceof Map<?, ?> map) {
            for (String key : new String[]{"percent", "percentage", "progress"}) {
                Object value = map.get(key);
                if (value instanceof Number n) return Math.max(0, Math.min(99, n.intValue()));
            }
        }
        String s = value(object, "status").toUpperCase();
        return s.equals("PROCESSING") ? Math.max(fallback, 15) : Math.max(fallback, 5);
    }
    private String value(Map<?, ?> object, String key) { Object v = object == null ? null : object.get(key); return v == null ? "" : String.valueOf(v); }
    private String safeMessage(Throwable error) {
        if (error instanceof ResponseStatusException response && response.getReason() != null) return response.getReason();
        return error.getMessage() == null || error.getMessage().isBlank() ? error.getClass().getSimpleName() : error.getMessage();
    }
    private String extension(String name) { return name != null && name.matches("(?i).+\\.(mp4|mov|webm|m4v|avi|mkv)$") ? name.substring(name.lastIndexOf('.')).toLowerCase() : ".webm"; }
    private void deleteQuietly(Path p) { if (p != null) try { Files.deleteIfExists(p); } catch (IOException ignored) { } }
    private String providerMessage(RestClientResponseException ex, String action) {
        int status = ex.getStatusCode().value();
        if (status == 401) return "Sync Labs rechazó SYNC_API_KEY (HTTP 401). Crea una clave válida en Settings.";
        if (status == 402 || status == 403) return "Sync Labs rechazó la solicitud (HTTP " + status + "). Verifica el cupo de prueba gratis; no se reintentó ni se cambió a un plan de pago.";
        if (status == 429) return "Sync Labs alcanzó un límite de uso. Espera al siguiente reinicio del cupo gratuito.";
        return "Sync Labs no pudo " + action + " (HTTP " + status + "): " + safeDetail(ex);
    }
    private String safeDetail(RestClientResponseException ex) {
        String body = ex.getResponseBodyAsString();
        if (body == null || body.isBlank()) return ex.getStatusText();
        body = body.replaceAll("(?i)(x-api-key|api[_-]?key|authorization)(\\\"?\\s*[:=]\\s*\\\"?)[^\\\",}\\s]+", "$1$2[REDACTED]");
        return body.length() > 400 ? body.substring(0, 400) : body;
    }
    private static final class Job {
        final String id; final String owner; volatile Path outputFile;
        volatile String status = "queued"; volatile int progress = 5; volatile String message = "En cola en Sync Labs.";
        Job(String id, String owner) { this.id = id; this.owner = owner; }
        VideoDubbingStatus toStatus() { return new VideoDubbingStatus(id, status, progress, message); }
    }
}
