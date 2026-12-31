# MediaFlow Local (Android)

[![Latest release downloads](https://img.shields.io/github/downloads/01xKeven/mediaflow-local-android/latest/total?style=for-the-badge&color=2563eb&label=Downloads)](https://github.com/01xKeven/mediaflow-local-android/releases/latest)
[![Version](https://img.shields.io/github/v/release/01xKeven/mediaflow-local-android?style=for-the-badge&color=16a34a&label=Version)](https://github.com/01xKeven/mediaflow-local-android/releases/latest)

**English** · [Español](#español)

One-tap Android app to run [MediaFlow Proxy Light](https://github.com/mhdzumair/mediaflow-proxy-light) directly on your phone — **no Docker, no Termux, no PC, and no complex setup**.

- **Public tunnel mode** *(default)*: automatic Cloudflare tunnel with a **fixed URL** that never changes, usable from any network (phone, TV, or PC).
- **Local only mode**: starts instantly without Cloudflare or DNS wait — works on the same phone or home Wi-Fi (`http://<LAN-IP>:8888`).
- **Automatic English & Spanish UI** (follows your phone's language).
- **Free to use**: supported by short ads to unlock 6h (1 ad · 30s) or 12h (2 ads · 60s) sessions. The countdown only starts once the connection is actually ready.
- Works with **any Stremio addon compatible with MediaFlow** (paste your URL and password in the addon's settings).

The source code is **100% public**, and APKs are built automatically via **GitHub Actions** from the official `mhdzumair/mediaflow-proxy-light` binaries.

---

## Direct Download (Latest Release)

**[Download the latest release](https://github.com/01xKeven/mediaflow-local-android/releases/latest)**

- **`mediaflow-local-arm64-v8a.apk`** *(recommended — most modern phones)*
- **`mediaflow-local-armeabi-v7a.apk`** *(older 32-bit phones)*
- **`mediaflow-local-universal.apk`** *(compatible with any device)*

---

## How to Use

1. Install and open the APK.
2. Choose **Public tunnel** (any network, fixed URL) or **Local only** (instant start, same Wi-Fi).
3. Tap **Start MediaFlow** and allow disabling battery optimization (so Android doesn't kill it when you open Stremio).
4. Copy the **URL** and **password** (`mediaflow` by default) and paste them into your MediaFlow-compatible Stremio addon.
5. **Keep your phone connected** to the internet (or the same Wi-Fi in Local only mode) while streaming.

> **Public tunnel status colors:** 🟡 starting → 🟠 connecting DNS (free public Cloudflare tunnels can take a few minutes) → 🟢 ready.

---

## Google Play Protect Notice

When installing an APK outside Google Play, Android may show a *"Potentially harmful app"* warning (a common false positive for apps that run a local HTTP server on `0.0.0.0:8888` and request battery optimization exemption). Tap **More details → Install anyway**.

---

## Credits

Based on [mhdzumair/mediaflow-proxy-android](https://github.com/mhdzumair/mediaflow-proxy-android) and [mhdzumair/mediaflow-proxy-light](https://github.com/mhdzumair/mediaflow-proxy-light).

---

<a id="español"></a>
## Español

Aplicación Android de **1 solo botón** para ejecutar [MediaFlow Proxy Light](https://github.com/mhdzumair/mediaflow-proxy-light) directamente desde tu celular — **sin Docker, sin Termux, sin PC y sin configuraciones complejas**.

- **Modo Túnel público** *(por defecto)*: túnel Cloudflare automático con **URL fija** que nunca cambia, para usarlo desde cualquier red (celular, TV o PC).
- **Modo Solo local**: arranca al instante sin Cloudflare ni espera de DNS — funciona en el mismo celular o en tu mismo Wi-Fi (`http://<IP-LAN>:8888`).
- **Interfaz automática en inglés y español** (según el idioma del teléfono).
- **Gratis**: se mantiene con anuncios cortos para activar sesiones de 6h (1 anuncio · 30s) o 12h (2 anuncios · 60s). El conteo solo empieza cuando la conexión está realmente lista.
- Funciona con **cualquier addon de Stremio compatible con MediaFlow** (solo pega tu URL y contraseña en los ajustes del addon).

El código fuente es **100% público** y los APKs se compilan automáticamente mediante **GitHub Actions** a partir de los binarios oficiales de `mhdzumair/mediaflow-proxy-light`.

### Descarga directa (última versión)

**[Descargar la última versión (Releases)](https://github.com/01xKeven/mediaflow-local-android/releases/latest)**

- **`mediaflow-local-arm64-v8a.apk`** *(recomendado — mayoría de celulares modernos)*
- **`mediaflow-local-armeabi-v7a.apk`** *(celulares antiguos de 32 bits)*
- **`mediaflow-local-universal.apk`** *(compatible con cualquier dispositivo)*

### Cómo usarlo

1. Instala el APK y ábrelo.
2. Elige **Túnel público** (cualquier red, URL fija) o **Solo local** (arranque instantáneo, mismo Wi-Fi).
3. Pulsa **Activar MediaFlow** y permite quitar el ahorro de batería (para que Android no lo cierre al abrir Stremio).
4. Copia la **URL** y la **contraseña** (`mediaflow` por defecto) y pégalas en tu addon de Stremio compatible con MediaFlow.
5. **Mantén el celular conectado** a internet (o al mismo Wi-Fi en modo Solo local) mientras la uses.

> **Colores de estado en Túnel público:** 🟡 iniciando → 🟠 conectando DNS (el servicio público gratuito de Cloudflare puede tardar unos minutos) → 🟢 listo.

### Aviso sobre Google Play Protect

Al instalar un APK fuera de Play Store, Android puede mostrar un aviso de *"App potencialmente dañina"* (falso positivo común en apps que ejecutan un servidor local en `0.0.0.0:8888` y piden exención de batería). Pulsa **Más detalles → Instalar de todos modos**.

### Créditos

Basado en [mhdzumair/mediaflow-proxy-android](https://github.com/mhdzumair/mediaflow-proxy-android) y [mhdzumair/mediaflow-proxy-light](https://github.com/mhdzumair/mediaflow-proxy-light).
