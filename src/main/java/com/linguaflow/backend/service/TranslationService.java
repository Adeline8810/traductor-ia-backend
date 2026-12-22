package com.linguaflow.backend.service;

import com.linguaflow.backend.dto.TranslateRequest;
import com.linguaflow.backend.dto.TranslationResponse;
import com.google.auth.oauth2.GoogleCredentials;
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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;

@Service
public class TranslationService {
    private final RestClient client = createClient();
    private final String translationProvider;
    private final String googleApiKey;
    private final String transcriptionApiKey;
    private final String transcriptionUrl;
    private final String transcriptionProvider;
    private final String googleProjectId;

    public TranslationService(
            @Value("${app.translation.provider:google}") String translationProvider,
            @Value("${app.google-cloud.api-key:}") String googleApiKey,
            @Value("${app.transcription.api-key:}") String transcriptionApiKey,
            @Value("${app.transcription.url:https://api.openai.com/v1/audio/transcriptions}") String transcriptionUrl,
            @Value("${app.transcription.provider:google}") String transcriptionProvider,
            @Value("${app.google-cloud.project-id:}") String googleProjectId) {
        this.translationProvider = translationProvider;
        this.googleApiKey = googleApiKey;
        this.transcriptionApiKey = transcriptionApiKey;
        this.transcriptionUrl = transcriptionUrl;
        this.transcriptionProvider = transcriptionProvider;
        this.googleProjectId = googleProjectId;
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
                    "Google Cloud Translation respondió con HTTP " + exception.getStatusCode().value()
                            + ". Comprueba que la clave tenga habilitada Cloud Translation API.");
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
        if (googleApiKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Falta GOOGLE_TRANSLATION_API_KEY en el entorno de Spring Boot.");
        }
        if (targetLanguage == null || targetLanguage.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecciona el idioma de destino.");
        }
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("q", text);
        body.put("target", targetLanguage);
        body.put("format", "text");
        if (sourceLanguage != null && !sourceLanguage.isBlank() && !sourceLanguage.equalsIgnoreCase("auto")) {
            body.put("source", sourceLanguage);
        }
        Map<?, ?> response = client.post()
                .uri("https://translation.googleapis.com/language/translate/v2")
                .header("X-Goog-Api-Key", googleApiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve().body(Map.class);
        Object data = response == null ? null : response.get("data");
        Object translations = data instanceof Map<?, ?> map ? map.get("translations") : null;
        Object first = translations instanceof java.util.List<?> list && !list.isEmpty() ? list.get(0) : null;
        Object translated = first instanceof Map<?, ?> map ? map.get("translatedText") : null;
        if (!(translated instanceof String translatedText) || translatedText.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Google Cloud Translation no devolvió una traducción válida.");
        }
        return org.springframework.web.util.HtmlUtils.htmlUnescape(translatedText);
    }

    public TranslationResponse translateAudio(MultipartFile audio, String sourceLanguage, String targetLanguage) {
        if (audio == null || audio.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecciona un archivo de audio.");
        if (audio.getSize() > 9L * 1024 * 1024) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "El audio no puede superar 9 MB para la transcripción síncrona gratuita.");
        if (transcriptionProvider.equalsIgnoreCase("google")) {
            String transcript = transcribeWithGoogleSpeech(audio, sourceLanguage);
            return translate(new TranslateRequest(transcript, sourceLanguage == null ? "auto" : sourceLanguage, targetLanguage));
        }
        if (transcriptionApiKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "La transcripción no está configurada. Usa Speech-to-Text de Google o configura la clave del proveedor de transcripción.");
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

    private String transcribeWithGoogleSpeech(MultipartFile audio, String sourceLanguage) {
        if (googleProjectId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Falta GOOGLE_CLOUD_PROJECT para transcribir audio con Speech-to-Text.");
        }
        try {
            GoogleCredentials credentials = GoogleCredentials.getApplicationDefault()
                    .createScoped("https://www.googleapis.com/auth/cloud-platform");
            credentials.refreshIfExpired();
            String accessToken = credentials.getAccessToken() == null
                    ? credentials.refreshAccessToken().getTokenValue()
                    : credentials.getAccessToken().getTokenValue();

            Map<String, Object> config = new java.util.LinkedHashMap<>();
            String lang = sourceLanguage == null ? "auto" : sourceLanguage;
            if (!lang.equalsIgnoreCase("auto")) config.put("languageCode", speechLanguageCode(lang));
            else {
                config.put("languageCode", "es-ES");
                config.put("alternativeLanguageCodes", java.util.List.of("en-US", "fr-FR", "de-DE"));
            }
            config.put("enableAutomaticPunctuation", true);
            byte[] audioBytes = audio.getBytes();
            String contentType = audio.getContentType() == null ? "" : audio.getContentType().toLowerCase(Locale.ROOT);
            String filename = audio.getOriginalFilename() == null ? "" : audio.getOriginalFilename().toLowerCase(Locale.ROOT);
            if (contentType.contains("webm") || filename.endsWith(".webm")) {
                config.put("encoding", "WEBM_OPUS");
                config.put("sampleRateHertz", 48000);
            } else if (contentType.contains("ogg") || filename.endsWith(".ogg") || filename.endsWith(".opus")) {
                config.put("encoding", "OGG_OPUS");
                config.put("sampleRateHertz", 48000);
            } else if (contentType.contains("mpeg") || contentType.contains("mp3") || filename.endsWith(".mp3")) {
                config.put("encoding", "MP3");
            } else if (contentType.contains("flac") || filename.endsWith(".flac")) {
                config.put("encoding", "FLAC");
            } else if (contentType.contains("wav") || filename.endsWith(".wav")) {
                configureWaveAudio(config, audioBytes);
            }
            Map<String, Object> body = Map.of(
                    "config", config,
                    "audio", Map.of("content", java.util.Base64.getEncoder().encodeToString(audioBytes)));
            Map<?, ?> response = client.post()
                    .uri("https://speech.googleapis.com/v1/speech:recognize")
                    .header("Authorization", "Bearer " + accessToken)
                    .header("x-goog-user-project", googleProjectId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve().body(Map.class);
            Object results = response == null ? null : response.get("results");
            if (results instanceof java.util.List<?> list) {
                StringBuilder transcript = new StringBuilder();
                for (Object result : list) {
                    if (!(result instanceof Map<?, ?> resultMap)) continue;
                    Object alternatives = resultMap.get("alternatives");
                    if (alternatives instanceof java.util.List<?> choices && !choices.isEmpty()
                            && choices.get(0) instanceof Map<?, ?> choice && choice.get("transcript") instanceof String part) {
                        if (!transcript.isEmpty()) transcript.append(' ');
                        transcript.append(part.trim());
                    }
                }
                if (!transcript.isEmpty()) return transcript.toString();
            }
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Google Speech-to-Text no detectó voz. Comprueba el audio y el idioma de origen.");
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (org.springframework.web.client.RestClientResponseException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Google Speech-to-Text respondió HTTP " + exception.getStatusCode().value()
                            + ". Comprueba que la API esté habilitada, la cuota gratuita y el acceso ADC.");
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "No se pudo autenticar Speech-to-Text con ADC. Configura credenciales de Google Cloud para el proceso de Spring Boot.");
        }
    }

    private void configureWaveAudio(Map<String, Object> config, byte[] audioBytes) {
        if (audioBytes.length < 44
                || !new String(audioBytes, 0, 4, StandardCharsets.US_ASCII).equals("RIFF")
                || !new String(audioBytes, 8, 4, StandardCharsets.US_ASCII).equals("WAVE")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "El archivo .wav no tiene una cabecera RIFF/WAVE válida.");
        }
        // WAV files can contain optional chunks (LIST, JUNK, fact, ...), so the
        // fmt/data fields are not guaranteed to start at byte 12/36.
        ByteBuffer wave = ByteBuffer.wrap(audioBytes).order(ByteOrder.LITTLE_ENDIAN);
        int offset = 12;
        Integer audioFormat = null;
        Integer channels = null;
        Integer sampleRate = null;
        Integer bitsPerSample = null;
        while (offset + 8 <= audioBytes.length) {
            String chunkId = new String(audioBytes, offset, 4, StandardCharsets.US_ASCII);
            long chunkSize = Integer.toUnsignedLong(wave.getInt(offset + 4));
            long dataOffset = (long) offset + 8;
            if (dataOffset + chunkSize > audioBytes.length) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "El archivo WAV está truncado o contiene un bloque inválido.");
            }
            if ("fmt ".equals(chunkId)) {
                if (chunkSize < 16) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "El bloque de formato WAV está incompleto.");
                int fmt = (int) dataOffset;
                audioFormat = Short.toUnsignedInt(wave.getShort(fmt));
                channels = Short.toUnsignedInt(wave.getShort(fmt + 2));
                sampleRate = wave.getInt(fmt + 4);
                bitsPerSample = Short.toUnsignedInt(wave.getShort(fmt + 14));
            }
            offset = (int) (dataOffset + chunkSize + (chunkSize & 1));
            if ("data".equals(chunkId)) break;
        }
        if (audioFormat == null || channels == null || sampleRate == null || bitsPerSample == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "El archivo WAV no contiene un bloque de formato válido.");
        }
        if (audioFormat == 1 && bitsPerSample == 16 && sampleRate >= 8000 && sampleRate <= 48000) {
            config.put("encoding", "LINEAR16");
            config.put("sampleRateHertz", sampleRate);
            if (channels > 1 && channels <= 8) config.put("audioChannelCount", channels);
        }
        // For other valid WAV codecs, let Speech-to-Text inspect the WAV header.
    }

    private String speechLanguageCode(String language) {
        return switch (language.toLowerCase()) {
            case "es" -> "es-ES";
            case "en" -> "en-US";
            case "fr" -> "fr-FR";
            case "de" -> "de-DE";
            case "it" -> "it-IT";
            case "pt" -> "pt-BR";
            case "ja" -> "ja-JP";
            case "zh" -> "cmn-Hans-CN";
            case "ar" -> "ar-SA";
            default -> language;
        };
    }
}
