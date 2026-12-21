package com.linguaflow.backend.service;

import com.linguaflow.backend.dto.VideoDubbingStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class ElevenLabsDubbingService {
    private static final Logger log = LoggerFactory.getLogger(ElevenLabsDubbingService.class);
    private static final long MAX_VIDEO_BYTES = 500L * 1024 * 1024;
    private static final double MAX_DURATION_SECONDS = 10.0;
    private static final String MODEL_ID = "dubbing_v1"; // Free plan includes watermarked minutes
    private final RestClient client;
    private final RestClient downloadClient;
    private final String apiKey;
    private final String baseUrl;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    public ElevenLabsDubbingService(
            @Value("${app.elevenlabs.api-key:}") String apiKey,
            @Value("${app.elevenlabs.base-url:https://api.elevenlabs.io}") String baseUrl) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl.replaceAll("/$", "");
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMinutes(5));
        this.client = RestClient.builder().requestFactory(requestFactory).defaultHeader("xi-api-key", apiKey).build();
        this.downloadClient = RestClient.builder().requestFactory(requestFactory).build();
    }

    public VideoDubbingStatus create(MultipartFile video, String sourceLanguage, String targetLanguage,
                                     double durationSeconds, boolean confirmedCost, String owner) {
        if (!confirmedCost) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Confirma el uso de minutos gratuitos antes de enviar el vídeo.");
        if (apiKey.isBlank()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Falta ELEVENLABS_API_KEY en el entorno del backend. Configúrala localmente y reinicia Spring Boot.");
        if (video == null || video.isEmpty() || video.getSize() > MAX_VIDEO_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecciona un vídeo de hasta 500 MB.");
        }
        if (!Double.isFinite(durationSeconds) || durationSeconds <= 0 || durationSeconds > MAX_DURATION_SECONDS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Para la prueba gratuita, el vídeo puede durar como máximo 10 segundos.");
        }
        if (targetLanguage == null || targetLanguage.isBlank() || targetLanguage.equalsIgnoreCase("auto")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecciona un idioma de destino válido.");
        }
        log.info("[video-dubbing] Request received: bytes={} duration={}s source={} target={}",
                video.getSize(), durationSeconds, sourceLanguage == null || sourceLanguage.isBlank() ? "auto" : sourceLanguage, targetLanguage);
        log.info("[video-dubbing] Checking Free plan and zero-overage limits before upload");
        verifyFreePlanAndNoOverages();
        log.info("[video-dubbing] Free plan check passed; uploading clip to ElevenLabs");

        Path sourceFile = null;
        try {
            sourceFile = Files.createTempFile("linguaflow-source-", safeExtension(video.getOriginalFilename()));
            video.transferTo(sourceFile);
            Path submittedFile = sourceFile;
            FileSystemResource file = new FileSystemResource(sourceFile) {
                @Override public String getFilename() {
                    return video.getOriginalFilename() == null ? "video.webm" : video.getOriginalFilename();
                }
            };
            var form = new LinkedMultiValueMap<String, Object>();
            form.add("file", file);
            form.add("model_id", MODEL_ID);
            if (sourceLanguage != null && !sourceLanguage.isBlank() && !sourceLanguage.equalsIgnoreCase("auto")) {
                form.add("source_language", sourceLanguage);
            }
            Map<?, ?> response = client.post().uri(baseUrl + "/v1/dubbing/project")
                    .contentType(MediaType.MULTIPART_FORM_DATA).body(form).retrieve().body(Map.class);
            String projectId = value(response, "project_id");
            if (projectId.isBlank()) throw new IllegalStateException("ElevenLabs no devolvió el identificador del doblaje.");
            Job job = new Job(projectId, owner, targetLanguage);
            Object languageIds = response == null ? null : response.get("language_ids");
            if (languageIds instanceof List<?> ids && !ids.isEmpty()) job.languageId = String.valueOf(ids.get(0));
            jobs.put(projectId, job);
            deleteQuietly(submittedFile);
            log.info("[video-dubbing] ElevenLabs created project {} and returned {} language targets", projectId,
                    languageIds instanceof List<?> ids ? ids.size() : 0);
            return new VideoDubbingStatus(projectId, "queued", 0,
                    "Vídeo enviado a ElevenLabs Free. Se usará el doblaje con tu voz original y marca de agua.");
        } catch (RestClientResponseException exception) {
            deleteQuietly(sourceFile);
            log.warn("ElevenLabs rejected dubbing project creation: HTTP {} body={}",
                    exception.getStatusCode().value(), safeProviderDetail(exception));
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    providerErrorMessage(exception, "crear el doblaje"));
        } catch (Exception exception) {
            deleteQuietly(sourceFile);
            if (exception instanceof ResponseStatusException statusException) throw statusException;
            log.error("[video-dubbing] Unexpected error while creating the dubbing project; size={} bytes, duration={}s, source={}, target={}",
                    video == null ? 0 : video.getSize(), durationSeconds, sourceLanguage, targetLanguage, exception);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "No se pudo crear el proyecto gratuito de doblaje con ElevenLabs.");
        }
    }

    private void verifyFreePlanAndNoOverages() {
        try {
            Map<?, ?> subscription = client.get().uri(baseUrl + "/v1/user/subscription").retrieve().body(Map.class);
            String tier = value(subscription, "tier");
            Object extension = subscription == null ? null : subscription.get("max_credit_limit_extension");
            boolean extensionsDisabled = extension instanceof Number number && number.longValue() == 0;
            boolean canExtend = subscription != null && Boolean.parseBoolean(value(subscription, "can_extend_character_limit"));
            if (!"free".equalsIgnoreCase(tier) || canExtend || !extensionsDisabled) {
                throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED,
                        "Por seguridad, el doblaje solo se envía con plan Free y cargos por exceso desactivados.");
            }
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (RestClientResponseException exception) {
            log.warn("[video-dubbing] Free-plan verification failed: HTTP {} body={}",
                    exception.getStatusCode().value(), safeProviderDetail(exception));
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    providerErrorMessage(exception, "verificar el plan gratuito"));
        } catch (Exception exception) {
            log.error("[video-dubbing] Unexpected failure while checking the Free subscription; upload was not started", exception);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "No se pudo comprobar el plan gratuito. No se envió el vídeo.");
        }
    }

    public VideoDubbingStatus status(String projectId, String owner) {
        Job job = ownedJob(projectId, owner);
        if (job.status.equals("completed") || job.status.equals("failed")) return job.toStatus();
        try {
            if (job.languageId.isBlank()) {
                log.debug("[video-dubbing] Poll project {} for source preparation", job.projectId);
                Map<?, ?> project = client.get().uri(baseUrl + "/v1/dubbing/project/{project}", job.projectId)
                        .retrieve().body(Map.class);
                String projectStatus = value(project, "status").toLowerCase();
                if (projectStatus.equals("failed")) {
                    job.status = "failed";
                    job.message = "ElevenLabs no pudo preparar el vídeo para el doblaje.";
                    return job.toStatus();
                }
                if (!projectStatus.equals("ready")) {
                    job.status = "preparing";
                    job.message = "ElevenLabs está preparando y transcribiendo el vídeo…";
                    return job.toStatus();
                }
                Map<?, ?> target = client.post().uri(baseUrl + "/v1/dubbing/project/{project}/language", job.projectId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("target_language", job.targetLanguage,
                                "voice_settings", Map.of("cloning_strength", 7)))
                        .retrieve().body(Map.class);
                job.languageId = value(target, "language_id");
                if (job.languageId.isBlank()) throw new IllegalStateException("ElevenLabs no devolvió el identificador del idioma de destino.");
                log.info("[video-dubbing] Language target queued for project {}", job.projectId);
            }
            Map<?, ?> response = client.get().uri(baseUrl + "/v1/dubbing/project/{project}/language/{language}",
                    job.projectId, job.languageId).retrieve().body(Map.class);
            String state = value(response, "status").toLowerCase();
            if (state.equals("completed")) {
                Object outputs = response == null ? null : response.get("outputs");
                String audioUrl = outputs instanceof Map<?, ?> map ? value(map, "lossless_audio") : "";
                if (audioUrl.isBlank()) throw new IllegalStateException("ElevenLabs completó el doblaje sin devolver el audio.");
                byte[] audio = downloadClient.get().uri(audioUrl).retrieve().body(byte[].class);
                if (audio == null || audio.length == 0) throw new IllegalStateException("ElevenLabs devolvió el audio doblado vacío.");
                job.audioFile = Files.createTempFile("linguaflow-dubbed-", ".flac");
                Files.write(job.audioFile, audio);
                job.status = "completed";
                job.progress = 100;
                job.message = "Doblaje listo. El vídeo conserva tu imagen y la pista nueva conserva tu voz en el idioma elegido.";
            } else if (state.equals("failed")) {
                job.status = "failed";
                job.message = "ElevenLabs no pudo completar el doblaje gratuito. No se cambiará a un modelo de pago.";
            } else {
                job.status = state.equals("processing") ? "processing" : "preparing";
                job.message = state.equals("processing") ? "Traduciendo y doblando con tu voz original…" : "Preparando la transcripción del clip…";
            }
            return job.toStatus();
        } catch (RestClientResponseException exception) {
            log.warn("ElevenLabs dubbing status failed: project={} HTTP {} body={}",
                    job.projectId, exception.getStatusCode().value(), safeProviderDetail(exception));
            job.status = "failed";
            job.progress = 0;
            job.message = providerErrorMessage(exception, "consultar el estado del doblaje");
            return job.toStatus();
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (Exception exception) {
            job.status = "failed";
            job.message = "El doblaje terminó, pero no se pudo guardar su audio.";
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, job.message);
        }
    }

    public FileSystemResource audio(String projectId, String owner) {
        Job job = ownedJob(projectId, owner);
        if (!job.status.equals("completed") || job.audioFile == null || !Files.exists(job.audioFile)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "El audio doblado todavía no está disponible.");
        }
        return new FileSystemResource(job.audioFile);
    }

    private Job ownedJob(String projectId, String owner) {
        Job job = jobs.get(projectId);
        if (job == null || !job.owner.equals(owner)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No se encontró el trabajo de doblaje.");
        return job;
    }

    private String value(Map<?, ?> object, String key) {
        Object result = object == null ? null : object.get(key);
        return result == null ? "" : String.valueOf(result);
    }

    private String providerErrorMessage(RestClientResponseException exception, String operation) {
        if (exception.getStatusCode().value() == 403) {
            return "ElevenLabs devolvió HTTP 403 al " + operation
                    + ". Revisa en ElevenLabs que esta API key tenga habilitado el acceso a Dubbing y que tu cuenta pueda usar Dubbing v1. No se cambiará a un plan de pago.";
        }
        if (exception.getStatusCode().value() == 401) {
            return "ElevenLabs rechazó la API key (HTTP 401). Crea una clave secreta nueva y vuelve a configurarla en el backend.";
        }
        return "ElevenLabs no pudo " + operation + " (HTTP " + exception.getStatusCode().value()
                + "). No se cambiará a un plan de pago.";
    }

    private String safeProviderDetail(RestClientResponseException exception) {
        String detail = exception.getResponseBodyAsString();
        if (detail == null || detail.isBlank()) return exception.getStatusText();
        detail = detail.replaceAll("(?i)(xi-api-key|api[_-]?key|authorization)(\\\"?\\s*[:=]\\s*\\\"?)[^\\\",}\\s]+", "$1$2[REDACTED]");
        return detail.length() > 500 ? detail.substring(0, 500) : detail;
    }

    private String safeExtension(String name) {
        if (name == null || !name.matches("(?i).+\\.(mp4|mov|webm|m4v|avi|mkv)$")) return ".webm";
        return name.substring(name.lastIndexOf('.')).toLowerCase();
    }

    private void deleteQuietly(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); } catch (IOException ignored) { }
    }

    private static final class Job {
        final String projectId;
        volatile String languageId = "";
        final String owner;
        final String targetLanguage;
        volatile String status = "queued";
        volatile int progress = 0;
        volatile String message = "Vídeo enviado a ElevenLabs Free.";
        volatile Path audioFile;
        Job(String projectId, String owner, String targetLanguage) {
            this.projectId = projectId; this.owner = owner; this.targetLanguage = targetLanguage;
        }
        VideoDubbingStatus toStatus() { return new VideoDubbingStatus(projectId, status, progress, message); }
    }
}
