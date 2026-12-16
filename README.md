<p align="center">
  <img src="assets/icon.png" alt="Download Any" width="120" height="120" />
</p>

<h1 align="center">Download Any</h1>

<p align="center">
  Aplicación local y 100% autocontenida para <strong>Linux</strong>, <strong>Windows</strong> y <strong>Android</strong> que permite descargar videos, audios y GIFs de <strong>YouTube</strong>, <strong>Twitter</strong> e <strong>Instagram</strong> directo desde el enlace, sin instalar programas adicionales.
</p>

<p align="center">
  <a href="https://github.com/Leaandroo/download-any/releases/latest">Descargar última versión</a>
</p>

---

## Características

- **Detección automática por enlace**: pegá la URL de YouTube, Twitter, Instagram o un GIF directo y descargá sin pasos extra.
- **Playlists de YouTube**: descarga un solo video por defecto y permite activar playlists completas mostrando el avance elemento por elemento.
- **Pestaña Descargas y recorte integrado**: administrá tus archivos descargados, renombralos, programá borrado automático y recortá videos o GIFs.
- **Stickers para WhatsApp (Android)**: convertí videos en stickers animados listos para agregar a tu paquete de WhatsApp.
- **Contenido privado o con restricción**: soporte de cookies e inicio de sesión integrado para descargas que requieren cuenta.

---

## Descarga

Los binarios portables listos para usar están disponibles en [GitHub Releases](https://github.com/Leaandroo/download-any/releases/latest):

- **Linux (`x86_64`)**: ejecutable portable único (`download-any-linux-x86_64`).
- **Windows (`x86_64`)**: ejecutable portable único (`download-any-windows-x86_64.exe`).
- **Android**: paquete APK (`download-any-android.apk`).

---

## Licencias y agradecimientos

Este proyecto empaqueta y utiliza software de terceros bajo sus respectivas licencias:

- **[yt-dlp](https://github.com/yt-dlp/yt-dlp)** — Licencia [The Unlicense](https://unlicense.org/) (dominio público). Motor utilizado para resolver y descargar medios.
- **[FFmpeg](https://ffmpeg.org/)** (builds compartidos de [BtbN/FFmpeg-Builds](https://github.com/BtbN/FFmpeg-Builds)) — Licencia **GNU GPL v3**. Empaquetado localmente (`ffmpeg` y `ffprobe`) para unir flujos de audio/video, recortar y convertir formatos.
- **[QuickJS-ng](https://github.com/quickjs-ng/quickjs)** — Licencia **MIT**. Runtime de JavaScript empaquetado localmente para la extracción de medios de YouTube en `yt-dlp`.
- **[GPUI](https://www.gpui.rs/)** (Zed Industries) y **[gpui-component](https://github.com/longbridge/gpui-component)** (Longbridge) — Licencia **Apache-2.0**. Framework y componentes de interfaz gráfica nativa en Rust para escritorio.
- **[youtubedl-android](https://github.com/yausername/youtubedl-android)** — Licencia **GNU GPL v3**. Integración de `yt-dlp` y `FFmpeg` para la aplicación nativa de Android.
- **[Jetpack Compose](https://developer.android.com/compose)** — Licencia **Apache-2.0**. Interfaz nativa de la aplicación Android.
- **[cobalt](https://cobalt.tools/)** — Inspiración para el diseño limpio y minimalista.
