# SpectralBrowser v3.0 — Hyper-Live Acoustic + SDR & HF-DRM Ionosphere

- **قمرة راديو SDR والأيونوسفير (`SdrActivity.kt` + `HfDrmModem.kt` + `KiwiSdrClient.kt`):**
  - استقبال حي مباشر من محطات **`KiwiSDR`** العالمية (ترددات `0–30 MHz` بوضع `Complex I/Q 12 kHz`) مع عرض طيف `32` عموداً ومقياس `S-Meter (dBm)` وعداد صواعق البرق `QRN`.
  - دعم عميل **`rtl_tcp`** القياسي لاستقبال دونجل **`RTL-SDR`** عبر كابل `USB-OTG` (`127.0.0.1:14423`).
  - محرك **`HF-DRM N=256`** كامل على معالج الهاتف (`48 Comb Pilots` + `44-tap 2D LMMSE` + كابت برق تكيّفي `MAD` + كشف الحافة الأمامية + تصحيح **`RS-48 GMD Soft-Erasure Decoding`**) مع مختبر صمود مدمج يعمل حياً على ضوضاء `KiwiSDR` أو أوفلاين في وضع الطيران.
- **محرك الصوت الفائق `Hyper-Live v2.0` (`55.1 kbps` + `Delta-DOM WebView` الأوفلاين + مسبار السقف الفيزيائي):**
  - مدمج بالكامل مع إصلاح تزامن تبديل المحرك (`rxThread.join(450)`).
