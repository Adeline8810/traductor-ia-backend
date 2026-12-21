package com.linguaflow.backend.service;

import com.linguaflow.backend.dto.TranslateRequest;
import com.linguaflow.backend.dto.TranslationResponse;
import com.google.cloud.translate.v3.LocationName;
import com.google.cloud.translate.v3.TranslateTextRequest;
import com.google.cloud.translate.v3.TranslateTextResponse;
import com.google.cloud.translate.v3.TranslationServiceClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

@Service
public class TranslationService {
    private final RestClient client = createClient();
    private final String translationProvider;
    private final String googleProjectId;
    private final String googleLocation;
    private final String googleModel;
    private final String transcriptionApiKey;
    private final String transcriptionUrl;

    public TranslationService(
            @Value("${app.translation.provider:google}") String translationProvider,
            @Value("${app.google-cloud.project-id:}") String googleProjectId,
            @Value("${app.google-cloud.location:global}") String googleLocation,
            @Value("${app.google-cloud.model:}") String googleModel,
            @Value("${app.transcription.api-key:}") String transcriptionApiKey,
            @Value("${app.transcription.url:https://api.openai.com/v1/audio/transcriptions}") String transcriptionUrl) {
        this.translationProvider = translationProvider;
        this.googleProjectId = googleProjectId;
        this.googleLocation = googleLocation;
        this.googleModel = googleModel;
        this.transcriptionApiKey = transcriptionApiKey;
        this.transcriptionUrl = transcriptionUrl;
    }

    private static RestClient createClient() {
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
        org.springframework.http.client.JdkClientHttpRequestFactory factory =
                new org.springframework.http.client.JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(45));
        return RestClient.builder().requestFactory(factory).build();
    }

    public TranslationResponse translate(TranslateRequest request) {
        String text = request.text().trim();
        if (text.isEmpty() || text.length() > 10000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El texto debe tener entre 1 y 10 000 caracteres.");
        }
        try {
            if (!translationProvider.equalsIgnoreCase("google")) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "Proveedor de traducción de texto no configurado. Selecciona TRANSLATION_PROVIDER=google.");
            }
            String translatedText = translateWithGoogle(text, request.sourceLanguage(), request.targetLanguage());
            return new TranslationResponse(text, translatedText, request.sourceLanguage(), request.targetLanguage());
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (RestClientResponseException exception) {
            if (exception.getStatusCode().value() == 429) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Google Cloud Translation rechazó la solicitud por cuota o facturación.");
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Google Cloud Translation respondió con error HTTP " + exception.getStatusCode().value() + ".");
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "No se pudo traducir el texto. Revisa ADC, GOOGLE_CLOUD_PROJECT y el acceso de Cloud Translation.");
        }
    }

    private String translateWithGoogle(String text, String sourceLanguage, String targetLanguage) {
        if (googleProjectId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Falta configurar GOOGLE_CLOUD_PROJECT en el backend para traducir.");
        }
        try (TranslationServiceClient google = TranslationServiceClient.create()) {
            var builder = TranslateTextRequest.newBuilder()
                    .setParent(LocationName.of(googleProjectId, googleLocation).toString())
                    .addContents(text)
                    .setMimeType("text/plain")
                    .setTargetLanguageCode(targetLanguage);
            if (sourceLanguage != null && !sourceLanguage.equalsIgnoreCase("auto")) {
                builder.setSourceLanguageCode(sourceLanguage);
            }
            if (!googleModel.isBlank()) builder.setModel(googleModel);
            TranslateTextResponse response = google.translateText(builder.build());
            if (response.getTranslationsCount() == 0 || response.getTranslations(0).getTranslatedText().isBlank()) {
                throw new IllegalStateException("Google Cloud Translation no devolvió una traducción.");
            }
            return response.getTranslations(0).getTranslatedText();
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalStateException("No se pudo acceder a Google Cloud Translation mediante ADC.", exception);
        }
    }

    public TranslationResponse translateAudio(MultipartFile audio, String sourceLanguage, String targetLanguage) {
        if (audio == null || audio.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecciona un archivo de audio.");
        if (audio.getSize() > 25L * 1024 * 1024) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "El audio no puede superar 25 MB.");
        if (transcriptionApiKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "La transcripción de archivos requiere configurar OPENAI_API_KEY en el backend.");
        }
        try {
            ByteArrayResource file = new ByteArrayResource(audio.getBytes()) {
                @Override public String getFilename() {
                    return audio.getOriginalFilename() == null ? "audio.webm" : audio.getOriginalFilename();
                }
            };
            MultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
            parts.add("file", file);
            parts.add("model", "whisper-1");
            parts.add("response_format", "json");
            if (sourceLanguage != null && !sourceLanguage.equals("auto")) parts.add("language", sourceLanguage);
            Map<?, ?> result = client.post().uri(transcriptionUrl)
                    .header("Authorization", "Bearer " + transcriptionApiKey)
                    .contentType(MediaType.MULTIPART_FORM_DATA).body(parts).retrieve().body(Map.class);
            Object text = result == null ? null : result.get("text");
            if (!(text instanceof String transcript) || transcript.isBlank()) {
                throw new IllegalStateException("El proveedor no devolvió una transcripción.");
            }
            return translate(new TranslateRequest(transcript, sourceLanguage == null ? "auto" : sourceLanguage, targetLanguage));
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "No se pudo transcribir el audio. Revisa la clave y el proveedor de transcripción.");
        }
    }
}
