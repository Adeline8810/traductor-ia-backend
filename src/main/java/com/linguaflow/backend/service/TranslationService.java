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
            @Value("${app.translation.provider:mymemory}") String translationProvider,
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
            String translatedText = switch (translationProvider.toLowerCase()) {
                case "google" -> translateWithGoogle(text, request.sourceLanguage(), request.targetLanguage());
                case "mymemory" -> translateWithMyMemory(text, request.sourceLanguage(), request.targetLanguage());
                default -> throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "Proveedor de traducción no reconocido. Usa TRANSLATION_PROVIDER=mymemory o google.");
            };
            return new TranslationResponse(text, translatedText, request.sourceLanguage(), request.targetLanguage());
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (RestClientResponseException exception) {
            if (exception.getStatusCode().value() == 429) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "El proveedor gratuito alcanzó su cuota diaria. Inténtalo mañana o configura otro proveedor.");
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "El proveedor de traducción respondió con error HTTP " + exception.getStatusCode().value() + ".");
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "No se pudo conectar con el proveedor gratuito de traducción. Revisa la conexión e inténtalo otra vez.");
        }
    }

    private String translateWithMyMemory(String text, String sourceLanguage, String targetLanguage) {
        String source = sourceLanguage == null || sourceLanguage.isBlank() ? "auto" : sourceLanguage;
        String target = targetLanguage == null ? "" : targetLanguage.trim();
        if (target.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecciona el idioma de destino.");

        // MyMemory accepts at most 500 UTF-8 bytes per segment. Keep word boundaries
        // and join the translated segments so longer text works within its API limit.
        StringBuilder translated = new StringBuilder();
        for (String segment : splitUtf8(text, 480)) {
            Map<?, ?> result = client.get().uri(uri -> uri
                            .scheme("https").host("api.mymemory.translated.net").path("/get")
                            .queryParam("q", segment)
                            .queryParam("langpair", source + "|" + target)
                            .build())
                    .header("Accept", "application/json")
                    .retrieve().body(Map.class);
            Object status = result == null ? null : result.get("responseStatus");
            int code = status instanceof Number number ? number.intValue() : 0;
            if (code == 429 || code == 456) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "Se alcanzó el límite gratuito diario de MyMemory. Prueba de nuevo mañana.");
            }
            Object data = result == null ? null : result.get("responseData");
            Object value = data instanceof Map<?, ?> map ? map.get("translatedText") : null;
            if (code < 200 || code >= 300 || !(value instanceof String piece) || piece.isBlank()) {
                Object details = result == null ? null : result.get("responseDetails");
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "MyMemory no devolvió una traducción válida" + (details == null ? "." : ": " + details));
            }
            if (!translated.isEmpty()) translated.append(' ');
            translated.append(org.springframework.web.util.HtmlUtils.htmlUnescape(piece));
        }
        return translated.toString();
    }

    private static java.util.List<String> splitUtf8(String text, int maxBytes) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        StringBuilder part = new StringBuilder();
        int bytes = 0;
        for (String word : text.split("\\s+")) {
            int wordBytes = word.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (wordBytes > maxBytes) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Hay una palabra demasiado larga para el servicio de traducción.");
            int separator = part.isEmpty() ? 0 : 1;
            if (!part.isEmpty() && bytes + separator + wordBytes > maxBytes) {
                parts.add(part.toString());
                part.setLength(0);
                bytes = 0;
                separator = 0;
            }
            if (separator == 1) part.append(' ');
            part.append(word);
            bytes += separator + wordBytes;
        }
        if (!part.isEmpty()) parts.add(part.toString());
        return parts;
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
