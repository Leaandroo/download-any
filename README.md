<p align="center">
  <img src="assets/icon.png" alt="Download Any" width="120" height="120" />
</p>

<h1 align="center">Download Any</h1>

<p align="center">
  Aplicación de escritorio hecha en Rust con GPUI para descargar videos y audios de <strong>YouTube</strong>, <strong>Twitter</strong> e <strong>Instagram</strong> directo desde el enlace, sin instalar programas adicionales.
</p>

---

## Licencias y agradecimientos

Este proyecto empaqueta y utiliza software de terceros bajo sus respectivas licencias:

- **[yt-dlp](https://github.com/yt-dlp/yt-dlp)** — Licencia [The Unlicense](https://unlicense.org/) (dominio público). Motor utilizado para resolver y descargar medios.
- **[FFmpeg](https://ffmpeg.org/)** (builds compartidos de [BtbN/FFmpeg-Builds](https://github.com/BtbN/FFmpeg-Builds)) — Licencia **GNU GPL v3**. Empaquetado localmente (`ffmpeg` y `ffprobe`) para unir flujos de audio/video y conversión de formatos.
- **[QuickJS-ng](https://github.com/quickjs-ng/quickjs)** — Licencia **MIT**. Runtime de JavaScript empaquetado localmente para la extracción de medios de YouTube en `yt-dlp`.
- **[GPUI](https://www.gpui.rs/)** (Zed Industries) y **[gpui-component](https://github.com/longbridge/gpui-component)** (Longbridge) — Licencia **Apache-2.0**. Framework y componentes de interfaz gráfica nativa en Rust.
- **[cobalt](https://cobalt.tools/)** — Inspiración para el diseño limpio y minimalista.
