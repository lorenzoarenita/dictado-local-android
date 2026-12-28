# Dictado local para Android

Aplicación de dictado por voz para Android pensada para funcionar **100 % en local**, sin cuentas, sin suscripciones y sin mandar tus audios a ningún servidor. Cuando abres el teclado en cualquier app aparece una pequeña burbuja flotante: la tocas, hablas y el texto se escribe directamente donde tienes el cursor.

## Qué ofrece

- **Transcripción offline por defecto:** ejecuta **NVIDIA Parakeet TDT 0.6B v3 (int8)** directamente en el móvil mediante **Sherpa-ONNX**. El modelo (~488 MB comprimido, ~670 MB instalado) se descarga desde la propia app con soporte de reanudación, barra de progreso y notificación persistente.
- **Burbuja flotante personalizable:** puedes elegir entre forma cuadrada o píldora, control por gestos (deslizar arriba para enviar, abajo para cancelar) o botones, posición, transparencia y tema claro/oscuro/sistema.
- **Inserción directa en cualquier app:** escribe directamente en el campo de texto activo y se oculta automáticamente en campos de contraseña (`isPassword`).
- **Diccionario, snippets y estilos locales:** alias fonéticos y expansión de snippets en local (<1 ms), estilos de escritura según el tipo de app (personal, trabajo, correo, otros) e historial guardado en el dispositivo.
- **API externa opcional:** si en algún momento prefieres usar una API compatible con OpenAI/Groq (Whisper v3 + corrección LLM), puedes activarla en Ajustes; en modo local todas las opciones de API permanecen ocultas.

## Detalles técnicos

- **100 % Kotlin nativo + Views/Canvas puro:** sin Jetpack Compose, Room, Retrofit ni Hilt, compilado con **R8 Full Mode + `shrinkResources`** para mantener el binario compacto y el arranque rápido.
- **Overlay en `Canvas` de coste mínimo:** 0 fps en reposo y cero *allocations* en `onDraw`; animación por `Choreographer` solo durante grabación o procesamiento.
- **Servicios en primer plano efímeros:** `MicForegroundService` (`foregroundServiceType="microphone"`) se activa únicamente mientras grabas o transcribes, y `ParakeetDownloadService` (`foregroundServiceType="dataSync"`) gestiona la descarga reanudable con HTTP `Range`, verificación **SHA-256** contra metadatos de GitHub Releases y extracción atómica.
- **Pipeline de audio:** captura PCM 16 kHz mono con `AudioRecord`, recorte automático de silencios y codificación AAC-LC en streaming (`MediaCodec` + `MediaMuxer`) cuando se usa el modo API.
- **Inserción en cascada:** intenta `ACTION_SET_TEXT` en el nodo enfocado → respaldo con `ACTION_PASTE` para WebViews/apps conflictivas → portapapeles con aviso en la cápsula.
- **Persistencia segura:** historial en **SQLite (modo WAL)**, configuración con escritura atómica en JSON y credenciales opcionales cifradas en **Android Keystore**.

## Requisitos

- Android 10 o superior (`minSdk 29`, `targetSdk 35`, `arm64-v8a`).
- ~1,3 GB de espacio libre durante la descarga y extracción del modelo local.

## Instalación y compilación

### Desde APK (Releases)
Descarga `DictadoLocal-v1.2.0.apk` desde la sección de **Releases** e instálalo en tu teléfono.

### Compilar desde el código fuente

```bash
gradle testDebugUnitTest assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

Para firmar `release` con tu propia clave (firma v1 + v2 + v3), crea `keystore.properties` en la raíz:

```properties
storeFile=release.keystore
storePassword=tu_contraseña
keyAlias=tu_alias
keyPassword=tu_contraseña
```

## Notas para Android 13+ y Xiaomi (MIUI / HyperOS)

- **Accesibilidad atenuada (Android 13+):** al instalar un APK fuera de Google Play, Android restringe el servicio por defecto. Ve a **Info de la app → menú ⋮ → Permitir ajustes restringidos** y vuelve a activar Accesibilidad.
- **Xiaomi (MIUI / HyperOS):** para evitar que el sistema cierre el servicio al deslizar la app en Recientes, activa **Batería sin límite (Sin restricciones)**, **Inicio automático** y **Mostrar sobre otras apps** desde la pantalla de permisos de la propia app.
