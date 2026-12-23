# MediaFlow Local (Android)

[![Descargas totales](https://img.shields.io/github/downloads/01xKeven/mediaflow-local-android/total?style=for-the-badge&color=6d28d9&label=Descargas%20totales)](https://github.com/01xKeven/mediaflow-local-android/releases/latest)
[![Descargas última versión](https://img.shields.io/github/downloads/01xKeven/mediaflow-local-android/latest/total?style=for-the-badge&color=2563eb&label=Última%20versión)](https://github.com/01xKeven/mediaflow-local-android/releases/latest)
[![Versión](https://img.shields.io/github/v/release/01xKeven/mediaflow-local-android?style=for-the-badge&color=16a34a&label=Versión)](https://github.com/01xKeven/mediaflow-local-android/releases/latest)

Aplicación Android en español de **1 solo botón** para ejecutar [MediaFlow Proxy Light](https://github.com/mhdzumair/mediaflow-proxy-light) con túnel público Cloudflare automático y URL fija — **sin Docker, sin Termux y sin PC**.

El código fuente es **100% público** y los APKs se compilan automáticamente mediante **GitHub Actions** a partir de los binarios oficiales de `mhdzumair/mediaflow-proxy-light`.

---

## Descarga directa (última versión)

**[Descargar la última versión (Releases)](https://github.com/01xKeven/mediaflow-local-android/releases/latest)**

- **`mediaflow-local-arm64-v8a.apk`** *(recomendado — mayoría de celulares modernos, ~9.6 MB)*
- **`mediaflow-local-armeabi-v7a.apk`** *(celulares antiguos de 32 bits, ~9 MB)*
- **`mediaflow-local-universal.apk`** *(compatible con cualquier dispositivo, ~31 MB)*

---

## Cómo usarlo

1. Instala el APK y ábrelo.
2. Pulsa **Activar MediaFlow** y permite quitar el ahorro de batería (para que Android no lo cierre al abrir Stremio).
3. Copia la **URL** (`http://192.168.x.x:8888`) y la **contraseña** (`mediaflow` por defecto).
4. Mantén el teléfono **encendido y conectado a tu Wi-Fi** para que funcione en tu celular, TV o PC.

---

## Aviso sobre Google Play Protect

Al instalar un APK fuera de Play Store, Android puede mostrar un aviso de *"App potencialmente dañina"* (falso positivo común en apps que ejecutan un servidor local en `0.0.0.0:8888` y piden exención de batería). Pulsa **Más detalles → Instalar de todos modos**.

---

## Créditos

Basado en [mhdzumair/mediaflow-proxy-android](https://github.com/mhdzumair/mediaflow-proxy-android) y [mhdzumair/mediaflow-proxy-light](https://github.com/mhdzumair/mediaflow-proxy-light).
