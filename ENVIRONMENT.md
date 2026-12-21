# Configuración de servicios de LinguaFlow

## Traducción de texto: Google Cloud Translation v3

La aplicación usa el modelo NMT predeterminado de Cloud Translation v3. Puede detectar idioma si `sourceLanguage` es `auto`. Para una traducción más contextual, se puede seleccionar el modelo Translation LLM configurando `GOOGLE_TRANSLATION_MODEL` con el nombre de recurso indicado por Google para el proyecto y la ubicación. La calidad depende del modelo elegido; Translation LLM puede tener coste distinto al NMT.

La aplicación no habilita APIs, facturación ni hace peticiones de traducción al arrancar. La primera llamada del usuario a `/api/translation/translate` sí consume la cuota del servicio configurado.

1. En [Google Cloud Console](https://console.cloud.google.com/), selecciona o crea un proyecto.
2. En **APIs y servicios**, activa **Cloud Translation API** cuando decidas empezar a consumir el servicio.
3. En **Facturación**, revisa el estado y los precios antes de habilitarla: la API puede requerir facturación.
4. Crea una cuenta de servicio con acceso mínimo necesario, por ejemplo `Cloud Translation API User`, o usa ADC local con una identidad autorizada.
5. Para desarrollo local, ejecuta `gcloud auth application-default login` y configura `GOOGLE_CLOUD_PROJECT`. También puede usarse `GOOGLE_APPLICATION_CREDENTIALS` apuntando a un JSON de cuenta de servicio fuera del repositorio.
6. Para producción, usa una identidad de servicio administrada/Workload Identity y ADC del entorno. No despliegues un JSON de clave junto a la aplicación.

Variables:

- `GOOGLE_CLOUD_PROJECT`: ID del proyecto (obligatorio).
- `GOOGLE_TRANSLATION_LOCATION`: ubicación, por defecto `global`.
- `GOOGLE_TRANSLATION_MODEL`: opcional; vacío usa el NMT predeterminado.
- `GOOGLE_APPLICATION_CREDENTIALS`: ruta local a credenciales ADC, solo cuando no se usa inicio de sesión ADC o identidad administrada.
- `TRANSLATION_PROVIDER`: por defecto `google`.

Perfiles de Spring: `SPRING_PROFILES_ACTIVE=dev` para desarrollo y `SPRING_PROFILES_ACTIVE=prod` para producción. Configura variables en el sistema/entorno del proceso; no las pongas en Git.

## Voz y doblaje legado: ElevenLabs

La implementación anterior de ElevenLabs se conserva para compatibilidad. La ruta activa `/api/video-dubbing` ahora crea y consulta trabajos de sync. labs; `ELEVENLABS_API_KEY` no se requiere para el flujo actual.

El endpoint activo convierte automáticamente los clips WebM de cámara a MP4 H.264 con audio AAC antes de subirlos a Sync Labs. Usa `ffprobe` para validar ambas pistas y no contacta Sync Labs si falta FFmpeg, falta audio o falla la validación. Configura `FFMPEG_PATH` y `FFPROBE_PATH` solo si sus ejecutables no están en `PATH`.

En Windows, después de instalar FFmpeg, inicia el backend con `powershell -ExecutionPolicy Bypass -File .\run-local-with-elevenlabs.ps1`. El script solicita la clave con entrada oculta, la mantiene solo en el entorno del proceso Spring Boot y la elimina al cerrar el proceso.

## Doblaje de vídeo: sync. labs (plan gratuito)

El endpoint `/api/video-dubbing` usa sync. labs con `SYNC_API_KEY`, que se configura solo en el entorno del proceso Spring Boot. La cuenta gratuita documenta hasta 3 generaciones de doblaje al mes y vídeos de hasta 15 segundos; LinguaFlow limita los clips a 10 segundos. El botón solicita confirmación antes de cada generación y no reintenta automáticamente. No agregues tarjeta ni suscripción para mantener la prueba gratuita.

En Windows, instala el ZIP **essentials** desde [Gyan.dev](https://www.gyan.dev/ffmpeg/builds/) (la página enlazada por FFmpeg), extrae `ffmpeg.exe` y `ffprobe.exe` en `C:\ffmpeg\bin` y verifica ambos ejecutables. `application.properties` ya apunta a esas rutas absolutas, por lo que Spring Tool Suite no depende del `PATH` ni de PowerShell; `FFMPEG_PATH` y `FFPROBE_PATH` pueden sobrescribirlas. Reinicia Spring Boot en STS después de instalar. El script local sigue solicitando la clave Sync Labs de forma oculta; no la guarda en Git ni en el proyecto. El vídeo solo se envía al proveedor tras pulsar “Traducir vídeo” y aceptar la confirmación.

## Costos y activación

El registro de un proyecto y de credenciales no activa por sí solo esta integración en la nube. Habilitar Cloud Translation, asociar facturación o enviar texto a la API son acciones que pueden generar cargos. No se hicieron desde este cambio. Revisa precios y límites en la consola antes de habilitarla.
