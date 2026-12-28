# Dictado local para Android

App de dictado por voz para Android pensada para funcionar **en local**, sin depender de cuentas ni servidores externos. Mientras escribes en cualquier app aparece una pequeña burbuja flotante: la tocas, hablas y el texto se escribe directamente donde tienes el cursor.

## Qué incluye

- **Funciona sin internet:** usa el modelo NVIDIA Parakeet v3 en el propio móvil (se descarga la primera vez desde la app con barra de progreso y notificación).
- **Diccionario y atajos propios:** puedes añadir palabras que suele escribir mal y frases cortas que se expanden al instante.
- **Estilo según la app:** adapta el tono y la puntuación dependiendo de si estás en un chat, en el correo o en otra app.
- **Historial local:** guarda tus dictados en el teléfono para copiarlos cuando quieras.
- **API externa opcional:** si en algún momento prefieres usar un servidor compatible con OpenAI o Groq, puedes activarlo en Ajustes.

## Cómo compilar e instalar

```bash
gradle testDebugUnitTest assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

Si quieres firmar la versión release con tu propia clave, crea un archivo `keystore.properties` en la raíz del proyecto con `storeFile`, `storePassword`, `keyAlias` y `keyPassword`.

## Notas para Android 13+ y Xiaomi

- Si al instalar el APK a mano el permiso de **Accesibilidad** aparece bloqueado: abre **Info de la app → menú ⋮ → Permitir ajustes restringidos**.
- En móviles Xiaomi (MIUI / HyperOS), conviene activar **Batería sin restricciones** e **Inicio automático** para que el sistema no cierre el servicio al salir de la app.
