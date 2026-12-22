# Configuración de servicios de LinguaFlow

## Traducción de texto: Google Cloud Translation Basic (v2)

El backend usa el modelo NMT de Google Cloud Translation Basic. Detecta el idioma de origen si `sourceLanguage` es `auto`. Google publica 500.000 caracteres mensuales sin coste; el uso que supere ese límite puede generar cargos. Si quieres evitar cargos, configura una cuota dura en Google Cloud Console además de vigilar el consumo.

1. En [Google Cloud Console](https://console.cloud.google.com/), selecciona el proyecto de la clave.
2. Activa **Cloud Translation API** y revisa la cuenta de facturación y sus límites.
3. Crea una **API key** restringida a Cloud Translation API. No uses el OAuth Client Secret `GOCSPX-...` ni el Client ID `...apps.googleusercontent.com`: esas credenciales son para iniciar sesión, no para traducir.
4. Define `GOOGLE_TRANSLATION_API_KEY` en el entorno del proceso de Spring Boot (STS o terminal). No pegues la clave real en este archivo ni la subas a Git.

En `application.properties` ya está el enlace:

```properties
app.google-cloud.api-key=${GOOGLE_TRANSLATION_API_KEY:}
app.translation.provider=${TRANSLATION_PROVIDER:google}
```

Si la variable está vacía, el backend responde que falta `GOOGLE_TRANSLATION_API_KEY`. Reinicia Spring Boot después de añadirla.

Perfiles de Spring: `SPRING_PROFILES_ACTIVE=dev` para desarrollo y `SPRING_PROFILES_ACTIVE=prod` para producción. Configura variables en el sistema/entorno del proceso; no las pongas en Git.

## Voz y doblaje legado: ElevenLabs

La implementación anterior de ElevenLabs se conserva para compatibilidad. La ruta activa `/api/video-dubbing` ahora crea y consulta trabajos de sync. labs; `ELEVENLABS_API_KEY` no se requiere para el flujo actual.

El endpoint activo convierte automáticamente los clips WebM de cámara a MP4 H.264 con audio AAC antes de subirlos a Sync Labs. Usa `ffprobe` para validar ambas pistas y no contacta Sync Labs si falta FFmpeg, falta audio o falla la validación. Configura `FFMPEG_PATH` y `FFPROBE_PATH` solo si sus ejecutables no están en `PATH`.

## Traducción de archivos de audio

La transcripción usa Google Speech-to-Text v1 mediante ADC; después, el texto transcrito se traduce con Cloud Translation Basic usando `GOOGLE_TRANSLATION_API_KEY`. La Speech-to-Text API publica 60 minutos gratuitos al mes; el uso que supere el límite puede cobrarse. Para desarrollo local, instala Google Cloud CLI, ejecuta `gcloud auth application-default login` con la cuenta del proyecto y define `GOOGLE_CLOUD_PROJECT` en el entorno de Spring Boot/STS. Activa Speech-to-Text API y Cloud Translation API en ese proyecto. ADC y el proyecto deben estar disponibles en el proceso que inicia Spring Tool Suite. Los archivos de hasta 9 MB se aceptan para la petición síncrona.

`GOOGLE_TRANSLATION_API_KEY` no autentica la transcripción; Speech-to-Text requiere ADC. La variable `TRANSCRIPTION_PROVIDER` queda en `google` por defecto. El proveedor anterior se puede seleccionar con `TRANSCRIPTION_PROVIDER=openai` y `TRANSCRIPTION_API_KEY`, pero ese flujo puede tener coste.

En Windows, después de instalar FFmpeg, inicia el backend con `powershell -ExecutionPolicy Bypass -File .\run-local-with-elevenlabs.ps1`. El script solicita la clave con entrada oculta, la mantiene solo en el entorno del proceso Spring Boot y la elimina al cerrar el proceso.

## Doblaje de vídeo: sync. labs (plan gratuito)

El endpoint `/api/video-dubbing` usa sync. labs con `SYNC_API_KEY`, que se configura solo en el entorno del proceso Spring Boot. La cuenta gratuita documenta hasta 3 generaciones de doblaje al mes y vídeos de hasta 15 segundos; LinguaFlow limita los clips a 10 segundos. El botón solicita confirmación antes de cada generación y no reintenta automáticamente. No agregues tarjeta ni suscripción para mantener la prueba gratuita.

En Windows, instala el ZIP **essentials** desde [Gyan.dev](https://www.gyan.dev/ffmpeg/builds/) (la página enlazada por FFmpeg), extrae `ffmpeg.exe` y `ffprobe.exe` en `C:\ffmpeg\bin` y verifica ambos ejecutables. `application.properties` ya apunta a esas rutas absolutas, por lo que Spring Tool Suite no depende del `PATH` ni de PowerShell; `FFMPEG_PATH` y `FFPROBE_PATH` pueden sobrescribirlas. Reinicia Spring Boot en STS después de instalar. El script local sigue solicitando la clave Sync Labs de forma oculta; no la guarda en Git ni en el proyecto. El vídeo solo se envía al proveedor tras pulsar “Traducir vídeo” y aceptar la confirmación.

## Costos y activación

Cloud Translation Basic tiene un tramo mensual publicado como gratuito de hasta 500.000 caracteres. Los cargos pueden empezar al superar ese tramo si el proyecto tiene facturación habilitada; la clave por sí sola no impone un tope de gasto. Configura límites de cuota en Google Cloud si necesitas impedir consumo adicional.
